package group.cyt.common.module.gateway.service;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import org.slf4j.*;
import org.springframework.stereotype.Service;

@Service
public class CallLogService {
  private static final Logger log = LoggerFactory.getLogger(CallLogService.class);
  private static final Set<String> QUOTE_STEPS = Set.of("firstStep", "getOrderDetails",
      "addMerchandise", "queryMerchandises", "secondStep", "batchUpdateOrderMerchandise",
      "queryBillingSize", "savePackageInfo",
      "list", "queryPSCListByOrderNo");
  private static final Pattern QUOTE_FIELD = Pattern.compile(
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
  private final GatewayStore store;
  private final ThreadPoolExecutor writer =
      new ThreadPoolExecutor(
          1,
          1,
          0,
          TimeUnit.MILLISECONDS,
          new ArrayBlockingQueue<>(2048),
          Thread.ofPlatform().daemon(true).name("gateway-call-log-", 0).factory(),
          new ThreadPoolExecutor.AbortPolicy());

  public CallLogService(GatewayStore store) {
    this.store = store;
  }

  public Object redact(Object value) {
    return redact(value, 0);
  }

  private Object redact(Object value, int depth) {
    if (depth > 8) return "[truncated]";
    if (value instanceof Map<?, ?> m) {
      var out = new LinkedHashMap<String, Object>();
      m.forEach(
          (k, v) ->
              out.put(
                  k.toString(),
                  SECRET.matcher(k.toString()).matches()
                          || CONTENT.contains(k.toString().toLowerCase(Locale.ROOT))
                      ? "[redacted]"
                      : redact(v, depth + 1)));
      return out;
    }
    if (value instanceof List<?> list)
      return list.stream().limit(30).map(x -> redact(x, depth + 1)).toList();
    if (value instanceof String s) {
      if (s.length() > 1000) return s.substring(0, 1000) + "…";
      if (s.startsWith("http://") || s.startsWith("https://")) return s.split("\\?", 2)[0];
      return s;
    }
    return value;
  }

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
    try {
      boolean privateData =
          "docusign".equals(platform)
              || "wecom.checkin.get_day_data".equals(operation)
              || "wecom.wedoc.create_doc".equals(operation)
              || "wecom.wedoc.read_content".equals(operation)
              || "portal.directory.department_leaders".equals(operation)
              || operation != null
                  && (operation.startsWith("wecom.portal_bot.")
                      || operation.startsWith("wecom.meeting_rooms.")
                      || operation.startsWith("wecom.journals.")
                      || operation.startsWith("wecom.messages.")
                      || operation.startsWith("wecom.group.")
                      || operation.equals("wecom.media.upload_image")
                      || operation.equals("wecom.js_sdk.signature")
                      || operation.startsWith("nas.shares."))
              || "oa.directory.list".equals(operation)
              || "wecom.directory.list".equals(operation)
                  && Boolean.TRUE.equals(JsonUtils.at(request, "snapshot.include_organization"));
      var fields =
          JsonUtils.obj(
              "trace_id",
              trace,
              "system",
              system,
              "operation",
              operation,
              "platform",
              platform,
              "status",
              error == null ? "ok" : "error",
              "http_status",
              error == null ? 200 : error.status,
              "error_type",
              error == null ? null : error.type,
              "error_message",
              error == null ? null : safeError(operation, error),
              "latency_ms",
              (int) Math.min(Integer.MAX_VALUE, latency),
              "request_summary",
              privateData ? "" : summary(request),
              "response_summary",
              privateData ? "" : summary(response),
              "mock",
              mock,
              "idempotency_key",
              idempotency,
              "source",
              "live");
      writer.execute(() -> persist(trace, fields));
    } catch (Exception e) {
      log.warn("Call log persistence failed trace={} type={}", trace, e.getClass().getSimpleName());
    }
  }

  private String safeError(String operation, GatewayException error) {
    String code = error.code;
    if ("winit.returns.quote_draft".equals(operation) || "winit.returns.quote_rates".equals(operation)) {
      if (code != null && code.matches("WINIT_DRAFT_(EMPTY|INCOMPLETE|MULTIPLE|MISMATCH|QUANTITY_MISSING|QUANTITY_MISMATCH)"))
        return error.type + " (" + code + ")";
      String step = JsonUtils.str(JsonUtils.map(error.detail), "quoteStep");
      if ("upstream_error".equals(error.type) && QUOTE_STEPS.contains(step)) {
        String number = code != null && code.matches("[0-9]{11}") ? " (" + code + ")" : "";
        var field = QUOTE_FIELD.matcher(Objects.toString(error.getMessage(), ""));
        return error.type + number + " " + step + (field.find() ? " " + field.group() : "");
      }
    }
    if (code != null && code.matches("UPSTREAM_HTTP_[1-5][0-9]{2}")) {
      Set<String> allowed = Set.of("rateLimitExceeded", "userRateLimitExceeded", "dailyLimitExceeded",
          "quotaExceeded", "insufficientPermissions", "forbidden", "domainPolicy", "accessNotConfigured",
          "authError", "invalidCredentials", "backendError", "notFound", "badRequest");
      var reasons = JsonUtils.list(JsonUtils.map(error.detail).get("reasons")).stream()
          .filter(String.class::isInstance).map(String.class::cast).filter(allowed::contains).distinct().toList();
      return error.type + " (" + code + ")" + (reasons.isEmpty() ? "" : " " + String.join(",", reasons));
    }
    return error.type;
  }

  private void persist(String trace, Map<String, Object> fields) {
    try {
      store.insert("gateway_call_log", fields);
    } catch (Exception e) {
      log.warn("Call log persistence failed trace={} type={}", trace, e.getClass().getSimpleName());
    }
  }

  public void flush() {
    try {
      writer.submit(() -> {}).get(10, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException("Call logs did not drain", e);
    }
  }

  @PreDestroy
  public void close() {
    writer.shutdown();
    try {
      if (!writer.awaitTermination(5, TimeUnit.SECONDS)) writer.shutdownNow();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      writer.shutdownNow();
    }
  }

  private String summary(Object value) {
    String s = JsonUtils.write(redact(value));
    return s.length() > 16000 ? s.substring(0, 16000) : s;
  }
}
