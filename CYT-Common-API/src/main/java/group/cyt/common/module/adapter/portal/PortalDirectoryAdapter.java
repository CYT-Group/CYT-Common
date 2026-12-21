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
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class PortalDirectoryAdapter implements PlatformAdapter {
  public static final String OPERATION = "portal.directory.search_users";
  public static final String ORGANIZATION = "oa.directory.list";
  public static final String DEPARTMENT_LEADERS = "portal.directory.department_leaders";
  private static final String LIST = "wecom.directory.list";
  private static final String PATH = "/api/portal/internal/wecom-directory/";
  private final GatewaySettings settings;
  private final CredentialService credentials;
  private final UpstreamHttp http;

  public PortalDirectoryAdapter(GatewaySettings settings, CredentialService credentials, UpstreamHttp http) {
    this.settings = settings;
    this.credentials = credentials;
    this.http = http;
  }

  @Override public boolean supports(String platform) {
    return platform.equals("portal") || platform.equals("oa");
  }

  @Override public void checkSimulationConfiguration(OperationDefinition op, String system) {
    endpoint(system, "list");
    credentials.required("PORTAL_DIRECTORY_QUERY_TOKEN", system);
  }

  @Override public Object invoke(OperationDefinition op, Map<String, Object> params, String system) {
    boolean leaders = DEPARTMENT_LEADERS.equals(op.key());
    boolean oa = ORGANIZATION.equals(op.key());
    boolean list = oa || usesSnapshot(op, params);
    boolean organization = oa || requestsOrganization(op, params);
    var snapshot = oa ? params : JsonUtils.map(params.get("snapshot"));
    Map<String, Object> request = list
        ? JsonUtils.obj("caller", system, "page", JsonUtils.integer(snapshot.get("page"), 1),
            "page_size", JsonUtils.integer(snapshot.get(oa ? "pageSize" : "page_size"), 50),
            "department_id", snapshot.get(oa ? "departmentId" : "department_id"), "version", snapshot.get("version"))
        : leaders ? JsonUtils.obj("caller", system, "department_ids", params.get("department_ids"))
            : searchRequest(params, system);
    if (organization) request.put("include_organization", true);
    var response = http.quietExchange("POST", endpoint(system, leaders ? "department-leaders" : list ? "list" : "search"),
        Map.of("Content-Type", "application/json",
            "X-Cyt-Directory-Token", credentials.required("PORTAL_DIRECTORY_QUERY_TOKEN", system)),
        JsonUtils.write(request).getBytes(StandardCharsets.UTF_8), 5);
    if (response.status() == 403) throw forbidden(system, list || leaders, "");
    if (list && response.status() == 409) throw snapshotChanged();
    if (response.status() == 503) throw unavailable();
    if (response.status() / 100 != 2) throw upstream();
    Map<String, Object> envelope;
    try {
      envelope = JsonUtils.read(new String(response.body(), StandardCharsets.UTF_8));
    } catch (RuntimeException e) {
      throw upstream();
    }
    int code = JsonUtils.integer(envelope.get("code"), -1);
    if (code == 403) throw forbidden(system, list || leaders, JsonUtils.str(envelope, "msg"));
    if (list && code == 409) throw snapshotChanged();
    if (code == 503) throw unavailable();
    if (code == 422) throw GatewayException.invalid(
        leaders ? "请提供 1–100 个企微部门 ID" : list ? "通讯录分页参数无效" : "姓名关键词须为 1–64 个字符");
    if (code != 0) throw upstream();
    var data = JsonUtils.map(envelope.get("data"));
    if (leaders) {
      if (!(data.get("departments") instanceof List<?>) || !(data.get("missing_department_ids") instanceof List<?>))
        throw upstream();
      return data;
    }
    if (!(data.get("users") instanceof java.util.List<?> users)
        || JsonUtils.str(data, "synced_at").isBlank())
      throw upstream();
    int total = JsonUtils.integer(data.get("total"), -1);
    if (list) {
      if (total < 0) throw upstream();
      validatePage(data, request, total, users.size());
    } else if (total != users.size()) throw upstream();
    try {
      long version = Long.parseLong(JsonUtils.str(data, "version"));
      if (version < 1) throw upstream();
      data.put("version", version);
    } catch (NumberFormatException e) {
      throw upstream();
    }
    if (organization != Boolean.TRUE.equals(data.get("organization_included"))) throw upstream();
    return list ? pageView(data, organization, oa) : data;
  }

  public static boolean requestsOrganization(OperationDefinition op, Map<String, Object> params) {
    return usesSnapshot(op, params)
        && Boolean.TRUE.equals(JsonUtils.map(params.get("snapshot")).get("include_organization"));
  }

  // 两个入口共享同一份授权快照。显式选择字段，避免上游新增档案字段后被自动透传。
  private static Map<String, Object> pageView(Map<String, Object> data, boolean organization, boolean oa) {
    var users = JsonUtils.list(data.get("users")).stream().map(value -> {
      var member = JsonUtils.map(value);
      var user = person(member, oa);
      user.put("departments", departments(member.get("departments"), organization, oa));
      if (member.containsKey("status") || member.containsKey("active")) {
        if (!(member.get("status") instanceof Number status)
            || !(member.get("active") instanceof Boolean active)
            || status.doubleValue() != status.intValue() || active != (status.intValue() == 1))
          throw upstream();
        user.put("status", status.intValue());
        user.put("active", active);
      }
      if (!oa) {
        if (member.containsKey("is_department_leader"))
          user.put("is_department_leader", member.get("is_department_leader"));
        if (member.containsKey("leader_department_ids"))
          user.put("leader_department_ids", member.get("leader_department_ids"));
      }
      if (organization) {
        var manager = member.get("direct_manager");
        user.put(oa ? "directManager" : "direct_manager", manager == null ? null : person(manager, oa));
        if (!(member.get("direct_reports") instanceof java.util.List<?> reports)) throw upstream();
        user.put(oa ? "directReports" : "direct_reports", reports.stream().map(r -> person(r, oa)).toList());
      }
      return user;
    }).toList();
    var result = JsonUtils.obj("users", users, "total", data.get("total"), "page", data.get("page"),
        oa ? "pageSize" : "page_size", data.get("page_size"), oa ? "hasMore" : "has_more", data.get("has_more"),
        "departments", departments(data.get("departments"), organization, oa), "version", data.get("version"),
        oa ? "syncedAt" : "synced_at", data.get("synced_at"));
    if (organization && !oa) result.put("organization_included", true);
    return result;
  }

  private static Map<String, Object> person(Object value, boolean oa) {
    var p = JsonUtils.map(value);
    if (!(p.get("userid") instanceof String id) || id.isBlank()
        || !(p.get("name") instanceof String name) || name.isBlank()) throw upstream();
    return JsonUtils.obj(oa ? "userId" : "userid", id, "name", name);
  }

  private static Object departments(Object value, boolean organization, boolean oa) {
    if (!(value instanceof java.util.List<?> rows)) throw upstream();
    return rows.stream().map(row -> {
      var d = JsonUtils.map(row);
      if (!(d.get("id") instanceof Number) || !(d.get("name") instanceof String)) throw upstream();
      var department = JsonUtils.obj("id", d.get("id"), "name", d.get("name"));
      if (d.containsKey("parent_id")) {
        if (!(d.get("parent_id") instanceof Number parent) || parent.longValue() < 0
            || parent.doubleValue() != parent.longValue()) throw upstream();
        department.put(oa ? "parentId" : "parent_id", parent);
      }
      if (organization && d.get("leader") != null) department.put("leader", person(d.get("leader"), oa));
      return department;
    }).toList();
  }

  public static boolean usesSnapshot(OperationDefinition op, Map<String, Object> params) {
    return op.key().equals(LIST) && params != null && params.get("snapshot") instanceof Map<?, ?>;
  }

  public static boolean financeDirectory(String system, String operation) {
    return "finance".equals(system) && LIST.equals(operation);
  }

  private static Map<String, Object> searchRequest(Map<String, Object> params, String system) {
    String keyword = Normalizer.normalize(JsonUtils.str(params, "keyword"), Normalizer.Form.NFKC).strip();
    if (keyword.isEmpty() || keyword.codePointCount(0, keyword.length()) > 64)
      throw GatewayException.invalid("姓名关键词须为 1–64 个字符");
    return JsonUtils.obj("caller", system, "keyword", keyword);
  }

  private static void validatePage(Map<String, Object> data, Map<String, Object> request, int total, int returned) {
    int page = (Integer) request.get("page");
    int size = (Integer) request.get("page_size");
    long offset = (page - 1L) * size;
    int expected = (int) Math.min(size, Math.max(0L, total - offset));
    if (JsonUtils.integer(data.get("page"), -1) != page || JsonUtils.integer(data.get("page_size"), -1) != size
        || !(data.get("departments") instanceof java.util.List<?>)
        || !(data.get("has_more") instanceof Boolean more) || more != (offset + returned < total)
        || returned != expected) throw upstream();
  }

  private static GatewayException forbidden(String system, boolean list, String upstreamMessage) {
    if (list && "当前系统未配置通讯录可见范围".equals(upstreamMessage)) {
      return GatewayException.forbidden("调用方 " + system + " 未配置 OA 通讯录可见范围");
    }
    return GatewayException.forbidden(list
        ? "当前系统无权查看门户通讯录或指定部门"
        : "当前系统未配置门户通讯录可见范围");
  }

  private static GatewayException snapshotChanged() {
    return new GatewayException(409, "directory_snapshot_changed", "通讯录快照已更新，请从第一页重新获取", false);
  }

  private String endpoint(String system, String action) {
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
    return uri.getScheme() + "://" + uri.getRawAuthority() + PATH + action;
  }

  private static GatewayException unavailable() {
    return new GatewayException(503, "directory_unavailable", "门户通讯录尚未可用，请核对最近同步", true);
  }

  private static GatewayException upstream() {
    return new GatewayException(502, "upstream_error", "门户通讯录查询失败", true);
  }
}
