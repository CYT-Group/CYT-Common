package group.cyt.common.module.credential.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.registry.service.WecomGroupParams;
import java.util.regex.Pattern;

/** 只接受群设置复制出的企微地址。映射以认证系统原名为第一层键，禁止跨系统回退。 */
public final class WecomGroupWebhooks {
  public static final String NAME = "WEWORK_GROUP_WEBHOOKS_JSON";
  private static final ObjectReader READER =
      JsonUtils.MAPPER
          .reader()
          .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
          .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  private static final Pattern WEBHOOK =
      Pattern.compile(
          "https://qyapi\\.weixin\\.qq\\.com/cgi-bin/webhook/send\\?key=[a-zA-Z0-9_-]{1,128}");
  private static final Pattern GROUP = Pattern.compile(WecomGroupParams.GROUP_PATTERN);
  private static final String INVALID = NAME + " 须为调用系统、群标识、企微机器人完整 Webhook 地址组成的两层 JSON 对象";

  private WecomGroupWebhooks() {}

  static void validateForSave(String value) {
    if (value.isBlank()) return;
    try {
      parse(value);
    } catch (GatewayException invalid) {
      throw GatewayException.invalid(INVALID);
    }
  }

  public static JsonNode forSystem(CredentialService credentials, String system) {
    String value = credentials.raw(NAME);
    if (value == null || value.isBlank()) throw GatewayException.config("请配置 " + NAME);
    JsonNode groups = parse(value).path(system);
    if (groups.isMissingNode()) throw GatewayException.config("当前调用系统尚未绑定企微群机器人");
    return groups;
  }

  private static JsonNode parse(String value) {
    JsonNode bindings;
    try {
      bindings = READER.readTree(value);
    } catch (JsonProcessingException error) {
      // Jackson 错误可能包含原始地址，不能作为异常详情返回。
      throw GatewayException.config(INVALID);
    }
    if (!bindings.isObject()) throw GatewayException.config(INVALID);
    for (var system : bindings.properties()) {
      JsonNode groups = system.getValue();
      if (system.getKey().isBlank() || !groups.isObject() || groups.isEmpty())
        throw GatewayException.config(INVALID);
      for (var group : groups.properties()) {
        if (!GROUP.matcher(group.getKey()).matches()
            || !WEBHOOK.matcher(group.getValue().asText("")).matches())
          throw GatewayException.config(INVALID);
      }
    }
    return bindings;
  }
}
