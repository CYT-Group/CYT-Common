package group.cyt.common.module.monitor.service;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import java.sql.Timestamp;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MonitoringService {
  private static final String RETAINED_OVERVIEW = """
      WITH samples AS MATERIALIZED (
        SELECT bucket_start, system, platform, operation, source, error_type,
               latency_bucket_ms, calls, errors, latency_total_ms, cost_usd
        FROM gateway_call_log_hourly WHERE bucket_start >= ? AND bucket_start < ?
        UNION ALL
        SELECT date_trunc('hour', called_at, 'UTC'), system, platform, operation, source,
               COALESCE(error_type, ''), gateway_call_log_latency_bucket(latency_ms),
               1, CASE WHEN status <> 'ok' THEN 1 ELSE 0 END, latency_ms, cost_usd
        FROM gateway_call_log WHERE called_at >= ? AND called_at < ?
      ), totals AS (
        SELECT COALESCE(SUM(calls), 0) AS total_calls,
               COALESCE(SUM(errors), 0) AS error_count,
               COALESCE(SUM(cost_usd), 0) AS cost_usd,
               COALESCE(SUM(calls) FILTER (WHERE source = 'seed'), 0) AS seed_calls
        FROM samples
      ), latency AS (
        SELECT latency_bucket_ms, SUM(SUM(calls)) OVER (ORDER BY latency_bucket_ms) AS running_count
        FROM samples GROUP BY latency_bucket_ms
      ), trend AS (
        SELECT TO_CHAR(bucket_start AT TIME ZONE 'UTC', ?) AS ts,
               SUM(calls) AS calls, SUM(errors) AS errors
        FROM samples GROUP BY ts
      ), dimensions AS (
        SELECT CASE WHEN GROUPING(platform) = 0 THEN 'platform'
                    WHEN GROUPING(operation) = 0 THEN 'operation' ELSE 'system' END AS dimension,
               COALESCE(platform, operation, system) AS name,
               SUM(calls) AS calls, SUM(errors) AS errors,
               SUM(latency_total_ms)::DOUBLE PRECISION / SUM(calls) AS avg_latency_ms,
               SUM(cost_usd) AS cost_usd
        FROM samples GROUP BY GROUPING SETS ((platform), (operation), (system))
      ), ranked AS (
        SELECT *, ROW_NUMBER() OVER (PARTITION BY dimension ORDER BY calls DESC, name) AS rank
        FROM dimensions
      ), groups AS (
        SELECT dimension, jsonb_agg(jsonb_build_object(
                 dimension, name, 'calls', calls, 'errors', errors,
                 'avg_latency_ms', avg_latency_ms, 'cost_usd', cost_usd,
                 'success_rate', (calls - errors)::DOUBLE PRECISION / calls
               ) ORDER BY calls DESC, name) AS items
        FROM ranked WHERE rank <= 100 GROUP BY dimension
      ), error_types AS (
        SELECT error_type, SUM(calls) AS count FROM samples
        WHERE error_type <> '' GROUP BY error_type
      )
      SELECT CAST(jsonb_build_object(
        'overview', jsonb_build_object(
          'total_calls', t.total_calls, 'error_count', t.error_count, 'cost_usd', t.cost_usd,
          'seed_calls', t.seed_calls,
          'success_rate', CASE WHEN t.total_calls = 0 THEN 1.0
                          ELSE (t.total_calls - t.error_count)::DOUBLE PRECISION / t.total_calls END,
          'p95_latency_ms', COALESCE((SELECT MIN(latency_bucket_ms) FROM latency
                          WHERE running_count > ROUND((t.total_calls - 1) * 0.95)), 0),
          'p50_latency_ms', COALESCE((SELECT MIN(latency_bucket_ms) FROM latency
                          WHERE running_count > ROUND((t.total_calls - 1) * 0.50)), 0)),
        'series', COALESCE((SELECT jsonb_agg(trend ORDER BY ts) FROM trend), '[]'),
        'groups', COALESCE((SELECT jsonb_object_agg(dimension, items) FROM groups), '{}'),
        'error_types', COALESCE((SELECT jsonb_agg(error_types ORDER BY error_type) FROM error_types), '[]')
      ) AS TEXT) AS data FROM totals t
      """;

  private final GatewayStore store;

  public MonitoringService(GatewayStore store) {
    this.store = store;
  }

  public record Filter(String sql, List<Object> args) {}

  public Filter callFilter(Map<String, String> query) {
    StringBuilder sql = new StringBuilder(" WHERE 1=1");
    List<Object> args = new ArrayList<>();
    for (String name : List.of("system", "platform", "operation", "status"))
      if (!query.getOrDefault(name, "").isBlank()) {
        sql.append(" AND ").append(name).append("=?");
        args.add(query.get(name));
      }
    if (!query.getOrDefault("q", "").isBlank()) {
      sql.append(" AND (operation LIKE ? OR trace_id LIKE ? OR system LIKE ?)");
      for (int i = 0; i < 3; i++) args.add("%" + query.get("q") + "%");
    }
    Instant end =
        query.getOrDefault("end", "").isBlank()
            ? Instant.now()
            : GatewayStore.timestamp(query.get("end")).toInstant();
    Instant start =
        query.getOrDefault("start", "").isBlank()
            ? end.minus(bounded(query.get("hours"), 168, 1, 2160), ChronoUnit.HOURS)
            : GatewayStore.timestamp(query.get("start")).toInstant();
    if (end.isBefore(start) || Duration.between(start, end).toDays() > 90)
      throw GatewayException.invalid("查询时间范围无效，最多 90 天");
    sql.append(" AND called_at>=? AND called_at<=?");
    args.add(Timestamp.from(start));
    args.add(Timestamp.from(end));
    return new Filter(sql.toString(), args);
  }

  public Object calls(Map<String, String> query) {
    Filter f = callFilter(query);
    int page = bounded(query.get("page"), 1, 1, 1000000),
        size = bounded(query.get("page_size"), 20, 1, 200);
    List<Object> a = new ArrayList<>(f.args());
    a.add(size);
    a.add((page - 1L) * size);
    return JsonUtils.obj(
        "total",
        store.count("SELECT COUNT(*) FROM gateway_call_log" + f.sql(), f.args().toArray()),
        "page",
        page,
        "page_size",
        size,
        "items",
        store.rows(
            "SELECT * FROM gateway_call_log"
                + f.sql()
                + " ORDER BY called_at DESC,id DESC LIMIT ? OFFSET ?",
            a.toArray()));
  }

  public Object detail(String trace) {
    return JsonUtils.obj(
        "trace_id",
        trace,
        "items",
        store.rows("SELECT * FROM gateway_call_log WHERE trace_id=? ORDER BY id", trace));
  }

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Object overview(int hours) {
    hours = bounded(Integer.toString(hours), 24, 1, 2160);
    Instant now = Instant.now(), start = now.minus(hours, ChronoUnit.HOURS);
    var bucketStart = start.truncatedTo(ChronoUnit.HOURS);
    if (JsonUtils.bool(store.one("""
        SELECT EXISTS (
          SELECT 1 FROM gateway_call_log_hourly WHERE bucket_start >= ? AND bucket_start < ?
        ) AS retained
        """, Timestamp.from(bucketStart), Timestamp.from(now)).get("retained"))) {
      return retainedOverview(hours, bucketStart, now);
    }
    Timestamp since = Timestamp.from(start);
    var summary =
        store.one(
            "SELECT COUNT(*) AS total_calls,COALESCE(SUM(CASE WHEN status<>'ok' THEN 1 ELSE 0 END),0) AS error_count,COALESCE(SUM(cost_usd),0) AS cost_usd FROM gateway_call_log WHERE called_at>=?",
            since);
    long total = ((Number) summary.get("total_calls")).longValue(),
        errors = ((Number) summary.get("error_count")).longValue();
    summary.put("success_rate", total == 0 ? 1.0 : (double) (total - errors) / total);
    summary.put("p95_latency_ms", percentile(since, total, .95));
    summary.put("p50_latency_ms", percentile(since, total, .50));
    summary.put(
        "seed_calls",
        store.count(
            "SELECT COUNT(*) FROM gateway_call_log WHERE called_at>=? AND source='seed'", since));
    boolean daily = hours > 48;
    String fmt = daily ? "YYYY-MM-DD" : "YYYY-MM-DD HH24:00";
    var counts =
        store.rows(
            "SELECT TO_CHAR(called_at AT TIME ZONE 'UTC',?) AS ts,COUNT(*) AS calls,SUM(CASE WHEN status<>'ok' THEN 1 ELSE 0 END) AS errors FROM gateway_call_log WHERE called_at>=? GROUP BY ts ORDER BY ts",
            fmt,
            since);
    return JsonUtils.obj(
        "range_hours",
        hours,
        "generated_at",
        now.toString(),
        "window_start",
        start.toString(),
        "latency_estimated",
        false,
        "overview",
        summary,
        "series",
        series(start, now, daily, counts),
        "by_platform",
        group("platform", since),
        "by_operation",
        group("operation", since),
        "by_system",
        group("system", since),
        "error_types",
        store.rows(
            "SELECT error_type,COUNT(*) AS count FROM gateway_call_log WHERE called_at>=? AND error_type IS NOT NULL GROUP BY error_type",
            since),
        "recent",
        recent(since));
  }

  private Object retainedOverview(int hours, Instant start, Instant now) {
    var since = Timestamp.from(start);
    var until = Timestamp.from(now);
    boolean daily = hours > 48;
    var row = store.one(RETAINED_OVERVIEW, since, until, since, until,
        daily ? "YYYY-MM-DD" : "YYYY-MM-DD HH24:00");
    var result = JsonUtils.read(JsonUtils.str(row, "data"));
    var groups = JsonUtils.map(result.remove("groups"));
    result.put("range_hours", hours);
    result.put("generated_at", now.toString());
    result.put("window_start", start.toString());
    result.put("latency_estimated", true);
    result.put("series", series(start, now, daily, JsonUtils.list(result.get("series"))));
    for (String dimension : List.of("platform", "operation", "system"))
      result.put("by_" + dimension, groups.getOrDefault(dimension, List.of()));
    result.put("recent", recent(since));
    return result;
  }

  private List<Map<String, Object>> recent(Timestamp since) {
    return store.rows(
        "SELECT * FROM gateway_call_log WHERE called_at>=? ORDER BY called_at DESC,id DESC LIMIT 8",
        since);
  }

  private List<Map<String, Object>> series(Instant start, Instant now, boolean daily, List<?> counts) {
    var series = new LinkedHashMap<String, Map<String, Object>>();
    var interval = daily ? ChronoUnit.DAYS : ChronoUnit.HOURS;
    var formatter = DateTimeFormatter.ofPattern(daily ? "yyyy-MM-dd" : "yyyy-MM-dd HH:00")
        .withZone(ZoneOffset.UTC);
    for (Instant cursor = start.truncatedTo(interval); !cursor.isAfter(now); cursor = cursor.plus(1, interval)) {
      String time = formatter.format(cursor);
      series.put(time, JsonUtils.obj("ts", time, "calls", 0, "errors", 0));
    }
    for (Object item : counts) {
      var row = JsonUtils.map(item);
      series.put(JsonUtils.str(row, "ts"), row);
    }
    return new ArrayList<>(series.values());
  }

  private int percentile(Timestamp since, long count, double p) {
    if (count == 0) return 0;
    var row =
        store.one(
            "SELECT latency_ms FROM gateway_call_log WHERE called_at>=? ORDER BY latency_ms LIMIT 1 OFFSET ?",
            since,
            Math.min(count - 1, Math.max(0, Math.round(p * (count - 1)))));
    return JsonUtils.integer(row.get("latency_ms"), 0);
  }

  private Object group(String field, Timestamp since) {
    return store.rows(
        "SELECT "
            + field
            + ",COUNT(*) AS calls,SUM(CASE WHEN status<>'ok' THEN 1 ELSE 0 END) AS errors,AVG(latency_ms) AS avg_latency_ms,AVG(CASE WHEN status='ok' THEN 1.0 ELSE 0 END) AS success_rate,COALESCE(SUM(cost_usd),0) AS cost_usd FROM gateway_call_log WHERE called_at>=? GROUP BY "
            + field
            + " ORDER BY calls DESC LIMIT 100",
        since);
  }

  public Object audit(Map<String, String> query) {
    StringBuilder where = new StringBuilder(" WHERE 1=1");
    List<Object> a = new ArrayList<>();
    if (!query.getOrDefault("actor", "").isBlank()) {
      where.append(" AND actor=?");
      a.add(query.get("actor"));
    }
    if (!query.getOrDefault("q", "").isBlank()) {
      where.append(" AND (action LIKE ? OR target LIKE ?)");
      a.add("%" + query.get("q") + "%");
      a.add("%" + query.get("q") + "%");
    }
    if (!query.getOrDefault("start", "").isBlank()) {
      where.append(" AND created_at>=?");
      a.add(GatewayStore.timestamp(query.get("start")));
    }
    if (!query.getOrDefault("end", "").isBlank()) {
      where.append(" AND created_at<=?");
      a.add(GatewayStore.timestamp(query.get("end")));
    }
    long total = store.count("SELECT COUNT(*) FROM gateway_admin_audit" + where, a.toArray());
    int page = bounded(query.get("page"), 1, 1, 1000000),
        size = bounded(query.get("page_size"), 20, 1, 200);
    a.add(size);
    a.add((page - 1L) * size);
    return JsonUtils.obj(
        "total",
        total,
        "page",
        page,
        "page_size",
        size,
        "items",
        store.rows(
            "SELECT * FROM gateway_admin_audit"
                + where
                + " ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?",
            a.toArray()));
  }

  public Object facets(Map<String, String> query) {
    var f = callFilter(query);
    Map<String, Object> result = new LinkedHashMap<>();
    for (String field : List.of("system", "platform", "operation"))
      result.put(
          field + "s",
          store.rows(
              "SELECT "
                  + field
                  + " AS key,COUNT(*) AS calls,SUM(CASE WHEN status<>'ok' THEN 1 ELSE 0 END) AS errors FROM gateway_call_log"
                  + f.sql()
                  + " GROUP BY "
                  + field
                  + " ORDER BY calls DESC LIMIT 1000",
              f.args().toArray()));
    return result;
  }

  public String csv(Map<String, String> query) {
    var f = callFilter(query);
    long count = store.count("SELECT COUNT(*) FROM gateway_call_log" + f.sql(), f.args().toArray());
    if (count > 10000) throw GatewayException.invalid("导出最多 10000 条，请缩小查询范围");
    List<String> fields =
        List.of(
            "trace_id",
            "called_at",
            "system",
            "platform",
            "operation",
            "status",
            "http_status",
            "latency_ms",
            "mock");
    StringBuilder csv = new StringBuilder("\uFEFF").append(String.join(",", fields)).append("\r\n");
    for (var row :
        store.rows(
            "SELECT * FROM gateway_call_log"
                + f.sql()
                + " ORDER BY called_at DESC,id DESC LIMIT 10000",
            f.args().toArray())) {
      csv.append(String.join(",", fields.stream().map(k -> cell(row.get(k))).toList()))
          .append("\r\n");
    }
    return csv.toString();
  }

  public static String cell(Object value) {
    String s = Objects.toString(value, "");
    if (s.matches("^[\\s]*[=+@-].*") || s.startsWith("\t") || s.startsWith("\r")) s = "'" + s;
    return "\"" + s.replace("\"", "\"\"") + "\"";
  }

  public static int bounded(String value, int fallback, int min, int max) {
    int n = fallback;
    if (value != null && !value.isBlank())
      try {
        n = Integer.parseInt(value);
      } catch (Exception e) {
        throw GatewayException.invalid("分页或时间范围参数必须是整数");
      }
    if (n < min || n > max) throw GatewayException.invalid("参数超出允许范围: " + min + "–" + max);
    return n;
  }
}
