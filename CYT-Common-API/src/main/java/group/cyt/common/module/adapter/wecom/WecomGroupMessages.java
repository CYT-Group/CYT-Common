package group.cyt.common.module.adapter.wecom;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.credential.service.WecomGroupWebhooks;
import group.cyt.common.module.grant.service.QuotaService;
import group.cyt.common.module.registry.service.WecomGroupParams;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 群机器人独立于自建应用。只向凭据内的官方 Webhook 发送消息，不请求应用令牌。 */
@Component
public final class WecomGroupMessages {
  private final CredentialService credentials;
  private final UpstreamHttp http;
  private final QuotaService quota;

  public WecomGroupMessages(CredentialService credentials, UpstreamHttp http, QuotaService quota) {
    this.credentials = credentials;
    this.http = http;
    this.quota = quota;
  }

  void checkConfiguration(String system) {
    WecomGroupWebhooks.forSystem(credentials, system);
  }

  /** 网关已校验入参并占用 request_id。外呼只执行一次，仅向业务方返回受理结果。 */
  Map<String, Object> send(String key, Map<String, Object> params, String system) {
    String group = JsonUtils.str(params, "group");
    String webhook = WecomGroupWebhooks.forSystem(credentials, system).path(group).asText("");
    if (webhook.isEmpty()) throw GatewayException.forbidden("当前调用系统未获准向该群发送通知");
    var body = payload(key, params);
    // 同一机器人可能绑定多个系统、多个别名，所有消息类型共用企微额度。
    quota.consume("wecom:group:" + JsonUtils.sha(webhook), "20/min");
    Object response;
    try {
      response = http.json("POST", webhook, Map.of(), body, 10);
    } catch (GatewayException error) {
      if (error.status == 504)
        throw new GatewayException(504, "upstream_timeout", "企微群通知超时，请先确认群内是否收到", false);
      if (error.status == 429)
        throw new GatewayException(429, "rate_limited", "企微群机器人发送频率超限", false);
      throw new GatewayException(502, "upstream_error", "企微群通知请求失败或响应无效", false);
    }
    // 企微可能在 HTTP 200 中返回业务错误。禁止回传 errmsg 或透传其他上游字段。
    Object code = JsonUtils.map(response).get("errcode");
    if (!(code instanceof Integer errcode))
      throw new GatewayException(502, "upstream_error", "企微群通知缺少有效的受理结果", false);
    if (errcode != 0)
      throw new GatewayException(502, "upstream_error", "企微群机器人拒绝了通知", false)
          .code("WECOM_" + errcode);
    return JsonUtils.obj("group", group, "errcode", 0, "errmsg", "ok");
  }

  private static Map<String, Object> payload(String key, Map<String, Object> params) {
    return switch (key) {
      case "wecom.group.send_text" -> {
        var text = JsonUtils.obj("content", params.get("content"));
        for (String field : List.of("mentioned_list", "mentioned_mobile_list"))
          if (params.containsKey(field)) text.put(field, params.get(field));
        yield JsonUtils.obj("msgtype", "text", "text", text);
      }
      case "wecom.group.send_markdown" ->
          JsonUtils.obj(
              "msgtype", "markdown", "markdown", JsonUtils.obj("content", params.get("content")));
      case "wecom.group.send_image" -> {
        byte[] bytes = WecomGroupParams.imageBytes(params);
        var image =
            JsonUtils.obj(
                "base64", Base64.getEncoder().encodeToString(bytes),
                "md5", HexFormat.of().formatHex(JsonUtils.digest("MD5", bytes)));
        yield JsonUtils.obj("msgtype", "image", "image", image);
      }
      default -> throw GatewayException.invalid("未知企微群通知类型");
    };
  }
}
