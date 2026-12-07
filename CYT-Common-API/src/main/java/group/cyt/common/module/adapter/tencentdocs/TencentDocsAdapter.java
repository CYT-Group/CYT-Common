package group.cyt.common.module.adapter.tencentdocs;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.PlatformAdapter;
import group.cyt.common.module.registry.model.OperationDefinition;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class TencentDocsAdapter implements PlatformAdapter {
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private final String clientId;
  private final String secret;
  private final String callback;
  private final String tokenEncryptionKey;

  public TencentDocsAdapter(@Value("${TENCENT_DOCS_CLIENT_ID:}") String clientId,
      @Value("${TENCENT_DOCS_CLIENT_SECRET:}") String secret,
      @Value("${TENCENT_DOCS_CALLBACK_URL:}") String callback,
      @Value("${TENCENT_DOCS_TOKEN_ENCRYPTION_KEY:}") String tokenEncryptionKey) {
    this.clientId = clientId;
    this.secret = secret;
    this.callback = callback;
    this.tokenEncryptionKey = tokenEncryptionKey;
  }

  @Override public boolean supports(String platform) { return "tencentdocs".equals(platform); }

  @Override public Object invoke(OperationDefinition op, Map<String, Object> input, String system) {
    if (clientId.isBlank() || secret.isBlank() || !callback.equals("https://portal.cyt.group/online-doc-callback"))
      throw GatewayException.config("腾讯文档应用尚未配置");
    if (op.key().equals("tencentdocs.oauth.configuration")) {
      if (!tokenEncryptionKey.matches("[a-fA-F0-9]{64}"))
        throw GatewayException.config("员工令牌加密密钥未配置");
      return JsonUtils.obj("client_id", clientId, "callback_url", callback, "token_encryption_key", tokenEncryptionKey);
    }
    Map<String, String> query = new LinkedHashMap<>();
    query.put("client_id", clientId);
    query.put("client_secret", secret);
    String path = "token";
    switch (op.key()) {
      case "tencentdocs.oauth.app_token" -> path = "app-account-token";
      case "tencentdocs.oauth.exchange" -> {
        query.put("grant_type", "authorization_code");
        query.put("code", JsonUtils.str(input, "authorization_code"));
        query.put("redirect_uri", callback);
      }
      case "tencentdocs.oauth.refresh" -> {
        query.put("grant_type", "refresh_token");
        query.put("refresh_token", JsonUtils.str(input, "refresh_token"));
      }
      default -> throw GatewayException.invalid("未知腾讯文档令牌操作");
    }
    var encoded = query.entrySet().stream().map(e -> e.getKey() + "="
        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
    var uri = URI.create("https://docs.qq.com/oauth/v2/" + path + "?" + encoded);
    try {
      var response = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).GET().build(),
          HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      if (response.statusCode() >= 500 || response.statusCode() == 429) throw unavailable();
      var body = JsonUtils.MAPPER.readTree(response.body());
      if (body == null || response.statusCode() != 200 || body.path("access_token").asText("").isBlank()
          || body.path("user_id").asText("").isBlank() || body.path("expires_in").asLong(0) <= 0)
        throw new GatewayException(422, "tencent_authorization_invalid", "腾讯文档未接受本次授权凭据", false);
      var result = JsonUtils.obj("client_id", clientId, "access_token", body.get("access_token").asText(),
          "user_id", body.get("user_id").asText(), "expires_in", body.get("expires_in").asLong());
      if (!body.path("refresh_token").asText("").isBlank()) result.put("refresh_token", body.get("refresh_token").asText());
      if (op.key().equals("tencentdocs.oauth.exchange") && !result.containsKey("refresh_token"))
        throw unavailable();
      return result;
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw unavailable();
    } catch (IOException error) {
      throw unavailable();
    }
  }

  private GatewayException unavailable() {
    return new GatewayException(502, "upstream_error", "腾讯文档令牌服务暂不可用", false);
  }
}
