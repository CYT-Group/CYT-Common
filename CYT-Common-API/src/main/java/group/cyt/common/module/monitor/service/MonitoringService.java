package group.cyt.common.module.monitor.service;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 网关运行监控、调用记录与审计查询服务。
 *
 * 兼容明细表与小时归档表联合聚合查询，提供总览统计、多维筛选分页、审计检索与 CSV 安全导出。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@Service
public class MonitoringService {
  private static final String RETAINED_OVERVIEW =
      """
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

  /**
   * 构造监控查询服务。
   *
   * @param store JDBC 持久化仓库
   */
  public MonitoringService(GatewayStore store) {
    this.store = store;
  }

  /**
   * 参数化 WHERE 过滤片段与绑定参数列表。
   *
   * @param sql 以 WHERE 1=1 开头的参数化条件语句
   * @param args 对应占位符的绑定参数列表
   */
  public record Filter(String sql, List<Object> args) {}

  /**
   * 按查询参数构建调用日志过滤条件，强制限制时间窗口不超过 90 天。
   *
   * @param query HTTP 查询参数
   * @return 参数化过滤对象
   * @throws GatewayException 时间范围非法或超过 90 天时抛出 422
   */
  public Filter callFilter(Map<String, String> query) {
    StringBuilder whereSql = new StringBuilder(" WHERE 1=1");
    List<Object> args = new ArrayList<>();
    for (String fieldName : List.of("system", "platform", "operation", "status")) {
      String value = query.getOrDefault(fieldName, "");
      if (!value.isBlank()) {
        whereSql.append(" AND ").append(fieldName).append("=?");
        args.add(value);
      }
    }
    String keyword = query.getOrDefault("q", "");
    if (!keyword.isBlank()) {
      whereSql.append(" AND (operation LIKE ? OR trace_id LIKE ? OR system LIKE ?)");
      for (int index = 0; index < 3; index++) {
        args.add("%" + keyword + "%");
      }
    }
    Instant end =
        query.getOrDefault("end", "").isBlank()
            ? Instant.now()
            : GatewayStore.timestamp(query.get("end")).toInstant();
    Instant start =
        query.getOrDefault("start", "").isBlank()
            ? end.minus(bounded(query.get("hours"), 168, 1, 2160), ChronoUnit.HOURS)
            : GatewayStore.timestamp(query.get("start")).toInstant();
    if (end.isBefore(start) || Duration.between(start, end).toDays() > 90L) {
      throw GatewayException.invalid("查询时间范围无效，最多 90 天");
    }
    whereSql.append(" AND called_at>=? AND called_at<=?");
    args.add(Timestamp.from(start));
    args.add(Timestamp.from(end));
    return new Filter(whereSql.toString(), args);
  }

  /**
   * 分页查询调用记录明细。
   *
   * @param query 筛选与分页参数
   * @return 总数、分页元信息及当前页记录列表
   */
  public Object calls(Map<String, String> query) {
    Filter filter = callFilter(query);
    int page = bounded(query.get("page"), 1, 1, 1_000_000);
    int pageSize = bounded(query.get("page_size"), 20, 1, 200);
    List<Object> pageArgs = new ArrayList<>(filter.args());
    pageArgs.add(pageSize);
    pageArgs.add((page - 1L) * pageSize);
    return JsonUtils.obj(
        "total",
        store.count("SELECT COUNT(*) FROM gateway_call_log" + filter.sql(), filter.args().toArray()),
        "page",
        page,
        "page_size",
        pageSize,
        "items",
        store.rows(
            "SELECT * FROM gateway_call_log"
                + filter.sql()
                + " ORDER BY called_at DESC,id DESC LIMIT ? OFFSET ?",
            pageArgs.toArray()));
  }

  /**
   * 按链路标识查询关联调用明细。
   *
   * @param trace 链路追踪标识
   * @return 链路标识及明细列表
   */
  public Object detail(String trace) {
    return JsonUtils.obj(
        "trace_id",
        trace,
        "items",
        store.rows("SELECT * FROM gateway_call_log WHERE trace_id=? ORDER BY id", trace));
  }

  /**
   * 汇总指定小时窗口内的调用总览、趋势序列、维度排行与最近调用；若窗口内存在归档数据则自动走联合汇总查询。
   *
   * @param hours 统计窗口小时数（1–2160）
   * @return 总览响应对象
   */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Object overview(int hours) {
    int boundedHours = bounded(Integer.toString(hours), 24, 1, 2160);
    Instant now = Instant.now();
    Instant start = now.minus(boundedHours, ChronoUnit.HOURS);
    Instant bucketStart = start.truncatedTo(ChronoUnit.HOURS);
    var retainedCheck =
        store.one(
            """
            SELECT EXISTS (
              SELECT 1 FROM gateway_call_log_hourly WHERE bucket_start >= ? AND bucket_start < ?
            ) AS retained
            """,
            Timestamp.from(bucketStart),
            Timestamp.from(now));
    if (JsonUtils.bool(retainedCheck.get("retained"))) {
      return retainedOverview(boundedHours, bucketStart, now);
    }
    Timestamp since = Timestamp.from(start);
    // 合并总次数、错误数、费用与 seed 计数为单次扫描，避免重复扫表。
    var summary =
        store.one(
            """
            SELECT
                COUNT(*) AS total_calls,
                COALESCE(SUM(CASE WHEN status <> 'ok' THEN 1 ELSE 0 END), 0) AS error_count,
                COALESCE(SUM(cost_usd), 0) AS cost_usd,
                COALESCE(SUM(CASE WHEN source = 'seed' THEN 1 ELSE 0 END), 0) AS seed_calls
            FROM gateway_call_log
            WHERE called_at >= ?
            """,
            since);
    long total = ((Number) summary.get("total_calls")).longValue();
    long errors = ((Number) summary.get("error_count")).longValue();
    summary.put("success_rate", total == 0L ? 1.0 : (double) (total - errors) / total);
    int[] latencyPercentiles = percentiles(since, total);
    summary.put("p95_latency_ms", latencyPercentiles[0]);
    summary.put("p50_latency_ms", latencyPercentiles[1]);
    boolean daily = boundedHours > 48;
    String format = daily ? "YYYY-MM-DD" : "YYYY-MM-DD HH24:00";
    var counts =
        store.rows(
            "SELECT TO_CHAR(called_at AT TIME ZONE 'UTC',?) AS ts,COUNT(*) AS calls,"
                + "SUM(CASE WHEN status<>'ok' THEN 1 ELSE 0 END) AS errors "
                + "FROM gateway_call_log WHERE called_at>=? GROUP BY ts ORDER BY ts",
            format,
            since);
    return JsonUtils.obj(
        "range_hours",
        boundedHours,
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
            "SELECT error_type,COUNT(*) AS count FROM gateway_call_log "
                + "WHERE called_at>=? AND error_type IS NOT NULL GROUP BY error_type",
            since),
        "recent",
        recent(since));
  }

  /**
   * 分页查询后台管理审计日志。
   *
   * @param query 筛选与分页参数
   * @return 总数、分页元信息与审计记录列表
   */
  public Object audit(Map<String, String> query) {
    StringBuilder whereSql = new StringBuilder(" WHERE 1=1");
    List<Object> args = new ArrayList<>();
    if (!query.getOrDefault("actor", "").isBlank()) {
      whereSql.append(" AND actor=?");
      args.add(query.get("actor"));
    }
    if (!query.getOrDefault("q", "").isBlank()) {
      whereSql.append(" AND (action LIKE ? OR target LIKE ?)");
      args.add("%" + query.get("q") + "%");
      args.add("%" + query.get("q") + "%");
    }
    if (!query.getOrDefault("start", "").isBlank()) {
      whereSql.append(" AND created_at>=?");
      args.add(GatewayStore.timestamp(query.get("start")));
    }
    if (!query.getOrDefault("end", "").isBlank()) {
      whereSql.append(" AND created_at<=?");
      args.add(GatewayStore.timestamp(query.get("end")));
    }
    long total = store.count("SELECT COUNT(*) FROM gateway_admin_audit" + whereSql, args.toArray());
    int page = bounded(query.get("page"), 1, 1, 1_000_000);
    int pageSize = bounded(query.get("page_size"), 20, 1, 200);
    args.add(pageSize);
    args.add((page - 1L) * pageSize);
    return JsonUtils.obj(
        "total",
        total,
        "page",
        page,
        "page_size",
        pageSize,
        "items",
        store.rows(
            "SELECT * FROM gateway_admin_audit"
                + whereSql
                + " ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?",
            args.toArray()));
  }

  /**
   * 按系统、平台和操作三个维度统计当前筛选范围内的调用分布。
   *
   * @param query 筛选参数
   * @return 各维度聚合列表
   */
  public Object facets(Map<String, String> query) {
    Filter filter = callFilter(query);
    Map<String, Object> result = new LinkedHashMap<>();
    for (String field : List.of("system", "platform", "operation")) {
      result.put(
          field + "s",
          store.rows(
              "SELECT "
                  + field
                  + " AS key,COUNT(*) AS calls,SUM(CASE WHEN status<>'ok' THEN 1 ELSE 0 END) AS errors "
                  + "FROM gateway_call_log"
                  + filter.sql()
                  + " GROUP BY "
                  + field
                  + " ORDER BY calls DESC LIMIT 1000",
              filter.args().toArray()));
    }
    return result;
  }

  /**
   * 将筛选命中的调用记录导出为带 UTF-8 BOM 的 CSV 文本，并对公式注入前缀做转义。
   *
   * @param query 筛选参数
   * @return CSV 文本
   * @throws GatewayException 导出行数超过 10000 条时抛出 422
   */
  public String csv(Map<String, String> query) {
    Filter filter = callFilter(query);
    long count =
        store.count("SELECT COUNT(*) FROM gateway_call_log" + filter.sql(), filter.args().toArray());
    if (count > 10_000L) {
      throw GatewayException.invalid("导出最多 10000 条，请缩小查询范围");
    }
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
            "SELECT trace_id,called_at,system,platform,operation,status,http_status,latency_ms,mock "
                + "FROM gateway_call_log"
                + filter.sql()
                + " ORDER BY called_at DESC,id DESC LIMIT 10000",
            filter.args().toArray())) {
      csv.append(String.join(",", fields.stream().map(field -> cell(row.get(field))).toList()))
          .append("\r\n");
    }
    return csv.toString();
  }

  /**
   * 格式化单个 CSV 单元格并防御表格软件公式注入。
   *
   * @param value 字段原值
   * @return 双引号包裹且安全转义的单元格文本
   */
  public static String cell(Object value) {
    String text = Objects.toString(value, "");
    if (text.matches("^[\\s]*[=+@-].*") || text.startsWith("\t") || text.startsWith("\r")) {
      text = "'" + text;
    }
    return "\"" + text.replace("\"", "\"\"") + "\"";
  }

  /**
   * 解析并限制整型分页或时间范围参数边界。
   *
   * @param value 原始字符串参数，为空时使用默认值
   * @param fallback 默认值
   * @param min 允许最小值（含）
   * @param max 允许最大值（含）
   * @return 合法范围内的整数
   * @throws GatewayException 非整数或越界时抛出 422
   */
  public static int bounded(String value, int fallback, int min, int max) {
    int parsed = fallback;
    if (value != null && !value.isBlank()) {
      try {
        parsed = Integer.parseInt(value);
      } catch (Exception error) {
        throw GatewayException.invalid("分页或时间范围参数必须是整数");
      }
    }
    if (parsed < min || parsed > max) {
      throw GatewayException.invalid("参数超出允许范围: " + min + "–" + max);
    }
    return parsed;
  }

  private Object retainedOverview(int hours, Instant start, Instant now) {
    var since = Timestamp.from(start);
    var until = Timestamp.from(now);
    boolean daily = hours > 48;
    var row =
        store.one(
            RETAINED_OVERVIEW, since, until, since, until, daily ? "YYYY-MM-DD" : "YYYY-MM-DD HH24:00");
    var result = JsonUtils.read(JsonUtils.str(row, "data"));
    var groups = JsonUtils.map(result.remove("groups"));
    result.put("range_hours", hours);
    result.put("generated_at", now.toString());
    result.put("window_start", start.toString());
    result.put("latency_estimated", true);
    result.put("series", series(start, now, daily, JsonUtils.list(result.get("series"))));
    for (String dimension : List.of("platform", "operation", "system")) {
      result.put("by_" + dimension, groups.getOrDefault(dimension, List.of()));
    }
    result.put("recent", recent(since));
    return result;
  }

  private List<Map<String, Object>> recent(Timestamp since) {
    return store.rows(
        "SELECT * FROM gateway_call_log WHERE called_at>=? ORDER BY called_at DESC,id DESC LIMIT 8",
        since);
  }

  private List<Map<String, Object>> series(
      Instant start, Instant now, boolean daily, List<?> counts) {
    var buckets = new LinkedHashMap<String, Map<String, Object>>();
    var interval = daily ? ChronoUnit.DAYS : ChronoUnit.HOURS;
    var formatter =
        DateTimeFormatter.ofPattern(daily ? "yyyy-MM-dd" : "yyyy-MM-dd HH:00")
            .withZone(ZoneOffset.UTC);
    for (Instant cursor = start.truncatedTo(interval);
        !cursor.isAfter(now);
        cursor = cursor.plus(1, interval)) {
      String timeLabel = formatter.format(cursor);
      buckets.put(timeLabel, JsonUtils.obj("ts", timeLabel, "calls", 0, "errors", 0));
    }
    for (Object item : counts) {
      var row = JsonUtils.map(item);
      buckets.put(JsonUtils.str(row, "ts"), row);
    }
    return new ArrayList<>(buckets.values());
  }

  /** 单次排序窗口同时计算 P95 与 P50，保持与原 ROUND(p * (count - 1)) 下标语义完全一致。 */
  private int[] percentiles(Timestamp since, long count) {
    if (count == 0L) {
      return new int[] {0, 0};
    }
    long p95Index = Math.min(count - 1L, Math.max(0L, Math.round(0.95 * (count - 1L))));
    long p50Index = Math.min(count - 1L, Math.max(0L, Math.round(0.50 * (count - 1L))));
    var row =
        store.one(
            """
            WITH ordered AS (
                SELECT
                    latency_ms,
                    ROW_NUMBER() OVER (ORDER BY latency_ms) - 1 AS pos
                FROM gateway_call_log
                WHERE called_at >= ?
            )
            SELECT
                COALESCE(MAX(CASE WHEN pos = ? THEN latency_ms END), 0) AS p95_latency_ms,
                COALESCE(MAX(CASE WHEN pos = ? THEN latency_ms END), 0) AS p50_latency_ms
            FROM ordered
            WHERE pos IN (?, ?)
            """,
            since,
            p95Index,
            p50Index,
            p95Index,
            p50Index);
    return new int[] {
      JsonUtils.integer(row.get("p95_latency_ms"), 0),
      JsonUtils.integer(row.get("p50_latency_ms"), 0)
    };
  }

  private Object group(String field, Timestamp since) {
    return store.rows(
        "SELECT "
            + field
            + ",COUNT(*) AS calls,"
            + "SUM(CASE WHEN status<>'ok' THEN 1 ELSE 0 END) AS errors,"
            + "AVG(latency_ms) AS avg_latency_ms,"
            + "AVG(CASE WHEN status='ok' THEN 1.0 ELSE 0 END) AS success_rate,"
            + "COALESCE(SUM(cost_usd),0) AS cost_usd "
            + "FROM gateway_call_log WHERE called_at>=? GROUP BY "
            + field
            + " ORDER BY calls DESC LIMIT 100",
        since);
  }
}
