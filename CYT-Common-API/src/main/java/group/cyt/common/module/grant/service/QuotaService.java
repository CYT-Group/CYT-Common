package group.cyt.common.module.grant.service;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * 滑动窗口配额限流服务。
 *
 * 支持进程内内存窗口与跨实例 Redis Lua 滑动窗口；Redis 客户端配置 250ms 快速超时与 10 秒熔断退避，异常时自动降级到本机内存计数。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@Service
public class QuotaService implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(QuotaService.class);
  private static final Duration REDIS_TIMEOUT = Duration.ofMillis(250);
  private static final long REDIS_RETRY_BACKOFF_MS = 10_000L;
  // 允许时返回 1；超限时返回负的剩余毫秒数（-remainingMs），便于准确生成 Retry-After。
  private static final DefaultRedisScript<Long> SCRIPT =
      new DefaultRedisScript<>(
          "local now=tonumber(ARGV[1]); local win=tonumber(ARGV[2]); local lim=tonumber(ARGV[3]); "
              + "redis.call('ZREMRANGEBYSCORE',KEYS[1],'-inf',now-win); "
              + "local n=redis.call('ZCARD',KEYS[1]); "
              + "if n>=lim then "
              + "local oldest=redis.call('ZRANGE',KEYS[1],0,0,'WITHSCORES'); "
              + "local rem=win; "
              + "if oldest[2] then rem=math.max(1, win-(now-tonumber(oldest[2]))) end; "
              + "return -rem; end; "
              + "redis.call('ZADD',KEYS[1],now,ARGV[4]); redis.call('PEXPIRE',KEYS[1],win); return 1",
          Long.class);

  private final Map<String, Deque<Long>> buckets = new ConcurrentHashMap<>();
  private final AtomicLong redisRetryAt = new AtomicLong();
  private LettuceConnectionFactory factory;
  private StringRedisTemplate redis;
  private volatile boolean fallback;

  private QuotaService() {}

  /**
   * 创建仅使用进程内内存窗口的独立实例，供不依赖 Spring 容器的适配器执行上游限流。
   *
   * @return 内存模式配额服务
   */
  public static QuotaService inMemory() {
    return new QuotaService();
  }

  /**
   * Spring 注入构造函数，按 REDIS_URL 按需初始化带超时保护的 Redis 配额连接。
   *
   * @param settings 网关配置
   */
  @Autowired
  public QuotaService(GatewaySettings settings) {
    String url = settings.get("REDIS_URL");
    if (!url.isBlank()) {
      URI uri = URI.create(url);
      var config =
          new RedisStandaloneConfiguration(
              uri.getHost(), uri.getPort() < 0 ? 6379 : uri.getPort());
      if (uri.getUserInfo() != null) {
        String[] userInfo = uri.getUserInfo().split(":", 2);
        if (userInfo.length == 2) {
          if (!userInfo[0].isBlank()) {
            config.setUsername(userInfo[0]);
          }
          config.setPassword(userInfo[1]);
        } else {
          config.setPassword(userInfo[0]);
        }
      }
      if (uri.getPath() != null && uri.getPath().length() > 1) {
        config.setDatabase(Integer.parseInt(uri.getPath().substring(1)));
      }
      var clientOptions =
          ClientOptions.builder()
              .socketOptions(SocketOptions.builder().connectTimeout(REDIS_TIMEOUT).build())
              .build();
      var clientBuilder =
          LettuceClientConfiguration.builder()
              .commandTimeout(REDIS_TIMEOUT)
              .shutdownTimeout(Duration.ZERO)
              .clientOptions(clientOptions);
      if ("rediss".equalsIgnoreCase(uri.getScheme())) {
        clientBuilder.useSsl();
      }
      factory = new LettuceConnectionFactory(config, clientBuilder.build());
      factory.afterPropertiesSet();
      redis = new StringRedisTemplate(factory);
    }
  }

  /**
   * 解析形如 {@code 60/min} 的配额表达式为 [上限次数, 窗口毫秒数]。
   *
   * @param quota 配额表达式
   * @return 长度为 2 的数组，索引 0 为次数上限，索引 1 为窗口毫秒数
   * @throws GatewayException 表达式格式或数值范围非法时抛出 422
   */
  public static long[] parse(String quota) {
    try {
      String[] parts = quota.split("/", 2);
      long limit = Long.parseLong(parts[0]);
      long windowMillis =
          switch (parts[1]) {
            case "s", "sec", "second" -> 1000L;
            case "m", "min", "minute" -> 60_000L;
            case "h", "hour" -> 3_600_000L;
            case "d", "day" -> 86_400_000L;
            default -> throw new IllegalArgumentException();
          };
      if (limit < 1L || limit > 1_000_000L) {
        throw new IllegalArgumentException();
      }
      return new long[] {limit, windowMillis};
    } catch (Exception error) {
      throw GatewayException.invalid("配额格式无效，例如 60/min");
    }
  }

  /**
   * 返回当前实际生效的配额后端类型（redis 或 memory）。
   *
   * @return 配额后端标识
   */
  public String backend() {
    return redis == null || fallback ? "memory" : "redis";
  }

  /**
   * 扣减一次配额；若当前窗口已达上限则抛出 429 异常。
   *
   * @param key 限流维度键（例如 system:operation 或 platform:name）
   * @param quota 配额表达式，为空时不限流
   * @throws GatewayException 超过配额上限时抛出 429 quota_exceeded
   */
  public void consume(String key, String quota) {
    if (quota == null || quota.isBlank()) {
      return;
    }
    long[] parsed = parse(quota);
    long limit = parsed[0];
    long windowMillis = parsed[1];
    long now = System.currentTimeMillis();
    if (redis != null && now >= redisRetryAt.get()) {
      try {
        Long result =
            redis.execute(
                SCRIPT,
                List.of("cyt:quota:" + key),
                Long.toString(now),
                Long.toString(windowMillis),
                Long.toString(limit),
                JsonUtils.random(18));
        fallback = false;
        if (!Long.valueOf(1L).equals(result)) {
          long retryMillis = result != null && result < 0L ? -result : windowMillis;
          throw limited(parsed, retryMillis);
        }
        return;
      } catch (GatewayException error) {
        throw error;
      } catch (Exception error) {
        long previous = redisRetryAt.get();
        if (previous <= now && redisRetryAt.compareAndSet(previous, now + REDIS_RETRY_BACKOFF_MS)) {
          log.warn(
              "Redis quota unavailable, falling back to process memory, type={}",
              error.getClass().getSimpleName());
        }
        fallback = true;
      }
    }
    var bucket = buckets.computeIfAbsent(key, bucketKey -> new ArrayDeque<>());
    synchronized (bucket) {
      while (!bucket.isEmpty() && bucket.peekFirst() <= now - windowMillis) {
        bucket.removeFirst();
      }
      if (bucket.size() >= limit) {
        throw limited(parsed, windowMillis - (now - bucket.peekFirst()));
      }
      bucket.addLast(now);
    }
  }

  /**
   * 销毁 Redis 连接工厂，释放底层网络资源。
   */
  @PreDestroy
  @Override
  public void close() {
    if (factory != null) {
      factory.destroy();
    }
  }

  private GatewayException limited(long[] parsed, long remainingMillis) {
    // CYT-CS 的 mabang_sync.py 依赖 "quota_exceeded" 判断配额打满后等待重试，
    // 需与旧 Python 网关保持一致的 type 与 detail 结构。
    var error =
        new GatewayException(429, "quota_exceeded", "调用频率超过配额", true)
            .detail(
                JsonUtils.obj(
                    "limit",
                    parsed[0],
                    "window_seconds",
                    parsed[1] / 1000L,
                    "backend",
                    backend()));
    error.retryAfter = (int) Math.max(1L, (remainingMillis + 999L) / 1000L);
    return error;
  }
}
