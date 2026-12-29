package group.cyt.common.module.adapter.source;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.util.JsonUtils;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.RequestBody;
import okio.Buffer;

/**
 * 按当前商户实时核验 PayPal 卖家举证能力。写请求只发送一次，不记录正文和附件。
 *
 * @author Codex
 * @date 2026-12-29 14:51:53
 */
final class PaypalEvidence {
  /** 单次提交解码后的附件上限。 */
  private static final int MAX_BYTES = 8 * 1024 * 1024;
  /** 平台附件数量限制采用中台表单口径。 */
  private static final int MAX_FILES = 5;
  /** 平台陈述的最大字符数。 */
  private static final int MAX_CHARS = 2000;

  /** 静态工具不持有商户令牌。 */
  private PaypalEvidence() {}

  /**
   * 先确认本案仍在等待卖家举证，再向固定的 PayPal 地址提交。
   *
   * @param factory 已通过账号范围检查的商户客户端工厂
   * @param params 经过网关契约校验的陈述和附件
   * @param timeout 单次上游超时秒数
   * @return 只含案件号、受理标记和材料警告数量的回执
   * @throws GatewayException 案件不可提交、材料无效、平台拒绝或结果待核实
   */
  static Map<String, Object> submit(Supplier<PaypalDisputeAction> factory,
      Map<String, Object> params, double timeout) {
    String id = JsonUtils.str(params, "dispute_id");
    String text = JsonUtils.str(params, "text").strip();
    if (!id.matches("[A-Za-z0-9-]{1,255}") || !Boolean.TRUE.equals(params.get("confirm"))
        || text.isBlank() || text.codePointCount(0, text.length()) > MAX_CHARS) {
      throw GatewayException.invalid("请核实案件编号、陈述和提交确认");
    }
    PaypalDisputeAction client;
    Map<String, Object> detail;
    String endpoint;
    try {
      client = factory.get();
      endpoint = client.base() + "/v1/customer/disputes/" + id;
      detail = JsonUtils.map(client.http().json("GET", endpoint, client.headers(), null, timeout));
    } catch (GatewayException error) {
      throw new GatewayException(409, "paypal_evidence_preflight", "未能核实争议，未提交", false);
    }
    boolean available = JsonUtils.list(detail.get("links")).stream().map(JsonUtils::map)
        .anyMatch(link -> "POST".equals(link.get("method"))
            && ("provide_evidence".equals(link.get("rel")) || "provide-evidence".equals(link.get("rel"))));
    if (!id.equals(detail.get("dispute_id")) || !available
        || !"WAITING_FOR_SELLER_RESPONSE".equals(detail.get("status"))) {
      throw new GatewayException(409, "paypal_evidence_unavailable", "此案当前不能提交卖家举证", false);
    }
    var headers = new HashMap<>(client.headers());
    byte[] payload = buildPayload(params, text, headers);
    UpstreamHttp.ResponseData result;
    try {
      result = client.http().quietExchange("POST", endpoint + "/provide-evidence", headers, payload, timeout);
    } catch (GatewayException error) {
      throw uncertain();
    } finally {
      java.util.Arrays.fill(payload, (byte) 0);
    }
    return receipt(result, id, endpoint);
  }

  /**
   * 组装普通陈述或多段表单。文件名由网关生成，顺序与材料清单一致。
   *
   * @param params 已校验的业务请求
   * @param text 非空陈述
   * @param headers 当前请求的独立请求头，写入实际内容类型
   * @return 序列化后的上游请求体
   * @throws GatewayException 附件超限、重复或校验失败
   */
  private static byte[] buildPayload(Map<String, Object> params, String text, Map<String, String> headers) {
    var files = JsonUtils.list(params.get("attachments"));
    if (files.size() > MAX_FILES) {
      throw GatewayException.invalid("上传的举证附件过多");
    }
    var evidence = JsonUtils.obj("evidence_type", "OTHER", "notes", text);
    String tracking = JsonUtils.str(params, "tracking_number").strip();
    if (!tracking.isEmpty()) {
      evidence.put("evidence_type", "PROOF_OF_FULFILLMENT");
      evidence.put("evidence_info", Map.of("tracking_info", List.of(Map.of(
          "tracking_number", tracking, "carrier_name", "OTHER",
          "carrier_name_other", JsonUtils.str(params, "carrier", "Other")))));
    }
    var input = Map.of("evidences", List.of(evidence));
    if (files.isEmpty()) {
      headers.put("Content-Type", "application/json");
      return JsonUtils.write(input).getBytes(StandardCharsets.UTF_8);
    }
    var documents = new ArrayList<Map<String, String>>();
    var hashes = new HashSet<String>();
    var parts = new ArrayList<MultipartBody.Part>();
    int remaining = MAX_BYTES;
    for (Object item : files) {
      var attachment = JsonUtils.map(item);
      String mime = JsonUtils.str(attachment, "mime_type");
      String hash = JsonUtils.str(attachment, "sha256");
      byte[] binary = decode(attachment, remaining);
      try {
        if (!hashes.add(hash) || !hash.equals(HexFormat.of().formatHex(JsonUtils.digest("SHA-256", binary)))) {
          throw GatewayException.invalid("附件重复或摘要不符");
        }
        remaining -= binary.length;
        int index = parts.size() + 1;
        String name = "evidence-" + index + extension(attachment, binary);
        documents.add(Map.of("name", name));
        parts.add(MultipartBody.Part.createFormData("file" + index, name,
            RequestBody.create(MediaType.get(mime), okio.ByteString.of(binary))));
      } finally {
        java.util.Arrays.fill(binary, (byte) 0);
      }
    }
    evidence.put("documents", documents);
    var builder = new MultipartBody.Builder().setType(MultipartBody.FORM)
        .addFormDataPart("input", null, RequestBody.create(MediaType.get("application/json"), JsonUtils.write(input)));
    parts.forEach(builder::addPart);
    MultipartBody body = builder.build();
    headers.put("Content-Type", body.contentType().toString());
    try (var buffer = new Buffer()) {
      body.writeTo(buffer);
      return buffer.readByteArray();
    } catch (IOException error) {
      throw GatewayException.invalid("无法构建举证附件");
    }
  }

