package group.cyt.common.module.gateway.service;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.winit.WinitReturnError;
import jakarta.annotation.PreDestroy;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 异步脱敏并批量持久化网关调用日志。
 *
 * 将摘要脱敏、JSON 序列化与数据库写入从 HTTP 请求线程解耦，通过有界队列与固定批次 JDBC 写入降低主库写放大。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@Service
public class CallLogService {
  private static final Logger log = LoggerFactory.getLogger(CallLogService.class);
  private static final int QUEUE_CAPACITY = 4096;
  private static final int MAX_BATCH_SIZE = 100;
  private static final long BATCH_WAIT_MS = 250L;
  private static final List<String> INSERT_COLUMNS =
      List.of(
          "trace_id",
          "system",
          "operation",
          "platform",
          "status",
          "http_status",
          "error_type",
          "error_message",
          "latency_ms",
          "request_summary",
          "response_summary",
          "mock",
          "idempotency_key",
          "source",
          "called_at");
  private static final Set<String> QUOTE_STEPS =
      Set.of(
          "firstStep",
          "getOrderDetails",
          "addMerchandise",
          "queryMerchandises",
          "secondStep",
          "batchUpdateOrderMerchandise",
          "queryBillingSize",
          "savePackageInfo",
          "list",
          "queryPSCListByOrderNo");
  private static final Pattern QUOTE_FIELD =
      Pattern.compile(
          "(?i)税号|(?<![a-z])vat(?:no|number)?(?![a-z])|buyerPostcode|邮编|buyerCity|buyerState|"
              + "customerOrderNo|warehouseCode|handleStrategy|handleMethod|merchandiseCode|权限|授权");
  private static final Pattern SECRET =
      Pattern.compile(
          "(?i).*(password|secret|token|authorization|api.?key|private.?key|signature|sign|content_base64|body_base64|raw|ciphertext|field_info|birthday|hire_date).*");
  private static final Set<String> CONTENT =
      Set.of(
          "body",
          "body_text",
          "body_html",
          "thumbnail_url",
          "text",
          "html",
          "content",
          "snippet",
          "email",
          "vatno",
          "to",
          "cc",
          "bcc",
          "recipients",
          "signers",
          "documents",
          "fields",
          "apply_data",
          "payload",
          "summary_list",
          "comments",
          "timeline",
          "steps",
          "notes",
          "business_forms",
          "pending_approvers",
          "values");
  private static final Set<String> ALLOWED_UPSTREAM_REASONS =
      Set.of(
          "rateLimitExceeded",
          "userRateLimitExceeded",
          "dailyLimitExceeded",
          "quotaExceeded",
          "insufficientPermissions",
          "forbidden",
          "domainPolicy",
          "accessNotConfigured",
          "authError",
          "invalidCredentials",
          "backendError",
          "notFound",
          "badRequest");

  private sealed interface QueueItem permits PendingRecord, FlushBarrier {}

  private record PendingRecord(
      String trace,
      String system,
      String operation,
      String platform,
      String status,
      int httpStatus,
      String errorType,
      String errorMessage,
      int latencyMs,
      boolean privateData,
      Object request,
      Object response,
      boolean mock,
      String idempotency,
      Timestamp calledAt)
      implements QueueItem {}

  private record FlushBarrier(CompletableFuture<Void> done) implements QueueItem {}

  private final GatewayStore store;
  private final BlockingQueue<QueueItem> queue = new LinkedBlockingQueue<>(QUEUE_CAPACITY);
  private final AtomicBoolean running = new AtomicBoolean(true);
  private final Thread worker;

  /**
   * 构造调用日志服务并启动后台单线程批量写入工作线程。
   *
   * @param store JDBC 持久化仓库
   */
  public CallLogService(GatewayStore store) {
    this.store = store;
    this.worker =
        Thread.ofPlatform().daemon(true).name("gateway-call-log-batch").start(this::drainLoop);
  }

