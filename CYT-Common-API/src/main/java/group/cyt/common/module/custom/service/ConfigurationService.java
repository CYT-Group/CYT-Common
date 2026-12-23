package group.cyt.common.module.custom.service;

import com.fasterxml.jackson.databind.JsonNode;
import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.NetworkPolicy;
import group.cyt.common.core.persistence.GatewayCache;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 动态配置管理服务。
 *
 * 统一负责自定义模块、自定义 HTTP 接口、系统回调与运行环境记录的校验、落库、审计与缓存失效。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@Service
public class ConfigurationService {
  private static final Logger log = LoggerFactory.getLogger(ConfigurationService.class);

  /** 动态配置类别及其允许写入的表名与字段白名单。 */
  public enum Kind {
    MODULE(
        "gateway_module",
        Set.of(
            "key",
            "name",
            "description",
            "service_kind",
            "base_url",
            "test_base_url",
            "production_base_url",
            "auth_type",
            "auth_name",
            "secret_ref",
            "token_url",
            "client_id_ref",
            "client_secret_ref",
            "refresh_token_ref",
            "scopes",
            "headers_json",
            "timeout_s",
            "enabled")),
    API(
        "gateway_custom_api",
        Set.of(
            "key",
            "module_key",
            "name",
            "description",
            "base_url",
            "method",
            "path",
            "auth_type",
            "auth_name",
            "secret_ref",
            "headers_json",
            "body_template",
            "params_schema_json",
            "response_path",
            "response_schema_json",
            "pagination_json",
            "retry_max",
            "timeout_s",
            "sensitive",
            "enabled",
            "category",
            "sort_order")),
    CALLBACK(
        "gateway_callback",
        Set.of("system", "platform", "url", "secret_ref", "description", "enabled")),
    ENVIRONMENT(
        "gateway_environment",
        Set.of(
            "key",
            "label",
            "description",
            "is_production",
            "base_urls_json",
            "extra_vars_json",
            "enabled"));

    /** 对应的数据库表名。 */
    public final String table;

    /** 允许通过管理接口写入的列名白名单。 */
    public final Set<String> fields;

    Kind(String table, Set<String> fields) {
      this.table = table;
      this.fields = fields;
    }
  }

  private final GatewayStore store;
  private final OperationRegistry registry;
  private final NetworkPolicy network;
  private final GatewaySettings settings;
  private final GatewayCache cache;

  /**
   * 构造配置服务（禁用配置缓存，供独立单元测试使用）。
   *
   * @param store JDBC 持久化仓库
   * @param registry 操作目录注册表
   * @param network SSRF 网络校验策略
   * @param settings 网关配置
   */
  public ConfigurationService(
      GatewayStore store,
      OperationRegistry registry,
      NetworkPolicy network,
      GatewaySettings settings) {
    this(store, registry, network, settings, GatewayCache.disabled());
  }

  /**
   * Spring 注入构造函数，模块或接口配置变更时主动失效短期缓存。
   *
   * @param store JDBC 持久化仓库
   * @param registry 操作目录注册表
   * @param network SSRF 网络校验策略
   * @param settings 网关配置
   * @param cache 网关短期配置缓存
   */
  @Autowired
  public ConfigurationService(
      GatewayStore store,
      OperationRegistry registry,
      NetworkPolicy network,
      GatewaySettings settings,
      GatewayCache cache) {
    this.store = store;
    this.registry = registry;
    this.network = network;
    this.settings = settings;
    this.cache = cache == null ? GatewayCache.disabled() : cache;
  }

  /**
   * 查询指定类别的全部配置记录，按主键升序排列。
   *
   * @param kind 配置类别
   * @return 配置记录列表
   */
  public List<Map<String, Object>> list(Kind kind) {
    return store.rows("SELECT * FROM " + kind.table + " ORDER BY id");
  }

  /**
   * 按主键查询单条配置记录。
   *
   * @param kind 配置类别
   * @param id 主键 ID
   * @return 配置记录
   * @throws GatewayException 记录不存在时抛出 404
   */
  public Map<String, Object> get(Kind kind, long id) {
    var row = store.one("SELECT * FROM " + kind.table + " WHERE id=?", id);
    if (row == null) {
      throw GatewayException.missing("配置不存在");
    }
    return row;
  }

  /**
   * 判断模块是否为启用了分环境地址的内部服务。
   *
   * @param module 模块配置行
   * @return 配置了测试或正式环境地址的内部服务返回 true
   */
  public static boolean hasEnvironmentAddresses(Map<String, Object> module) {
    return module != null
        && "internal".equals(JsonUtils.str(module, "service_kind"))
        && (module.get("test_base_url") != null || module.get("production_base_url") != null);
  }

