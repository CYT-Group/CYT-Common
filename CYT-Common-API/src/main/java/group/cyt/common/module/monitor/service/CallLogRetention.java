package group.cyt.common.module.monitor.service;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class CallLogRetention {
  private static final Logger log = LoggerFactory.getLogger(CallLogRetention.class);
  private static final String RAW_EXPIRY = "called_at < ? AND (status = 'ok' OR called_at < ?)";
  private static final String MOVE_EXPIRED = """
      WITH candidates AS (
        SELECT id FROM gateway_call_log
        WHERE %s
        ORDER BY called_at, id LIMIT ? FOR UPDATE SKIP LOCKED
      ), moved AS (
        DELETE FROM gateway_call_log AS detail USING candidates
        WHERE detail.id = candidates.id
        RETURNING called_at, system, platform, operation, source, error_type, latency_ms,
                  status, cost_usd
      ), rolled AS (
        INSERT INTO gateway_call_log_hourly AS hourly
          (bucket_start, system, platform, operation, source, error_type, latency_bucket_ms,
           calls, errors, latency_total_ms, cost_usd)
        SELECT date_trunc('hour', called_at, 'UTC'), system, platform, operation, source,
               COALESCE(error_type, ''), gateway_call_log_latency_bucket(latency_ms),
               COUNT(*), COUNT(*) FILTER (WHERE status <> 'ok'), SUM(latency_ms), SUM(cost_usd)
        FROM moved WHERE called_at >= ?
        GROUP BY 1, 2, 3, 4, 5, 6, 7
        ON CONFLICT (bucket_start, system, platform, operation, source, error_type, latency_bucket_ms)
        DO UPDATE SET calls = hourly.calls + EXCLUDED.calls,
                      errors = hourly.errors + EXCLUDED.errors,
                      latency_total_ms = hourly.latency_total_ms + EXCLUDED.latency_total_ms,
                      cost_usd = hourly.cost_usd + EXCLUDED.cost_usd
        RETURNING 1
      )
      SELECT COUNT(*) FILTER (WHERE status = 'ok') AS deleted_success,
             COUNT(*) FILTER (WHERE status <> 'ok') AS deleted_failure,
             COUNT(*) FILTER (WHERE called_at >= ?) AS archived
      FROM moved
      """.formatted(RAW_EXPIRY);

  private final GatewayStore store;
  private final GatewaySettings settings;

  public CallLogRetention(GatewayStore store, GatewaySettings settings) {
    this.store = store;
    this.settings = settings;
  }

  @Scheduled(cron = "${GATEWAY_CALL_RETENTION_CRON:0 30 3 * * *}", zone = "Asia/Shanghai")
  public void scheduled() {
    if (!settings.flag("GATEWAY_CALL_RETENTION_ENABLED", false)) return;
    var result = run(settings.flag("GATEWAY_CALL_RETENTION_DRY_RUN", true), null, "scheduled");
    log.info("Call log retention {}", result);
  }

  public Object manual(Map<String, Object> body, String actor) {
    boolean dryRun = JsonUtils.bool(body.get("dry_run"));
    if (!dryRun && !JsonUtils.bool(body.get("confirm")))
      throw GatewayException.invalid("清理日志需要 confirm=true，预览可使用 dry_run=true");
    Integer days = body.get("days") == null ? null
        : MonitoringService.bounded(JsonUtils.str(body, "days"), 30, 1, 36500);
    return run(dryRun, days, actor);
  }

  private Map<String, Object> run(boolean dryRun, Integer days, String actor) {
    int successDays = days == null ? setting("GATEWAY_CALL_SUCCESS_DAYS", 7, 1, 36500) : days;
    int failureDays = days == null ? setting("GATEWAY_CALL_FAILURE_DAYS", 30, successDays, 36500) : days;
    int summaryDays = setting("GATEWAY_CALL_SUMMARY_DAYS", 90, 90, 36500);
    var now = Instant.now().truncatedTo(ChronoUnit.HOURS);
    var successCutoff = Timestamp.from(now.minus(successDays, ChronoUnit.DAYS));
    var failureCutoff = Timestamp.from(now.minus(failureDays, ChronoUnit.DAYS));
    var summaryCutoff = Timestamp.from(now.minus(summaryDays, ChronoUnit.DAYS));
    var result = JsonUtils.obj(
        "ok", true, "dry_run", dryRun, "success_days", successDays,
        "failure_days", failureDays, "summary_days", summaryDays, "deleted", 0);
    if (dryRun) {
      result.putAll(store.one("""
          SELECT COUNT(*) FILTER (WHERE status = 'ok') AS expired_success,
                 COUNT(*) FILTER (WHERE status <> 'ok') AS expired_failure
          FROM gateway_call_log WHERE
          """ + RAW_EXPIRY, successCutoff, failureCutoff));
      result.put("expired_rollups",
          store.count("SELECT COUNT(*) FROM gateway_call_log_hourly WHERE bucket_start < ?", summaryCutoff));
      return result;
    }

    int batchSize = setting("GATEWAY_CALL_RETENTION_BATCH_SIZE", 5000, 1, 20000);
    int maxBatches = setting("GATEWAY_CALL_RETENTION_MAX_BATCHES", 50, 1, 200);
    long success = 0, failure = 0, archived = 0, rollups = 0;
    boolean busy = false, morePending = false, completed = false;
    try {
      for (int i = 0; i < maxBatches; i++) {
        var batch = store.atomic(() -> {
          var lock = store.one("SELECT pg_try_advisory_xact_lock(90345, 1) AS locked");
          if (!JsonUtils.bool(lock.get("locked"))) return null;
          var moved = store.one(MOVE_EXPIRED, successCutoff, failureCutoff, batchSize,
              summaryCutoff, summaryCutoff);
          int dropped = store.update("""
              DELETE FROM gateway_call_log_hourly
              WHERE ctid IN (
                SELECT ctid FROM gateway_call_log_hourly WHERE bucket_start < ?
                ORDER BY bucket_start LIMIT ? FOR UPDATE SKIP LOCKED
              )
              """, summaryCutoff, batchSize);
          var counts = new LinkedHashMap<>(moved);
          counts.put("deleted_rollups", dropped);
          return counts;
        });
        if (batch == null) {
          busy = true;
          break;
        }
        long successBatch = ((Number) batch.get("deleted_success")).longValue();
        long failureBatch = ((Number) batch.get("deleted_failure")).longValue();
        long rollupBatch = ((Number) batch.get("deleted_rollups")).longValue();
        success += successBatch;
        failure += failureBatch;
        archived += ((Number) batch.get("archived")).longValue();
        rollups += rollupBatch;
        morePending = successBatch + failureBatch == batchSize || rollupBatch == batchSize;
        if (!morePending) break;
      }
      completed = true;
    } finally {
      result.putAll(JsonUtils.obj(
          "ok", completed && !busy, "busy", busy, "more_pending", busy || morePending,
          "deleted", success + failure, "deleted_success", success, "deleted_failure", failure,
          "archived", archived, "deleted_rollups", rollups));
      try {
        store.audit(actor, "logs_purge", "gateway_call_log", result);
      } catch (RuntimeException error) {
        log.warn("Could not audit call log retention {}", result, error);
      }
    }
    return result;
  }

  private int setting(String key, int fallback, int min, int max) {
    return MonitoringService.bounded(settings.get(key), fallback, min, max);
  }
}
