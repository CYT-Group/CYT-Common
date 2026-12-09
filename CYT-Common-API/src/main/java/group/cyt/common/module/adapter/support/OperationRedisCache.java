package group.cyt.common.module.adapter.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.credential.service.CredentialService;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SocketOptions;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Component
public class OperationRedisCache {
  public static final String WECOM_SEARCH = "wecom.directory.search_users";
  public static final String SHOPIFY_STORES = "shopify.stores.list";
  private static final Logger log = LoggerFactory.getLogger(OperationRedisCache.class);
  private static final Duration TIMEOUT = Duration.ofMillis(250);
  private static final long RETRY_MILLIS = 10_000;
  private final CredentialService credentials;
  private final Map<String, Channel> channels;

  private record Entry(String key, long validUntil, JsonNode data) {}
  private record Connection(LettuceConnectionFactory factory, StringRedisTemplate redis, AtomicLong retryAt) {}
  private record Channel(Connection connection, AtomicBoolean hitLogged) {}

  @Autowired
  public OperationRedisCache(GatewaySettings settings, CredentialService credentials) {
    this.credentials = credentials;
    String shared = settings.get("GATEWAY_CACHE_REDIS_URL");
    if (shared.isBlank()) shared = settings.get("REDIS_URL");
    String wecom = settings.get("WEWORK_MEMBER_SEARCH_REDIS_URL");
    var urls = Map.of(WECOM_SEARCH, wecom.isBlank() ? shared : wecom, SHOPIFY_STORES, shared);
    var bindings = new HashMap<String, Channel>();
    var connections = new HashMap<String, Connection>();
    for (String operation : settings.csv("GATEWAY_REDIS_CACHE_OPERATIONS", WECOM_SEARCH)) {
      String url = urls.getOrDefault(operation, "");
      if (url.isBlank() || bindings.containsKey(operation)) continue;
      if (!credentials.writable()) {
        log.warn("Operation Redis cache disabled: credential master key is unavailable");
        break;
      }
      bindings.put(operation, new Channel(connections.computeIfAbsent(url, OperationRedisCache::connect),
          new AtomicBoolean()));
    }
    channels = Map.copyOf(bindings);
  }

  protected OperationRedisCache(String operation, StringRedisTemplate redis, CredentialService credentials) {
    this.credentials = credentials;
    channels = Map.of(operation, new Channel(new Connection(null, redis, new AtomicLong()), new AtomicBoolean()));
  }

  private static Connection connect(String url) {
    RedisURI uri;
    try {
      uri = RedisURI.create(url);
      if (uri.getHost() == null || !uri.getSentinels().isEmpty()) throw new IllegalArgumentException();
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException("操作缓存 Redis 地址须使用 redis:// 或 rediss://");
    }
    var server = new RedisStandaloneConfiguration(uri.getHost(), uri.getPort());
    server.setDatabase(uri.getDatabase());
    server.setUsername(uri.getUsername());
    char[] password = uri.getPassword();
    if (password != null) server.setPassword(RedisPassword.of(password));
    var options = ClientOptions.builder()
        .socketOptions(SocketOptions.builder().connectTimeout(TIMEOUT).build()).build();
    var client = LettuceClientConfiguration.builder().commandTimeout(TIMEOUT)
        .shutdownTimeout(Duration.ZERO).clientOptions(options);
    if (uri.isSsl()) client.useSsl();
    var factory = new LettuceConnectionFactory(server, client.build());
    factory.afterPropertiesSet();
    return new Connection(factory, new StringRedisTemplate(factory), new AtomicLong());
  }

  public <T> T read(String operation, String env, String system, String scope, Class<T> valueType) {
    var channel = channels.get(operation);
    if (!available(channel)) return null;
    String key = redisKey(operation, env, system, scope);
    try {
      String encrypted = channel.connection().redis().opsForValue().get(key);
      if (encrypted == null) return null;
      Entry entry = JsonUtils.MAPPER.readValue(credentials.decrypt(encrypted), Entry.class);
      if (entry == null || !key.equals(entry.key()) || entry.validUntil() <= System.currentTimeMillis())
        return null;
      T value = JsonUtils.MAPPER.treeToValue(entry.data(), valueType);
      if (value != null) {
        if (channel.hitLogged().compareAndSet(false, true))
          log.info("Operation Redis cache hit operation={}", operation);
        return value;
      }
    } catch (DataAccessException error) {
      unavailable(channel.connection(), error);
    } catch (JsonProcessingException | GatewayException error) {
      log.debug("Ignoring malformed Redis cache entry operation={}", operation);
    }
    return null;
  }

  public void saveFresh(String operation, String env, String system, String scope, Object value, Instant freshUntil) {
    var channel = channels.get(operation);
    if (!available(channel)) return;
    long expiresAt = freshUntil.toEpochMilli();
    if (expiresAt <= System.currentTimeMillis()) return;
    String key = redisKey(operation, env, system, scope);
    try {
      String encrypted = credentials.encrypt(JsonUtils.write(new Entry(key, expiresAt, JsonUtils.tree(value))));
      long remaining = expiresAt - System.currentTimeMillis();
      if (remaining <= 0) return;
      // A late reader cannot overwrite a newer value or extend its TTL.
      channel.connection().redis().opsForValue().setIfAbsent(key, encrypted, Duration.ofMillis(remaining));
    } catch (DataAccessException error) {
      unavailable(channel.connection(), error);
    } catch (GatewayException | IllegalArgumentException | IllegalStateException error) {
      log.warn("Operation Redis cache encryption failed operation={} reason={}",
          operation, error.getClass().getSimpleName());
    }
  }

  private static boolean available(Channel channel) {
    return channel != null && System.currentTimeMillis() >= channel.connection().retryAt().get();
  }

  private static void unavailable(Connection connection, DataAccessException error) {
    long now = System.currentTimeMillis();
    long previous = connection.retryAt().get();
    if (previous <= now && connection.retryAt().compareAndSet(previous, now + RETRY_MILLIS))
      log.warn("Operation Redis unavailable, using the source data reason={}",
          error.getClass().getSimpleName());
  }

  private static String redisKey(String operation, String env, String system, String scope) {
    return "cyt:cache:" + operation + ":v1:" + JsonUtils.sha(JsonUtils.write(List.of(env, system, scope)));
  }

  @PreDestroy
  public void close() {
    var closed = new HashSet<LettuceConnectionFactory>();
    for (var channel : channels.values()) {
      var factory = channel.connection().factory();
      if (factory != null && closed.add(factory)) factory.destroy();
    }
  }
}