  /**
   * 合并模块与接口配置，计算当前运行环境下生效的基础地址与鉴权配置。
   *
   * @param api 自定义接口记录
   * @param module 关联模块记录，可为空
   * @param production 当前是否为生产环境
   * @return 合并后的有效配置 Map
   */
  public static Map<String, Object> customHttpConfig(
      Map<String, Object> api, Map<String, Object> module, boolean production) {
    Map<String, Object> config = new LinkedHashMap<>();
    if (module != null) {
      config.putAll(module);
    }
    String baseUrl = JsonUtils.str(api, "base_url");
    if (hasEnvironmentAddresses(module)) {
      config.put("base_url", environmentAddress(module, production));
    } else if (!baseUrl.isBlank()) {
      config.put("base_url", baseUrl);
    }
    if (!"inherit".equals(JsonUtils.str(api, "auth_type", "inherit"))) {
      for (String key : List.of("auth_type", "auth_name", "secret_ref")) {
        config.put(key, api.get(key));
      }
    }
    return config;
  }

  /**
   * 新增或局部更新指定类别的配置，写入审计日志并失效关联缓存。
   *
   * @param kind 配置类别
   * @param id 主键 ID，为空时执行新增
   * @param body 提交字段映射
   * @param actor 操作人标识
   * @return 保存后的主键 ID
   */
  @Transactional(rollbackFor = Throwable.class)
  public long save(Kind kind, Long id, Map<String, Object> body, String actor) {
    Map<String, Object> data = new LinkedHashMap<>();
    body.forEach(
        (key, value) -> {
          if (kind.fields.contains(key) && value != null) {
            data.put(key, value);
          }
        });
    normalizeModuleAddresses(kind, data);
    if (id == null) {
      applyCreateDefaults(kind, data);
    }
    Map<String, Object> merged = new LinkedHashMap<>();
    Map<String, Object> existing = id == null ? null : get(kind, id);
    if (existing != null) {
      merged.putAll(existing);
    }
    merged.putAll(data);
    validate(kind, merged);
    if (existing != null
        && (kind == Kind.MODULE || kind == Kind.ENVIRONMENT)
        && !Objects.equals(existing.get("key"), merged.get("key"))) {
      throw GatewayException.invalid("配置标识不可修改，请新建配置");
    }
    data.put("updated_at", GatewayStore.now());
    long savedId;
    if (id == null) {
      data.put("created_by", actor);
      savedId = store.insert(kind.table, data);
    } else {
      savedId = id;
      store.edit(kind.table, savedId, data);
    }
    invalidateCache(kind);
    store.audit(
        actor,
        kind.name().toLowerCase(Locale.ROOT) + "_save",
        Long.toString(savedId),
        JsonUtils.obj("fields", data.keySet()));
    return savedId;
  }

  /**
   * 删除指定配置记录，前置校验引用关系并失效关联缓存。
   *
   * @param kind 配置类别
   * @param id 主键 ID
   * @param actor 操作人标识
   * @throws GatewayException 存在未清理关联或尝试删除当前环境时抛出 422
   */
  @Transactional(rollbackFor = Throwable.class)
  public void delete(Kind kind, long id, String actor) {
    var row = get(kind, id);
    if (kind == Kind.MODULE
        && store.count("SELECT COUNT(*) FROM gateway_custom_api WHERE module_key=?", row.get("key"))
            > 0L) {
      throw GatewayException.invalid("请先移除模块下的接口");
    }
    if (kind == Kind.ENVIRONMENT
        && (settings.current().equals(row.get("key"))
            || store.count("SELECT COUNT(*) FROM gateway_secret WHERE env=?", row.get("key"))
                > 0L)) {
      throw GatewayException.invalid("当前运行环境或包含凭据的环境不能删除");
    }
    store.update("DELETE FROM " + kind.table + " WHERE id=?", id);
    invalidateCache(kind);
    store.audit(
        actor, kind.name().toLowerCase(Locale.ROOT) + "_delete", Long.toString(id), Map.of());
  }

  private static String environmentAddress(Map<String, Object> module, boolean production) {
    return JsonUtils.str(module, production ? "production_base_url" : "test_base_url");
  }

  private static void normalizeModuleAddresses(Kind kind, Map<String, Object> data) {
    if (kind != Kind.MODULE) {
      return;
    }
    for (String field : List.of("test_base_url", "production_base_url")) {
      if (!data.containsKey(field)) {
        continue;
      }
      if (!(data.get(field) instanceof String value)) {
        throw GatewayException.invalid("环境基础地址必须为文本");
      }
      data.put(field, value.trim());
    }
  }