  /**
   * 对请求或响应对象执行递归脱敏与截断，隐藏凭据、正文内容与 URL 查询参数。
   *
   * @param value 待脱敏对象
   * @return 脱敏后的对象副本
   */
  public Object redact(Object value) {
    return redact(value, 0);
  }

  /**
   * 将单次网关调用记录异步入队；队列满时丢弃并输出告警日志，不阻塞业务请求。
   *
   * @param trace 链路标识
   * @param system 调用方系统标识
   * @param operation 操作标识
   * @param platform 平台标识
   * @param latency 耗时（毫秒）
   * @param request 请求参数对象
   * @param response 响应结果对象
   * @param mock 是否为模拟调用
   * @param idempotency 可选幂等键
   * @param error 可选业务异常，成功时为 null
   */
  public void record(
      String trace,
      String system,
      String operation,
      String platform,
      long latency,
      Object request,
      Object response,
      boolean mock,
      String idempotency,
      GatewayException error) {
    if (!running.get()) {
      return;
    }
    try {
      boolean privateData = isPrivateOperation(platform, operation, request);
      var item =
          new PendingRecord(
              trace,
              system,
              operation,
              platform,
              error == null ? "ok" : "error",
              error == null ? 200 : error.status,
              error == null ? null : error.type,
              error == null ? null : safeError(operation, error),
              (int) Math.min(Integer.MAX_VALUE, latency),
              privateData,
              privateData ? null : request,
              privateData ? null : response,
              mock,
              idempotency,
              GatewayStore.now());
      if (!queue.offer(item)) {
        log.warn("Call log queue full, dropping traceId={}", trace);
      }
    } catch (Exception errorDuringEnqueue) {
      log.warn(
          "Call log enqueue failed, traceId={} type={}",
          trace,
          errorDuringEnqueue.getClass().getSimpleName());
    }
  }

