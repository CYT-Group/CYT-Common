package group.cyt.common.module.registry.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayCache;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.registry.catalog.BuiltinCatalog;
import group.cyt.common.module.registry.model.OperationDefinition;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 网关操作目录注册表。
 *
 * 统一管理版本化契约生成的内置操作与数据库维护的自定义 HTTP 操作，并负责别名归一、通配匹配和 JSON Schema 入参校验。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@Service
public class OperationRegistry {
  private static final Comparator<OperationDefinition> OPERATION_ORDER =
      Comparator.comparing(OperationDefinition::platform)
          .thenComparing(OperationDefinition::sortOrder)
          .thenComparing(OperationDefinition::key);

  private final Map<String, OperationDefinition> builtins = new LinkedHashMap<>();
  private final Map<String, String> aliases;
  private final Map<String, Set<String>> acceptedByKey;
  private final Map<String, JsonSchema> validators = new ConcurrentHashMap<>();
  private final GatewayStore store;
  private final GatewayCache cache;
  private final JsonNode contract;

  /**
   * 构造操作注册表（禁用自定义操作缓存，供独立单元测试使用）。
   *
   * @param store JDBC 持久化仓库
   */
  public OperationRegistry(GatewayStore store) {
    this(store, GatewayCache.disabled());
  }

  /**
   * Spring 注入构造函数，加载内置契约并预构建别名反向索引。
   *
   * @param store JDBC 持久化仓库
   * @param cache 网关短期配置缓存
   */
  @Autowired
  public OperationRegistry(GatewayStore store, GatewayCache cache) {
    this.store = store;
    this.cache = cache == null ? GatewayCache.disabled() : cache;
    var catalog = BuiltinCatalog.standard();
    this.contract = catalog.contract();
    this.aliases = catalog.aliases();
    for (var operation : catalog.operations()) {
      builtins.put(operation.key(), operation);
    }
    Map<String, Set<String>> reverse = new HashMap<>();
    aliases.forEach(
        (legacyKey, canonicalKey) ->
            reverse.computeIfAbsent(canonicalKey, key -> new HashSet<>(Set.of(key))).add(legacyKey));
    Map<String, Set<String>> immutableReverse = new HashMap<>();
    reverse.forEach((key, names) -> immutableReverse.put(key, Set.copyOf(names)));
    this.acceptedByKey = Map.copyOf(immutableReverse);
  }

  /**
   * 获取内置网关契约 JSON 根节点。
   *
   * @return 契约根节点
   */
  public JsonNode contract() {
    return contract;
  }

  /**
   * 将旧操作别名或两段式简写归一化为三段标准操作键。
   *
   * @param key 原始操作标识
   * @return 标准操作键
   */
  public String canonical(String key) {
    if (aliases.containsKey(key)) {
      return aliases.get(key);
    }
    return key.split("\\.").length == 2 ? key.replaceFirst("\\.", ".actions.") : key;
  }

  /**
   * 返回某标准操作键对应的全部可匹配名称（包含标准键与历史兼容别名）。
   *
   * @param key 标准操作键
   * @return 不可变名称集合
   */
  public Set<String> acceptedNames(String key) {
    Set<String> cached = acceptedByKey.get(key);
    return cached != null ? cached : Set.of(key);
  }

  /**
   * 根据标准操作键生成对外 HTTP 路径。
   *
   * @param key 标准操作键
   * @return 以 /integrations/ 开头的路径
   */
  public static String path(String key) {
    return "/integrations/" + key.replace('.', '/').replace('_', '-');
  }

  /**
   * 判断授权模式是否匹配指定操作键，支持全通配 {@code *} 与整段前缀通配 {@code prefix.*}。
   *
   * @param pattern 授权规则模式
   * @param key 目标操作键
   * @return 匹配返回 true
   */
  public static boolean matches(String pattern, String key) {
    if ("*".equals(pattern)) {
      return true;
    }
    if (pattern.endsWith(".*")) {
      String prefix = pattern.substring(0, pattern.length() - 2);
      return key.equals(prefix) || key.startsWith(prefix + ".");
    }
    return pattern.equals(key);
  }