  private static void applyCreateDefaults(Kind kind, Map<String, Object> data) {
    if (kind == Kind.MODULE) {
      data.putIfAbsent("base_url", "");
    }
    if (kind == Kind.API) {
      // 接口可继承所属模块地址；数据库列为 NOT NULL，因此新建时补空串默认值。
      data.putIfAbsent("base_url", "");
      data.putIfAbsent("params_schema_json", "[]");
      data.putIfAbsent("pagination_json", "{}");
      data.putIfAbsent("body_template", "");
    }
    if (kind == Kind.API || kind == Kind.MODULE) {
      data.putIfAbsent("headers_json", "{}");
    }
  }

  private void invalidateCache(Kind kind) {
    if (kind == Kind.API) {
      cache.invalidateCustomApis();
    } else if (kind == Kind.MODULE) {
      cache.invalidateModules();
    }
  }

  private void validate(Kind kind, Map<String, Object> config) {
    validateCommonFields(config);
    if (kind == Kind.ENVIRONMENT) {
      if (!JsonUtils.str(config, "key").matches("[a-z][a-z0-9_-]{1,31}")) {
        throw GatewayException.invalid("环境标识不合法");
      }
      return;
    }
    if (kind == Kind.CALLBACK) {
      validateCallback(config);
      return;
    }
    String key = JsonUtils.str(config, "key");
    String baseUrl = JsonUtils.str(config, "base_url");
    String authType = JsonUtils.str(config, "auth_type", "none");
    boolean scopedAddress = false;
    if (kind == Kind.MODULE) {
      String serviceKind = JsonUtils.str(config, "service_kind", "third_party");
      if (!Set.of("third_party", "internal").contains(serviceKind)) {
        throw GatewayException.invalid("服务来源必须为 third_party 或 internal");
      }
      if (!key.matches("[a-z][a-z0-9_]{1,31}")
          || registry.contract().path("platforms").findValuesAsText("platform").contains(key)) {
        throw GatewayException.invalid("模块标识无效或与内置平台冲突");
      }
      scopedAddress = hasEnvironmentAddresses(config);
      if (scopedAddress) {
        validateEnvironmentAddress(JsonUtils.str(config, "test_base_url"), "测试");
        validateEnvironmentAddress(JsonUtils.str(config, "production_base_url"), "正式");
        baseUrl = environmentAddress(config, settings.production());
      } else if (config.get("test_base_url") != null || config.get("production_base_url") != null) {
        throw GatewayException.invalid("仅内部服务支持按环境配置基础地址");
      }
    } else {
      if (!key.matches("[a-z][a-z0-9_]*\\.[a-z][a-z0-9_]*\\.[a-z][a-z0-9_]*")
          || registry.builtin(key)) {
        throw GatewayException.invalid("操作标识无效或与内置操作冲突");
      }
      String moduleKey = JsonUtils.str(config, "module_key");
      if (!moduleKey.isBlank()) {
        if (!key.startsWith(moduleKey + ".")) {
          throw GatewayException.invalid("操作标识必须以模块标识开头");
        }
        var moduleRow = store.one("SELECT * FROM gateway_module WHERE key=?", moduleKey);
        if (moduleRow == null) {
          throw GatewayException.invalid("模块不存在");
        }
        scopedAddress = hasEnvironmentAddresses(moduleRow);
        if (scopedAddress) {
          baseUrl = environmentAddress(moduleRow, settings.production());
        } else if (baseUrl.isBlank()) {
          baseUrl = JsonUtils.str(moduleRow, "base_url");
        }
      }
      validateApiRequestMeta(config);
    }
    if (!scopedAddress || !baseUrl.isBlank()) {
      network.resolve(baseUrl);
    }
    validateAuthAndTimeout(config, authType);
  }