  /**
   * 先限制编码长度再解码，避免超限附件消耗额外内存。
   *
   * @param attachment 单个附件
   * @param remaining 剩余允许字节数
   * @return 已检查长度的二进制内容
   * @throws GatewayException 内容为空、超限或编码错误
   */
  private static byte[] decode(Map<String, Object> attachment, int remaining) {
    String encoded = JsonUtils.str(attachment, "content_base64");
    if (encoded.isEmpty() || encoded.length() > (remaining + 2) / 3 * 4) {
      throw GatewayException.invalid("举证附件大小不符合要求");
    }
    try {
      byte[] bytes = Base64.getDecoder().decode(encoded);
      if (bytes.length > remaining) {
        throw GatewayException.invalid("举证附件总大小超限");
      }
      return bytes;
    } catch (IllegalArgumentException error) {
      throw GatewayException.invalid("举证附件编码错误");
    }
  }

  /**
   * 内容签名、原扩展名和声明类型必须一致。
   *
   * @param attachment 输入文件的元数据
   * @param bytes 解码后的非空文件
   * @return 安全扩展名
   * @throws GatewayException 不接受的格式
   */
  private static String extension(Map<String, Object> attachment, byte[] bytes) {
    String name = JsonUtils.str(attachment, "filename").toLowerCase(Locale.ROOT);
    String prefix = HexFormat.of().formatHex(bytes, 0, Math.min(bytes.length, 8));
    String mime = JsonUtils.str(attachment, "mime_type");
    if ("image/png".equals(mime) && name.endsWith(".png") && prefix.equals("89504e470d0a1a0a")) {
      return ".png";
    }
    if ("image/jpeg".equals(mime) && (name.endsWith(".jpg") || name.endsWith(".jpeg"))
        && prefix.startsWith("ffd8ff")) {
      return ".jpg";
    }
    if ("application/pdf".equals(mime) && name.endsWith(".pdf") && prefix.startsWith("255044462d")) {
      return ".pdf";
    }
    throw GatewayException.invalid("举证附件格式与内容不一致");
  }

  /**
   * 仅接受本案的成功响应，材料警告单独返回，防止把异常响应标记为成功。
   *
   * @param result 单次提交的状态和响应
   * @param id 已验证的平台案件号
   * @param endpoint 该商户对应环境中的案件地址
   * @return 受理回执
   * @throws GatewayException 平台拒绝或返回了无法核对的结果
   */
  private static Map<String, Object> receipt(UpstreamHttp.ResponseData result, String id, String endpoint) {
    if (result.status() >= 400 && result.status() < 500 && result.status() != 408) {
      throw new GatewayException(422, "paypal_evidence_rejected", "PayPal 未接受本次举证", false);
    }
    if (result.status() != 200) {
      throw uncertain();
    }
    Map<String, Object> data;
    try {
      data = JsonUtils.read(new String(result.body(), StandardCharsets.UTF_8));
    } catch (GatewayException error) {
      throw uncertain();
    }
    if (data == null || JsonUtils.list(data.get("links")).stream().map(JsonUtils::map)
        .noneMatch(link -> "self".equals(link.get("rel")) && endpoint.equals(link.get("href")))) {
      throw uncertain();
    }
    return Map.of("ok", true, "status", "evidence_accepted", "external_reference", id,
        "dispute_id", id, "warning_count", JsonUtils.list(data.get("warnings")).size());
  }

  /**
   * 写入超时或回执异常时必须由调用方核对，禁止自动重发。
   *
   * @return 无法确定结果的错误
   */
  private static GatewayException uncertain() {
    return new GatewayException(502, "paypal_evidence_unknown", "举证结果待核实", false);
  }
}