  /**
   * 返回当前全部已启用操作（内置 + 数据库自定义）并应用后台分类与排序覆盖。
   *
   * @return 按平台、排序号和键升序排列的操作定义列表
   */
  public List<OperationDefinition> operations() {
    List<OperationDefinition> all = new ArrayList<>(builtins.values());
    for (var row :
        store.rows(
            "SELECT a.* FROM gateway_custom_api a "
                + "LEFT JOIN gateway_module m ON a.module_key=m.key "
                + "WHERE a.enabled=true AND (a.module_key='' OR m.enabled=true)")) {
      all.add(custom(row));
    }
    Map<String, Map<String, Object>> overridesByKey = new HashMap<>();
    for (var row : store.rows("SELECT * FROM gateway_op_order")) {
      overridesByKey.put(JsonUtils.str(row, "operation_key"), row);
    }
    return all.stream()
        .map(
            operation -> {
              var override = overridesByKey.get(operation.key());
              if (override == null) {
                return operation;
              }
              return new OperationDefinition(
                  operation.key(),
                  operation.platform(),
                  operation.summary(),
                  operation.description(),
                  operation.quota(),
                  operation.sensitive(),
                  operation.idempotent(),
                  operation.timeoutSeconds(),
                  operation.retryMax(),
                  operation.since(),
                  operation.deprecated(),
                  operation.tags(),
                  JsonUtils.str(override, "category", operation.category()),
                  JsonUtils.integer(override.get("sort_order"), operation.sortOrder()),
                  operation.path(),
                  operation.schema());
            })
        .sorted(OPERATION_ORDER)
        .toList();
  }

  /**
   * 返回排序后的全部内置操作定义。
   *
   * @return 内置操作定义列表
   */
  public List<OperationDefinition> builtinOperations() {
    return builtins.values().stream().sorted(OPERATION_ORDER).toList();
  }

  /**
   * 按标识或别名查找已启用的操作定义。
   *
   * @param key 操作标识或别名
   * @return 对应的操作定义
   * @throws GatewayException 操作未注册或未启用时抛出 404
   */
  public OperationDefinition get(String key) {
    String current = canonical(key);
    if (builtins.containsKey(current)) {
      return builtins.get(current);
    }
    var row =
        cache
            .getCustomApi(
                "op:" + current,
                () ->
                    Optional.ofNullable(
                        store.one(
                            "SELECT a.* FROM gateway_custom_api a LEFT JOIN gateway_module m ON a.module_key=m.key WHERE a.key=? AND a.enabled=true AND (a.module_key='' OR m.enabled=true)",
                            current)))
            .orElse(null);
    if (row == null) {
      throw new GatewayException(404, "operation_not_found", "未注册的操作: " + key, false);
    }
    return custom(row);
  }

  /**
   * 查找可配置授权的目标操作；内部服务草稿接口允许先配置授权后再发布启用。
   *
   * @param key 操作标识或别名
   * @return 目标操作定义
   */
  public OperationDefinition grantTarget(String key) {
    String current = canonical(key);
    if (builtins.containsKey(current)) {
      return builtins.get(current);
    }
    var row =
        store.one(
            "SELECT a.* FROM gateway_custom_api a JOIN gateway_module m ON a.module_key=m.key "
                + "WHERE a.key=? AND m.service_kind='internal'",
            current);
    return row == null ? get(key) : custom(row);
  }

  /**
   * 判断给定操作标识是否属于内置操作。
   *
   * @param key 操作标识或别名
   * @return 属于内置操作返回 true
   */
  public boolean builtin(String key) {
    return builtins.containsKey(canonical(key));
  }

  /**
   * 对请求参数执行归一化、Schema 默认值补齐、JSON Schema 校验以及跨字段业务规则校验。
   *
   * @param operation 目标操作定义
   * @param params 原始调用参数
   * @return 校验并补齐默认值后的参数 Map
   * @throws GatewayException 校验不通过时抛出 422
   */
  public Map<String, Object> validate(OperationDefinition operation, Map<String, Object> params) {
    ObjectNode input =
        JsonUtils.tree(
                ParameterRules.normalize(operation.key(), params == null ? Map.of() : params))
            .deepCopy();
    applyDefaults(input, operation.schema(), operation.schema());
    // 内置操作 Schema 启动后不可变，直接按操作键缓存，避免每次请求序列化 Schema 并计算 SHA-256。
    String cacheKey =
        builtins.containsKey(operation.key())
            ? "builtin:" + operation.key()
            : operation.key() + ":" + JsonUtils.sha(operation.schema().toString());
    JsonSchema validator =
        validators.computeIfAbsent(
            cacheKey,
            key ->
                JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                    .getSchema(operation.schema()));
    var errors =
        validator.validate(
            input,
            context -> {
              // Draft 2020-12 默认将 format 视作注解而非断言，需为订单更新接口显式开启格式断言。
              if ("shopify.orders.update".equals(operation.key())) {
                context.getExecutionConfig().setFormatAssertionsEnabled(true);
              }
            });
    if (!errors.isEmpty()) {
      throw GatewayException.invalid("入参校验失败")
          .detail(
              errors.stream()
                  .map(validationError -> JsonUtils.obj("message", validationError.getMessage()))
                  .toList());
    }
    Map<String, Object> validated =
        JsonUtils.MAPPER.convertValue(input, new TypeReference<>() {});
    ParameterRules.validate(operation.key(), validated);
    return validated;
  }