  /**
   * 阻塞等待此前入队的全部调用日志完成落库，主要用于集成测试和停机校验。
   *
   * @throws IllegalStateException 队列拥堵或等待超时未能排空时抛出
   */
  public void flush() {
    var barrier = new FlushBarrier(new CompletableFuture<>());
    try {
      if (!queue.offer(barrier, 5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Call logs queue saturated before flush");
      }
      barrier.done().get(10, TimeUnit.SECONDS);
    } catch (Exception error) {
      throw new IllegalStateException("Call logs did not drain", error);
    }
  }

  /**
   * 应用停止前排空剩余日志队列，最多等待 5 秒后中止后台线程。
   */
  @PreDestroy
  public void close() {
    running.set(false);
    try {
      worker.join(5_000L);
      if (worker.isAlive()) {
        worker.interrupt();
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      worker.interrupt();
    }
  }

  private Object redact(Object value, int depth) {
    if (depth > 8) {
      return "[truncated]";
    }
    if (value instanceof Map<?, ?> mapValue) {
      var redactedMap = new LinkedHashMap<String, Object>();
      mapValue.forEach(
          (key, itemValue) -> {
            String keyName = key.toString();
            boolean shouldRedact =
                SECRET.matcher(keyName).matches()
                    || CONTENT.contains(keyName.toLowerCase(Locale.ROOT));
            redactedMap.put(keyName, shouldRedact ? "[redacted]" : redact(itemValue, depth + 1));
          });
      return redactedMap;
    }
    if (value instanceof List<?> listValue) {
      return listValue.stream().limit(30).map(item -> redact(item, depth + 1)).toList();
    }
    if (value instanceof String text) {
      if (text.length() > 1000) {
        return text.substring(0, 1000) + "…";
      }
      if (text.startsWith("http://") || text.startsWith("https://")) {
        return text.split("\\?", 2)[0];
      }
      return text;
    }
    return value;
  }

  private static boolean isPrivateOperation(String platform, String operation, Object request) {
    return "docusign".equals(platform)
        || (operation != null && operation.startsWith("winit.returns."))
        || "paypal.disputes.send_message".equals(operation)
        || "paypal.disputes.submit_evidence".equals(operation)
        || "paypal.disputes.document".equals(operation)
        || "shopify.orders.get".equals(operation)
        || "aliexpresscs".equals(platform)
        || "wecom.checkin.get_day_data".equals(operation)
        || "wecom.wedoc.create_doc".equals(operation)
        || "wecom.wedoc.read_content".equals(operation)
        || "portal.directory.department_leaders".equals(operation)
        || (operation != null
            && (operation.startsWith("wecom.portal_bot.")
                || operation.startsWith("wecom.meeting_rooms.")
                || operation.startsWith("wecom.journals.")
                || operation.startsWith("wecom.messages.")
                || operation.startsWith("wecom.group.")
                || "wecom.media.upload_image".equals(operation)
                || "wecom.js_sdk.signature".equals(operation)
                || operation.startsWith("nas.shares.")))
        || "oa.directory.list".equals(operation)
        || ("wecom.directory.list".equals(operation)
            && Boolean.TRUE.equals(JsonUtils.at(request, "snapshot.include_organization")));
  }

  private void drainLoop() {
    List<PendingRecord> batch = new ArrayList<>(MAX_BATCH_SIZE);
    List<FlushBarrier> barriers = new ArrayList<>();
    while (running.get() || !queue.isEmpty()) {
      try {
        QueueItem first = queue.poll(BATCH_WAIT_MS, TimeUnit.MILLISECONDS);
        if (first == null) {
          continue;
        }
        collect(first, batch, barriers);
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(BATCH_WAIT_MS);
        while (batch.size() < MAX_BATCH_SIZE && barriers.isEmpty()) {
          QueueItem next = queue.poll();
          if (next == null) {
            if (!running.get()) {
              break;
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
              break;
            }
            next = queue.poll(remainingNanos, TimeUnit.NANOSECONDS);
            if (next == null) {
              break;
            }
          }
          collect(next, batch, barriers);
        }
        if (!batch.isEmpty()) {
          persistBatch(batch);
          batch.clear();
        }
        completeBarriers(barriers);
      } catch (InterruptedException interrupted) {
        if (!running.get()) {
          drainRemaining(batch, barriers);
          Thread.currentThread().interrupt();
          return;
        }
      } catch (Throwable error) {
        log.warn("Call log batch loop error, type={}", error.getClass().getSimpleName());
        batch.clear();
        completeBarriers(barriers);
      }
    }
    drainRemaining(batch, barriers);
  }

  private void drainRemaining(List<PendingRecord> batch, List<FlushBarrier> barriers) {
    QueueItem next;
    while ((next = queue.poll()) != null) {
      collect(next, batch, barriers);
      if (batch.size() >= MAX_BATCH_SIZE) {
        persistBatch(batch);
        batch.clear();
      }
    }
    if (!batch.isEmpty()) {
      persistBatch(batch);
      batch.clear();
    }
    completeBarriers(barriers);
  }

  private static void collect(
      QueueItem item, List<PendingRecord> batch, List<FlushBarrier> barriers) {
    if (item instanceof PendingRecord record) {
      batch.add(record);
    } else if (item instanceof FlushBarrier barrier) {
      barriers.add(barrier);
    }
  }

  private static void completeBarriers(List<FlushBarrier> barriers) {
    if (barriers.isEmpty()) {
      return;
    }
    for (var barrier : barriers) {
      barrier.done().complete(null);
    }
    barriers.clear();
  }

  private void persistBatch(List<PendingRecord> batch) {
    List<Object[]> rows = new ArrayList<>(batch.size());
    for (var record : batch) {
      rows.add(toRow(record));
    }
    if (!store.supportsBatch()) {
      for (int index = 0; index < batch.size(); index++) {
        persistSingle(batch.get(index).trace(), rows.get(index));
      }
      return;
    }
    try {
      store.batchInsert("gateway_call_log", INSERT_COLUMNS, rows);
    } catch (Exception error) {
      log.warn(
          "Call log batch insert failed, size={} type={}, falling back to single insert",
          batch.size(),
          error.getClass().getSimpleName());
      for (int index = 0; index < batch.size(); index++) {
        persistSingle(batch.get(index).trace(), rows.get(index));
      }
    }
  }

  private void persistSingle(String trace, Object[] row) {
    try {
      Map<String, Object> fields = new LinkedHashMap<>();
      for (int index = 0; index < INSERT_COLUMNS.size(); index++) {
        fields.put(INSERT_COLUMNS.get(index), row[index]);
      }
      store.insert("gateway_call_log", fields);
    } catch (Exception error) {
      log.warn(
          "Call log persistence failed, traceId={} type={}",
          trace,
          error.getClass().getSimpleName());
    }
  }

  private Object[] toRow(PendingRecord record) {
    String requestSummary =
        record.privateData() ? "" : safeSummary(record.trace(), record.request());
    String responseSummary =
        record.privateData() ? "" : safeSummary(record.trace(), record.response());
    return new Object[] {
      record.trace(),
      record.system(),
      record.operation(),
      record.platform(),
      record.status(),
      record.httpStatus(),
      record.errorType(),
      record.errorMessage(),
      record.latencyMs(),
      requestSummary,
      responseSummary,
      record.mock(),
      record.idempotency(),
      "live",
      record.calledAt()
    };
  }

  private String safeSummary(String trace, Object value) {
    try {
      return summary(value);
    } catch (Exception error) {
      log.warn(
          "Call log summary serialization failed, traceId={} type={}",
          trace,
          error.getClass().getSimpleName());
      return "";
    }
  }

  private String safeError(String operation, GatewayException error) {
    String code = error.code;
    if (operation != null && operation.startsWith("winit.returns.")
        && "upstream_error".equals(error.type) && code != null && code.matches("0[0-9]{10}")) {
      var detail = JsonUtils.map(error.detail);
      String step = JsonUtils.str(detail, "quoteStep");
      String reason = WinitReturnError.describe(detail.get("msg"));
      boolean quote = QUOTE_STEPS.contains(step);
      // 必填项缺失仍按字段名记录，其他退货校验保留脱敏限值和详细原因。
      if (!quote || (!reason.isEmpty() && !"02010250001".equals(code))) {
        return error.type + " (" + code + ")" + (quote ? " " + step : "")
            + (reason.isEmpty() ? "" : " " + reason);
      }
    }
    if ("winit.returns.quote_draft".equals(operation)
        || "winit.returns.quote_rates".equals(operation)) {
      if (code != null
          && code.matches(
              "WINIT_DRAFT_(EMPTY|INCOMPLETE|MULTIPLE|MISMATCH|QUANTITY_MISSING|QUANTITY_MISMATCH)")) {
        return error.type + " (" + code + ")";
      }
      String step = JsonUtils.str(JsonUtils.map(error.detail), "quoteStep");
      if ("upstream_error".equals(error.type) && QUOTE_STEPS.contains(step)) {
        String number = code != null && code.matches("[0-9]{11}") ? " (" + code + ")" : "";
        var fieldMatcher = QUOTE_FIELD.matcher(Objects.toString(error.getMessage(), ""));
        return error.type + number + " " + step + (fieldMatcher.find() ? " " + fieldMatcher.group() : "");
      }
    }
    if (code != null && code.matches("UPSTREAM_HTTP_[1-5][0-9]{2}")) {
      var reasons =
          JsonUtils.list(JsonUtils.map(error.detail).get("reasons")).stream()
              .filter(String.class::isInstance)
              .map(String.class::cast)
              .filter(ALLOWED_UPSTREAM_REASONS::contains)
              .distinct()
              .toList();
      return error.type
          + " ("
          + code
          + ")"
          + (reasons.isEmpty() ? "" : " " + String.join(",", reasons));
    }
    return error.type;
  }

  private String summary(Object value) {
    String serialized = JsonUtils.write(redact(value));
    return serialized.length() > 16000 ? serialized.substring(0, 16000) : serialized;
  }
}
