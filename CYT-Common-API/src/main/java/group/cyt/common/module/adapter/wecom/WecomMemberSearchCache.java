package group.cyt.common.module.adapter.wecom;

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
import java.util.List;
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
class WecomMemberSearchCache {
  private static final Logger log = LoggerFactory.getLogger(WecomMemberSearchCache.class);
  private static final Duration TIMEOUT = Duration.ofMillis(250);
  private static final long RETRY_MILLIS = 10_000;
  private static final String REDIS_PREFIX = "cyt:cache:" + WecomMemberSearchSnapshots.OPERATION + ":v1:";

  private final LettuceConnectionFactory factory;
  private final StringRedisTemplate redis;
  private final CredentialService credentials;
  private final AtomicLong retryAt = new AtomicLong();
  private final AtomicBoolean hitLogged = new AtomicBoolean();

  private record Entry(String key, long validUntil, JsonNode data) {}

  @Autowired
  WecomMemberSearchCache(GatewaySettings settings, CredentialService credentials) {
    this.credentials = credentials;
    String url = settings.get("WEWORK_MEMBER_SEARCH_REDIS_URL");
    if (url.isBlank()) url = settings.get("REDIS_URL");
    if (!settings.csv("GATEWAY_REDIS_CACHE_OPERATIONS", WecomMemberSearchSnapshots.OPERATION)
        .contains(WecomMemberSearchSnapshots.OPERATION)) url = "";
    if (url.isBlank() || !credentials.writable()) {
      if (!url.isBlank()) log.warn("WeCom member search Redis disabled: credential master key is unavailable");
      factory = null;
      redis = null;
      return;
    }
    RedisURI uri;
    try {
      uri = RedisURI.create(url);
      if (uri.getHost() == null || !uri.getSentinels().isEmpty()) throw new IllegalArgumentException();
    } catch (IllegalArgumentException error) {
      throw new IllegalArgumentException("企微通讯录 Redis 地址须使用 redis:// 或 rediss://");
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
    factory = new LettuceConnectionFactory(server, client.build());
    factory.afterPropertiesSet();
    redis = new StringRedisTemplate(factory);
  }

  WecomMemberSearchCache(StringRedisTemplate redis, CredentialService credentials) {
    factory = null;
    this.redis = redis;
    this.credentials = credentials;
  }

  <T> T read(String env, String system, String scope, Class<T> valueType) {
    if (!available()) return null;
    String key = redisKey(env, system, scope);
    try {
      String encrypted = redis.opsForValue().get(key);
      if (encrypted == null) return null;
      Entry entry = JsonUtils.MAPPER.readValue(credentials.decrypt(encrypted), Entry.class);
      if (entry == null || !key.equals(entry.key()) || entry.validUntil() <= System.currentTimeMillis())
        return null;
      T value = JsonUtils.MAPPER.treeToValue(entry.data(), valueType);
      if (value != null) {
        if (hitLogged.compareAndSet(false, true)) log.info("WeCom member search Redis cache hit");
        return value;
      }
    } catch (DataAccessException error) {
      unavailable(error);
    } catch (JsonProcessingException | GatewayException error) {
      log.debug("Ignoring malformed WeCom member search cache entry");
    }
    return null;
  }

  void saveFresh(String env, String system, String scope, Object value, Instant freshUntil) {
    if (!available()) return;
    long expiresAt = freshUntil.toEpochMilli();
    if (expiresAt <= System.currentTimeMillis()) return;
    String key = redisKey(env, system, scope);
    try {
      String encrypted = credentials.encrypt(JsonUtils.write(new Entry(key, expiresAt, JsonUtils.tree(value))));
      long remaining = expiresAt - System.currentTimeMillis();
      if (remaining <= 0) return;
      // A late PostgreSQL reader cannot overwrite a newer value or extend its TTL.
      redis.opsForValue().setIfAbsent(key, encrypted, Duration.ofMillis(remaining));
    } catch (DataAccessException error) {
      unavailable(error);
    } catch (GatewayException | IllegalArgumentException | IllegalStateException error) {
      log.warn("WeCom member search cache encryption failed, using PostgreSQL reason={}",
          error.getClass().getSimpleName());
    }
  }

  private boolean available() {
    return redis != null && System.currentTimeMillis() >= retryAt.get();
  }

  private void unavailable(DataAccessException error) {
    long now = System.currentTimeMillis();
    long previous = retryAt.get();
    if (previous <= now && retryAt.compareAndSet(previous, now + RETRY_MILLIS))
      log.warn("WeCom member search Redis unavailable, using PostgreSQL reason={}",
          error.getClass().getSimpleName());
  }

  private static String redisKey(String env, String system, String scope) {
    return REDIS_PREFIX + JsonUtils.sha(JsonUtils.write(List.of(env, system, scope)));
  }

  @PreDestroy
  void close() {
    if (factory != null) factory.destroy();
  }
}
