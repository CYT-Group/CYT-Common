package group.cyt.common.module.adapter.portal;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.PlatformAdapter;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.model.OperationDefinition;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class PortalDirectoryAdapter implements PlatformAdapter {
  public static final String OPERATION = "portal.directory.search_users";
  private static final String PATH = "/api/portal/internal/wecom-directory/search";
  private final GatewaySettings settings;
  private final CredentialService credentials;
  private final UpstreamHttp http;

  public PortalDirectoryAdapter(GatewaySettings settings, CredentialService credentials, UpstreamHttp http) {
    this.settings = settings;
    this.credentials = credentials;
    this.http = http;
  }

  @Override public boolean supports(String platform) {
    return platform.equals("portal");
  }

  @Override public Object invoke(OperationDefinition op, Map<String, Object> params, String system) {
    String keyword = Normalizer.normalize(JsonUtils.str(params, "keyword"), Normalizer.Form.NFKC).strip();
    if (keyword.isEmpty() || keyword.codePointCount(0, keyword.length()) > 64)
      throw GatewayException.invalid("姓名关键词须为 1–64 个字符");
    var response = http.quietExchange("POST", endpoint(system),
        Map.of("Content-Type", "application/json",
            "X-Cyt-Directory-Token", credentials.required("PORTAL_DIRECTORY_QUERY_TOKEN", system)),
        JsonUtils.write(JsonUtils.obj("caller", system, "keyword", keyword)).getBytes(StandardCharsets.UTF_8), 5);
    if (response.status() == 403) throw GatewayException.forbidden("当前系统未配置门户通讯录可见范围");
    if (response.status() == 503) throw unavailable();
    if (response.status() / 100 != 2) throw upstream();
    Map<String, Object> envelope;
    try {
      envelope = JsonUtils.read(new String(response.body(), StandardCharsets.UTF_8));
    } catch (RuntimeException e) {
      throw upstream();
    }
    int code = JsonUtils.integer(envelope.get("code"), -1);
    if (code == 403) throw GatewayException.forbidden("当前系统未配置门户通讯录可见范围");
    if (code == 503) throw unavailable();
    if (code == 422) throw GatewayException.invalid("姓名关键词须为 1–64 个字符");
    if (code != 0) throw upstream();
    var data = JsonUtils.map(envelope.get("data"));
    if (!(data.get("users") instanceof java.util.List<?> users)
        || JsonUtils.integer(data.get("total"), -1) != users.size()
        || JsonUtils.str(data, "synced_at").isBlank())
      throw upstream();
    try {
      long version = Long.parseLong(JsonUtils.str(data, "version"));
      if (version < 1) throw upstream();
      data.put("version", version);
    } catch (NumberFormatException e) {
      throw upstream();
    }
    return data;
  }

  private String endpoint(String system) {
    URI uri;
    try {
      uri = URI.create(credentials.required("PORTAL_DIRECTORY_BASE_URL", system));
    } catch (IllegalArgumentException e) {
      throw GatewayException.config("门户通讯录地址无效");
    }
    if (uri.getHost() == null || !Set.of("http", "https").contains(uri.getScheme())
        || settings.production() && !"https".equals(uri.getScheme())
        || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
        || !Set.of("", "/").contains(uri.getPath()))
      throw GatewayException.config("门户通讯录地址无效");
    return uri.getScheme() + "://" + uri.getRawAuthority() + PATH;
  }

  private static GatewayException unavailable() {
    return new GatewayException(503, "directory_unavailable", "门户通讯录尚未可用，请核对最近同步", true);
  }

  private static GatewayException upstream() {
    return new GatewayException(502, "upstream_error", "门户通讯录查询失败", true);
  }
}
