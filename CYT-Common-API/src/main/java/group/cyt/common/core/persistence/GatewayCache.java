package group.cyt.common.core.persistence;

import group.cyt.common.core.config.GatewaySettings;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 网关轻量配置与只读元数据短期缓存。
 *
 * 仅用于有界的小型配置与授权数据（系统状态、授权规则、API Key 哈希、自定义接口定义及严格非敏感配置），
 * 严禁缓存交易流水或敏感凭据原文。写路径通过立即失效与事务提交后再次失效保证一致性，TTL 仅作多实例兜底。
 *
 * @author Antigravity
 * @date 2026-12-22 10:48:00
 */
@Component
public class GatewayCache {
  private static final Logger log = LoggerFactory.getLogger(GatewayCache.class);
  private static final long DEFAULT_TTL_MS = 15_000L;
  private static final long MAX_TTL_MS = 300_000L;
  private static final int DEFAULT_MAX_ENTRIES = 1024;

  private record Entry<T>(T value, long expiresAtMillis) {
    boolean expired(long nowMillis) {
      return nowMillis >= expiresAtMillis;
    }
  }

  private final long ttlMillis;
  private final int maxEntries;
  private final ConcurrentHashMap<String, Entry<Boolean>> systems = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Entry<Optional<Map<String, Object>>>> apiKeys =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Entry<List<Map<String, Object>>>> grants =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Entry<Optional<String>>> publicSecrets =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Entry<Optional<Map<String, Object>>>> customApis =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Entry<Optional<Map<String, Object>>>> modules =
      new ConcurrentHashMap<>();

  /**
   * 由 Spring 容器构造，读取 GATEWAY_CONFIG_CACHE_TTL_MS 配置（默认 15000 毫秒）。
   *
   * @param settings 网关环境配置
   */
  @Autowired
  public GatewayCache(GatewaySettings settings) {
    this(parseTtl(settings.get("GATEWAY_CONFIG_CACHE_TTL_MS")), DEFAULT_MAX_ENTRIES);
  }

  private GatewayCache(long ttlMillis, int maxEntries) {
    this.ttlMillis = Math.max(0L, Math.min(MAX_TTL_MS, ttlMillis));
    this.maxEntries = Math.max(16, maxEntries);
  }

  /**
   * 创建关闭缓存的实例，供不经 Spring 容器、在同一测例中动态调整 Mock 返回值的单元测试使用。
   *
   * @return 禁用状态的缓存实例
   */
  public static GatewayCache disabled() {
    return new GatewayCache(0L, DEFAULT_MAX_ENTRIES);
  }

  /**
   * 创建指定过期时间的独立缓存实例，供缓存命中与失效测试使用。
   *
   * @param ttlMillis 缓存过期毫秒数，0 表示禁用
   * @return 缓存实例
   */
  public static GatewayCache withTtlMillis(long ttlMillis) {
    return new GatewayCache(ttlMillis, DEFAULT_MAX_ENTRIES);
  }

  /**
   * 判断缓存是否处于启用状态。
   *
   * @return TTL 大于 0 时返回 true
   */
  public boolean enabled() {
    return ttlMillis > 0L;
  }

  /**
   * 获取或加载调用方系统的启用状态。
   *
   * @param system 系统标识
   * @param loader 缓存未命中时的数据加载器
   * @return 系统是否启用
   */
  public Boolean getSystemEnabled(String system, Supplier<Boolean> loader) {
    return getOrLoad(systems, "systems", system, loader);
  }

  /**
   * 获取或加载未吊销的 API Key 元数据（仅含哈希，不含明文密钥）。
   *
   * @param prefix API Key 前缀
   * @param loader 缓存未命中时的数据加载器
   * @return 密钥记录（不存在时为 Optional.empty()）
   */
  public Optional<Map<String, Object>> getApiKey(
      String prefix, Supplier<Optional<Map<String, Object>>> loader) {
    return getOrLoad(apiKeys, "apiKeys", prefix, loader);
  }

  /**
   * 获取或加载指定调用方系统的全部授权规则快照。
   *
   * @param system 系统标识
   * @param loader 缓存未命中时的数据加载器
   * @return 不可变授权规则列表
   */
  public List<Map<String, Object>> getGrants(
      String system, Supplier<List<Map<String, Object>>> loader) {
    return getOrLoad(grants, "grants", system, loader);
  }

  /**
   * 写入严格非敏感的公开配置值（或缺失占位）。
   *
   * @param env 环境标识
   * @param name 变量名
   * @param value 配置值或 Optional.empty()
   */
  public void putPublicSecret(String env, String name, Optional<String> value) {
    if (!enabled() || env == null || name == null || value == null) {
      return;
    }
    putBounded(publicSecrets, "publicSecrets", env + ":" + name, value);
  }

  /**
   * 查询已缓存的非敏感配置值，不触发回源。
   *
   * @param env 环境标识
   * @param name 变量名
   * @return 命中时返回 Optional 值，未命中或已过期返回 null
   */
  public Optional<String> peekPublicSecret(String env, String name) {
    if (!enabled() || env == null || name == null) {
      return null;
    }
    String cacheKey = env + ":" + name;
    Entry<Optional<String>> entry = publicSecrets.get(cacheKey);
    if (entry == null) {
      return null;
    }
    if (entry.expired(System.currentTimeMillis())) {
      publicSecrets.remove(cacheKey, entry);
      return null;
    }
    return entry.value();
  }