  /**
   * 将数据库自定义接口配置行转换为运行时操作定义。
   *
   * @param row gateway_custom_api 表记录
   * @return 运行时操作定义
   */
  public OperationDefinition custom(Map<String, Object> row) {
    String key = JsonUtils.str(row, "key");
    ObjectNode schema = JsonUtils.MAPPER.createObjectNode();
    schema.put("type", "object");
    schema.put("additionalProperties", false);
    ObjectNode properties = schema.putObject("properties");
    ArrayNode required = schema.putArray("required");
    ObjectNode requestExample = JsonUtils.MAPPER.createObjectNode();
    boolean completeExample = true;
    for (Object item :
        JsonUtils.list(JsonUtils.parse(JsonUtils.str(row, "params_schema_json", "[]")))) {
      var param = JsonUtils.map(item);
      String name = JsonUtils.str(param, "name");
      if (name.isBlank()) {
        continue;
      }
      ObjectNode field = JsonUtils.MAPPER.createObjectNode();
      String type = JsonUtils.str(param, "type", "string");
      String schemaType =
          switch (type) {
            case "int" -> "integer";
            case "float" -> "number";
            case "bool" -> "boolean";
            default -> type;
          };
      field.put("type", schemaType);
      if (param.containsKey("default") && param.get("default") != null) {
        field.set("default", JsonUtils.tree(param.get("default")));
      }
      if (param.get("example") != null) {
        requestExample.set(name, JsonUtils.tree(param.get("example")));
      }
      field.put("description", JsonUtils.str(param, "description"));
      properties.set(name, field);
      if (JsonUtils.bool(param.get("required"))) {
        required.add(name);
        if (!requestExample.has(name) && !field.has("default")) {
          completeExample = false;
        }
      }
    }
    if (completeExample && !requestExample.isEmpty()) {
      schema.putArray("examples").add(requestExample);
    }
    return new OperationDefinition(
        key,
        key.split("\\.")[0],
        JsonUtils.str(row, "name"),
        JsonUtils.str(row, "description"),
        "60/min",
        JsonUtils.bool(row.get("sensitive")),
        false,
        ((Number) row.getOrDefault("timeout_s", 30)).doubleValue(),
        JsonUtils.integer(row.get("retry_max"), 1),
        "2026-10",
        false,
        "GET".equals(JsonUtils.str(row, "method", "GET")) ? List.of("read") : List.of(),
        JsonUtils.str(row, "category"),
        JsonUtils.integer(row.get("sort_order"), 0),
        path(key),
        schema);
  }

  private void applyDefaults(JsonNode value, JsonNode schema, JsonNode root) {
    JsonNode activeSchema =
        schema.has("$ref") ? root.at(schema.get("$ref").asText().substring(1)) : schema;
    if (value instanceof ObjectNode objectNode) {
      var fields = activeSchema.path("properties").fields();
      while (fields.hasNext()) {
        var fieldEntry = fields.next();
        if (!objectNode.has(fieldEntry.getKey()) && fieldEntry.getValue().has("default")) {
          objectNode.set(fieldEntry.getKey(), fieldEntry.getValue().get("default").deepCopy());
        }
        if (objectNode.has(fieldEntry.getKey())) {
          applyDefaults(objectNode.get(fieldEntry.getKey()), fieldEntry.getValue(), root);
        }
      }
    } else if (value.isArray()) {
      for (JsonNode item : value) {
        applyDefaults(item, activeSchema.path("items"), root);
      }
    }
    for (JsonNode branch : activeSchema.path("anyOf")) {
      String branchType = branch.path("type").asText();
      if ("object".equals(branchType) || "array".equals(branchType) || branch.has("$ref")) {
        applyDefaults(value, branch, root);
      }
    }
  }
}