  private void validateCommonFields(Map<String, Object> config) {
    for (var entry : config.entrySet()) {
      if (entry.getValue() instanceof String text && text.length() > 2_000_000) {
        throw GatewayException.invalid("配置字段过长");
      }
    }
    if (JsonUtils.str(config, "description").length() > 255
        || JsonUtils.str(config, "name").length() > 64) {
      throw GatewayException.invalid("名称或说明过长");
    }
    if (config.containsKey("enabled")) {
      config.put("enabled", JsonUtils.bool(config.get("enabled")));
    }
    for (String field :
        List.of("headers_json", "pagination_json", "base_urls_json", "response_schema_json")) {
      if (config.get(field) != null
          && !(JsonUtils.parse(JsonUtils.str(config, field)) instanceof Map<?, ?>)) {
        throw GatewayException.invalid(field + " 必须是 JSON 对象");
      }
    }
    if (settings.production() && config.get("headers_json") != null) {
      var headers = JsonUtils.map(JsonUtils.parse(JsonUtils.str(config, "headers_json")));
      for (String header : headers.keySet()) {
        String lowerName = header.toLowerCase(Locale.ROOT);
        if ("cookie".equals(lowerName)
            || lowerName.matches(".*(?:authorization|token|api[-_]?key|secret).*")) {
          throw GatewayException.invalid("生产鉴权请求头请使用 Secret Manager 凭据引用: " + header);
        }
      }
    }
    if (config.get("response_schema_json") != null) {
      var responseSchema =
          JsonUtils.tree(JsonUtils.parse(JsonUtils.str(config, "response_schema_json")));
      validateResponseRefs(responseSchema);
    }
    for (String field : List.of("params_schema_json", "extra_vars_json")) {
      if (config.containsKey(field)
          && !(JsonUtils.parse(JsonUtils.str(config, field)) instanceof List<?>)) {
        throw GatewayException.invalid(field + " 必须是 JSON 数组");
      }
    }
    if (!JsonUtils.str(config, "body_template").isBlank()) {
      JsonUtils.parse(JsonUtils.str(config, "body_template"));
    }
    for (String field :
        List.of("secret_ref", "client_id_ref", "client_secret_ref", "refresh_token_ref")) {
      String ref = JsonUtils.str(config, field);
      if (!ref.isBlank() && !ref.matches("CUSTOM_[A-Z0-9_]{1,57}")) {
        throw GatewayException.invalid("凭据引用必须以 CUSTOM_ 开头");
      }
    }
  }

  private void validateCallback(Map<String, Object> config) {
    if (store.one("SELECT id FROM gateway_system WHERE key=?", config.get("system")) == null) {
      throw GatewayException.invalid("系统不存在");
    }
    if (JsonUtils.str(config, "platform").isBlank()) {
      throw GatewayException.invalid("平台不能为空");
    }
    URI callbackUri = URI.create(JsonUtils.str(config, "url"));
    if (callbackUri.getHost() == null
        || !Set.of("http", "https").contains(callbackUri.getScheme())
        || callbackUri.getUserInfo() != null) {
      throw GatewayException.invalid("回调地址无效");
    }
  }

  private static void validateApiRequestMeta(Map<String, Object> config) {
    String path = JsonUtils.str(config, "path", "/");
    if (!path.startsWith("/") || path.startsWith("//") || path.contains("\\")) {
      throw GatewayException.invalid("接口路径必须是站内绝对路径");
    }
    if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE")
        .contains(JsonUtils.str(config, "method", "GET"))) {
      throw GatewayException.invalid("HTTP 方法不支持");
    }
    int retries = JsonUtils.integer(config.get("retry_max"), 1);
    if (retries < 1 || retries > 5) {
      throw GatewayException.invalid("重试次数必须为 1–5");
    }
  }

  private void validateAuthAndTimeout(Map<String, Object> config, String authType) {
    if (!Set.of("none", "inherit", "bearer", "header", "basic", "query", "oauth2_refresh")
        .contains(authType)) {
      throw GatewayException.invalid("鉴权类型不支持");
    }
    if (Set.of("bearer", "header", "basic", "query").contains(authType)
        && JsonUtils.str(config, "secret_ref").isBlank()) {
      throw GatewayException.invalid("请设置凭据引用名称");
    }
    if ("oauth2_refresh".equals(authType)) {
      network.resolve(JsonUtils.str(config, "token_url"));
      for (String name : List.of("client_id_ref", "client_secret_ref", "refresh_token_ref")) {
        if (JsonUtils.str(config, name).isBlank()) {
          throw GatewayException.invalid("OAuth2 配置缺少 " + name);
        }
      }
    }
    double timeout = config.get("timeout_s") instanceof Number number ? number.doubleValue() : 30.0;
    if (timeout < 1.0 || timeout > 120.0) {
      throw GatewayException.invalid("超时必须为 1–120 秒");
    }
  }

  private static void validateEnvironmentAddress(String address, String label) {
    if (address.isBlank()) {
      return;
    }
    try {
      URI uri = URI.create(address);
      if (address.length() <= 255
          && uri.getHost() != null
          && ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
          && uri.getUserInfo() == null
          && uri.getQuery() == null
          && uri.getFragment() == null) {
        return;
      }
    } catch (IllegalArgumentException error) {
      log.debug("Rejected malformed environment address, type={}", error.getClass().getSimpleName());
    }
    throw GatewayException.invalid(label + "基础地址必须为有效的 HTTP(S) 地址");
  }

  private void validateResponseRefs(JsonNode node) {
    if (node.isObject()) {
      if (node.has("$ref") && !node.path("$ref").asText().startsWith("#/$defs/")) {
        throw GatewayException.invalid("响应契约仅支持本地 #/$defs/ 引用");
      }
      node.elements().forEachRemaining(this::validateResponseRefs);
    } else if (node.isArray()) {
      node.elements().forEachRemaining(this::validateResponseRefs);
    }
  }
}
