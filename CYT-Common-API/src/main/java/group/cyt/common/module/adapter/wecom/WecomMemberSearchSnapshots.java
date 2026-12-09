package group.cyt.common.module.adapter.wecom;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.support.OperationRedisCache;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class WecomMemberSearchSnapshots {
  public static final String OPERATION = OperationRedisCache.WECOM_SEARCH;
  public static final String SYSTEMS_SETTING = "WEWORK_MEMBER_SEARCH_SNAPSHOT_SYSTEMS";
  private static final Logger log = LoggerFactory.getLogger(WecomMemberSearchSnapshots.class);
  private static final Duration FRESHNESS = Duration.ofSeconds(45);

  record Directory(
      List<Map<String, Object>> departmentMembers,
      Map<String, Map<String, Object>> memberDetails,
      Map<Integer, String> departmentNames) {
    Directory {
      Objects.requireNonNull(departmentMembers);
      Objects.requireNonNull(memberDetails);
      Objects.requireNonNull(departmentNames);
    }
  }

  record DepartmentMembers(Map<Integer, List<Map<String, Object>>> members) {
    DepartmentMembers {
      Objects.requireNonNull(members);
    }
  }

  record Saved(Directory directory, boolean fresh) {}

  private final GatewayStore store;
  private final GatewaySettings settings;
  private final OperationRedisCache cache;
  private final Set<String> queued = ConcurrentHashMap.newKeySet();
  private final ExecutorService refreshers = Executors.newFixedThreadPool(
      2, Thread.ofPlatform().daemon(true).name("wecom-search-refresh-", 0).factory());

  public WecomMemberSearchSnapshots(
      GatewayStore store, GatewaySettings settings, OperationRedisCache cache) {
    this.store = store;
    this.settings = settings;
    this.cache = cache;
  }

  boolean enabled(String system) {
    return enabled(settings, system);
  }

  public static boolean enabled(GatewaySettings settings, String system) {
    return settings.csv(SYSTEMS_SETTING, "").contains(system);
  }

  Saved read(String system, String key) {
    String environment = settings.current();
    String cacheScope = "snapshot:" + key;
    Directory cached = cache.read(OPERATION, environment, system, cacheScope, Directory.class);
    if (cached != null) return new Saved(cached, true);

    var row = store.one("""
        SELECT payload, refreshed_at, refreshed_at > CURRENT_TIMESTAMP - INTERVAL '45 seconds' AS fresh
        FROM gateway_wecom_member_search_snapshot
        WHERE env=? AND system=? AND scope_key=?
          AND refreshed_at > CURRENT_TIMESTAMP - INTERVAL '5 minutes'
        """, environment, system, key);
    if (row == null) return null;
    String payload = JsonUtils.str(row, "payload");
    var directory = JsonUtils.MAPPER.convertValue(
        JsonUtils.parse(payload), Directory.class);
    boolean fresh = JsonUtils.bool(row.get("fresh"));
    if (fresh) cache.saveFresh(OPERATION, environment, system, cacheScope, directory,
        Instant.parse(JsonUtils.str(row, "refreshed_at")).plus(FRESHNESS));
    return new Saved(directory, fresh);
  }

  DepartmentMembers readDepartments(String system, String key) {
    return cache.read(OPERATION, settings.current(), system, "departments:" + key, DepartmentMembers.class);
  }

  void cacheDepartments(String system, String key, Map<Integer, List<Map<String, Object>>> members,
      Instant scannedAt) {
    cache.saveFresh(OPERATION, settings.current(), system, "departments:" + key,
        new DepartmentMembers(members), scannedAt.plus(FRESHNESS));
  }

  void enqueue(String system, String key, Supplier<Directory> load) {
    if (!queued.add(system)) return;
    try {
      refreshers.execute(() -> {
        try {
          refresh(system, key, load);
        } catch (RuntimeException error) {
          String reason = error instanceof GatewayException gateway
              ? (gateway.code == null ? gateway.type : gateway.code) : error.getClass().getSimpleName();
          log.warn("WeCom member search snapshot refresh failed system={} reason={}", system, reason);
        } finally {
          queued.remove(system);
        }
      });
    } catch (RejectedExecutionException stopped) {
      queued.remove(system);
    }
  }

  boolean refresh(String system, String key, Supplier<Directory> load) {
    String environment = settings.current();
    String lease = UUID.randomUUID().toString();
    int claimed = store.update("""
        INSERT INTO gateway_wecom_member_search_snapshot AS saved (env, system, lease, lease_until)
        VALUES (?, ?, ?, CURRENT_TIMESTAMP + INTERVAL '3 minutes')
        ON CONFLICT (env, system) DO UPDATE
        SET lease=EXCLUDED.lease, lease_until=EXCLUDED.lease_until
        WHERE (saved.lease_until IS NULL OR saved.lease_until <= CURRENT_TIMESTAMP)
          AND (saved.scope_key IS DISTINCT FROM ?
               OR saved.refreshed_at <= CURRENT_TIMESTAMP - INTERVAL '45 seconds')
        """, environment, system, lease, key);
    if (claimed == 0) return false;

    boolean published = false;
    try {
      String data = JsonUtils.write(load.get());
      published = store.update("""
          UPDATE gateway_wecom_member_search_snapshot
          SET payload=?, scope_key=?, refreshed_at=CURRENT_TIMESTAMP, lease=NULL, lease_until=NULL
          WHERE env=? AND system=? AND lease=? AND lease_until > CURRENT_TIMESTAMP
          """, data, key, environment, system, lease) == 1;
      return published;
    } finally {
      if (!published) {
        // Keep any recent snapshot available and back off before attempting another refresh.
        store.update("""
            UPDATE gateway_wecom_member_search_snapshot
            SET lease=NULL, lease_until=CURRENT_TIMESTAMP + INTERVAL '20 seconds'
            WHERE env=? AND system=? AND lease=?
            """, environment, system, lease);
      }
    }
  }

  @PreDestroy
  void close() {
    refreshers.shutdownNow();
    try {
      refreshers.awaitTermination(2, TimeUnit.SECONDS);
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
    }
  }
}
