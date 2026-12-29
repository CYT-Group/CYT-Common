package group.cyt.common.module.adapter.source;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 仅使用当前商户凭据，实时核验争议阶段及买家材料归属。
 *
 * @author Codex
 * @date 2026-12-25 10:47:00
 */
record PaypalDisputeAction(UpstreamHttp http, String base, Map<String, String> headers) {
  private static final int MAX_MESSAGE = 2000;
  private static final int MAX_DOCUMENT_BYTES = 16 * 1024 * 1024;
  private static final Pattern DOCUMENT_PATH =
      Pattern.compile("/v2/content/documents/[a-zA-Z0-9_-]+(?:/files/[a-zA-Z0-9_-]+/download)?");

  Map<String, Object> execute(String operation, Map<String, Object> params, double timeout) {
    String id = JsonUtils.str(params, "dispute_id");
    if (!id.matches("[A-Za-z0-9-]{1,255}")) {
      throw GatewayException.invalid("PayPal 争议号无效");
    }
    String endpoint = base + "/v1/customer/disputes/" + id;
    var detail = JsonUtils.map(http.json("GET", endpoint, headers, null, timeout));
    if (!id.equals(detail.get("dispute_id"))) {
      throw GatewayException.invalid("无法核实 PayPal 争议号");
    }
    return switch (operation) {
      case "paypal.disputes.send_message" -> send(params, detail, endpoint, timeout);
      case "paypal.disputes.document" -> download(detail, JsonUtils.str(params, "document_key"), timeout);
      default -> throw GatewayException.invalid("未知 PayPal 操作");
    };
  }

  private Map<String, Object> send(Map<String, Object> params, Map<String, Object> detail,
      String endpoint, double timeout) {
    String message = JsonUtils.str(params, "message").strip();
    if (!Boolean.TRUE.equals(params.get("confirm")) || message.isBlank()
        || message.codePointCount(0, message.length()) > MAX_MESSAGE) {
      throw GatewayException.invalid("需要确认回复，正文限 1 至 2000 字");
    }
    boolean enabled = JsonUtils.list(detail.get("links")).stream().map(JsonUtils::map)
        .anyMatch(link -> "POST".equals(link.get("method"))
            && ("send_message".equals(link.get("rel")) || "send-message".equals(link.get("rel"))));
    if (!enabled || !"INQUIRY".equals(detail.get("dispute_life_cycle_stage"))
        || "RESOLVED".equals(detail.get("status"))) {
      throw new GatewayException(409, "paypal_reply_unavailable", "此争议当前无法回复", false);
    }
    byte[] body = JsonUtils.write(Map.of("message", message)).getBytes(StandardCharsets.UTF_8);
    var result = http.quietExchange("POST", endpoint + "/send-message", headers, body, timeout);
    if (result.status() >= 400 && result.status() < 500 && result.status() != 408) {
      throw new GatewayException(422, "paypal_reply_rejected", "PayPal 拒绝此次回复", false);
    }
    if (result.status() != 200) {
      throw new GatewayException(502, "paypal_reply_unknown", "回复结果待核实", false);
    }
    return Map.of("dispute_id", detail.get("dispute_id"), "sent", true);
  }

  private Map<String, Object> download(Map<String, Object> detail, String key, double timeout) {
    for (String field : List.of("evidences", "supporting_info", "messages")) {
      for (Object value : JsonUtils.list(detail.get(field))) {
        var entry = JsonUtils.map(value);
        boolean buyer = field.equals("messages") ? "BUYER".equals(entry.get("posted_by"))
            : "SUBMITTED_BY_BUYER".equals(entry.get("source"));
        if (!buyer) continue;
        for (Object file : JsonUtils.list(entry.get("documents"))) {
          String url = JsonUtils.str(JsonUtils.map(file), "url");
          if (!url.startsWith(base + "/") || !DOCUMENT_PATH.matcher(url.substring(base.length())).matches()) {
            continue;
          }
          if (JsonUtils.sha(url).equals(key)) {
            return fetchDocument(url, key, timeout);
          }
        }
      }
    }
    throw GatewayException.invalid("该争议未提供可下载的买家文件");
  }

  private Map<String, Object> fetchDocument(String url, String key, double timeout) {
    var result = http.quietExchange("GET", url, headers, null, timeout);
    byte[] content = result.body();
    if (result.status() != 200 || content.length == 0 || content.length > MAX_DOCUMENT_BYTES) {
      throw new GatewayException(502, "paypal_document_unavailable", "无法下载 PayPal 买家文件", false);
    }
    return Map.of("document_key", key, "content_base64", Base64.getEncoder().encodeToString(content));
  }

  /** 日志中禁止输出访问令牌。 */
  @Override
  public String toString() {
    return "PaypalDisputeAction[" + base + "]";
  }
}