  /**
   * 获取或加载自定义接口定义。
   *
   * @param key 接口缓存键
   * @param loader 缓存未命中时的数据加载器
   * @return 接口定义记录
   */
  public Optional<Map<String, Object>> getCustomApi(
      String key, Supplier<Optional<Map<String, Object>>> loader) {
    return getOrLoad(customApis, "customApis", key, loader);
  }

  /**
   * 获取或加载自定义模块定义。
   *
   * @param key 模块标识
   * @param loader 缓存未命中时的数据加载器
   * @return 模块定义记录
   */
  public Optional<Map<String, Object>> getModule(
      String key, Supplier<Optional<Map<String, Object>>> loader) {
    return getOrLoad(modules, "modules", key, loader);
  }

  /**
   * 失效指定系统或全部系统的启用状态缓存。
   *
   * @param system 系统标识，为空时清空全部系统缓存
   */
  public void invalidateSystem(String system) {
    invalidate(
        () -> {
          if (system == null || system.isBlank()) {
            systems.clear();
          } else {
            systems.remove(system);
          }
        });
  }

  /** 失效全部 API Key 缓存，适用于按 ID 吊销密钥时无法直接获知前缀的场景。 */
  public void invalidateApiKeys() {
    invalidate(apiKeys::clear);
  }

  /**
   * 按前缀失效单个 API Key 缓存。
   *
   * @param prefix 密钥前缀，为空时清空全部 API Key 缓存
   */
  public void invalidateApiKey(String prefix) {
    invalidate(
        () -> {
          if (prefix == null || prefix.isBlank()) {
            apiKeys.clear();
          } else {
            apiKeys.remove(prefix);
          }
        });
  }

  /**
   * 失效指定调用方系统的授权规则缓存。
   *
   * @param system 系统标识，为空时清空全部授权缓存
   */
  public void invalidateGrants(String system) {
    invalidate(
        () -> {
          if (system == null || system.isBlank()) {
            grants.clear();
          } else {
            grants.remove(system);
          }
        });
  }

  /**
   * 失效指定环境下的全部非敏感配置缓存。
   *
   * @param env 环境标识，为空时清空全部非敏感配置缓存
   */
  public void invalidatePublicSecrets(String env) {
    invalidate(
        () -> {
          if (env == null || env.isBlank()) {
            publicSecrets.clear();
          } else {
            publicSecrets.keySet().removeIf(cacheKey -> cacheKey.startsWith(env + ":"));
          }
        });
  }

  /**
   * 失效指定环境下的单个非敏感配置缓存。
   *
   * @param env 环境标识
   * @param name 变量名
   */
  public void invalidatePublicSecret(String env, String name) {
    invalidate(
        () -> {
          if (env == null || name == null) {
            publicSecrets.clear();
          } else {
            publicSecrets.remove(env + ":" + name);
          }
        });
  }

  /** 失效全部自定义接口定义缓存。 */
  public void invalidateCustomApis() {
    invalidate(customApis::clear);
  }

  /** 失效全部自定义模块及关联接口定义缓存。 */
  public void invalidateModules() {
    invalidate(
        () -> {
          modules.clear();
          customApis.clear();
        });
  }

  /** 清空全部缓存分区。 */
  public void invalidateAll() {
    invalidate(
        () -> {
          systems.clear();
          apiKeys.clear();
          grants.clear();
          publicSecrets.clear();
          customApis.clear();
          modules.clear();
        });
  }

  private static long parseTtl(String raw) {
    if (raw == null || raw.isBlank()) {
      return DEFAULT_TTL_MS;
    }
    try {
      return Long.parseLong(raw.trim());
    } catch (NumberFormatException error) {
      log.warn("Invalid GATEWAY_CONFIG_CACHE_TTL_MS, using defaultTtlMs={}", DEFAULT_TTL_MS);
      return DEFAULT_TTL_MS;
    }
  }

  private <T> T getOrLoad(
      ConcurrentHashMap<String, Entry<T>> map, String region, String key, Supplier<T> loader) {
    if (!enabled() || key == null) {
      return loader.get();
    }
    long now = System.currentTimeMillis();
    Entry<T> cached = map.get(key);
    if (cached != null && !cached.expired(now)) {
      return cached.value();
    }
    T loaded = loader.get();
    if (loaded != null) {
      putBounded(map, region, key, loaded);
    }
    return loaded;
  }

  private <T> void putBounded(
      ConcurrentHashMap<String, Entry<T>> map, String region, String key, T value) {
    long now = System.currentTimeMillis();
    if (map.size() >= maxEntries && !map.containsKey(key)) {
      map.entrySet().removeIf(entry -> entry.getValue().expired(now));
      if (map.size() >= maxEntries) {
        log.warn("Gateway cache capacity exceeded, clearing region={} limit={}", region, maxEntries);
        map.clear();
      }
    }
    map.put(key, new Entry<>(value, now + ttlMillis));
  }

  private void invalidate(Runnable action) {
    // 先立即清除防止同事务后续读到旧值，事务提交后再清除一次防止并发读回填脏数据。
    action.run();
    if (TransactionSynchronizationManager.isActualTransactionActive()
        && TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              action.run();
            }
          });
    }
  }
}
