package group.cyt.common.module.grant.service;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayCache;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.registry.model.OperationDefinition;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 调用方操作授权服务。
 *
 * 统一承担运行时权限判定、目录范围授权校验、管理后台权限矩阵预览与授权规则变更审计，确保运行时与后台展示使用同一套决策逻辑。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@Service
public class AuthorizationService {
  private static final String PATTERN_REGEX = "\\*|[a-z][a-z0-9_]*(?:\\.[a-z][a-z0-9_]*)*(?:\\.\\*)?";
  private final GatewayStore store;
  private final OperationRegistry registry;
  private final GatewayCache cache;

  /**
   * 构造授权服务（禁用配置缓存，供独立单元测试使用）。
   *
   * @param store JDBC 持久化仓库
   * @param registry 操作目录注册表
   */
  public AuthorizationService(GatewayStore store, OperationRegistry registry) {
    this(store, registry, GatewayCache.disabled());
  }

  /**
   * Spring 注入构造函数，启用按系统粒度的授权规则短期缓存。
   *
   * @param store JDBC 持久化仓库
   * @param registry 操作目录注册表
   * @param cache 网关短期配置缓存
   */
  @Autowired
  public AuthorizationService(
      GatewayStore store, OperationRegistry registry, GatewayCache cache) {
    this.store = store;
    this.registry = registry;
    this.cache = cache == null ? GatewayCache.disabled() : cache;
  }

  /**
   * 校验普通业务系统对目标操作的调用权限，并返回生效配额。
   *
   * @param system 调用方系统标识
   * @param operation 目标操作定义
   * @return 生效配额字符串（优先规则覆盖值，否则回落操作默认值）
   * @throws GatewayException 未授权、被拒绝或目录调用方误走普通入口时抛出 403
   */
  public String check(String system, OperationDefinition operation) {
    if (NasDirectoryGrant.caller(system)) {
      throw GatewayException.forbidden("目录调用方需要验证操作范围");
    }
    return check(system, operation, null);
  }

  /**
   * 校验目录受限调用方的桶与前缀范围授权，并返回生效配额。
   *
   * @param system 目录调用方系统标识
   * @param operation 目标 NAS 操作定义
   * @param params 已校验的请求参数
   * @param apiKeyId 已认证的 API Key 主键
   * @return 生效配额字符串
   * @throws GatewayException 凭据不符或越出授权目录范围时抛出 403
   */
  public String checkDirectory(
      String system, OperationDefinition operation, Map<String, Object> params, String apiKeyId) {
    if (!NasDirectoryGrant.caller(system) || apiKeyId.isBlank()) {
      throw GatewayException.forbidden("目录调用方需要有效 API Key");
    }
    return check(system, operation, params);
  }

  /**
   * 按同一套规则计算单次操作的授权结果，供运行时调用、权限页与批量预览共用。
   *
   * @param operation 目标操作定义
   * @param grants 该系统的全部授权规则
   * @return 包含 allowed、reason、quota 与命中 rules 的决策结果
   */
  public Map<String, Object> decision(
      OperationDefinition operation, List<Map<String, Object>> grants) {
    Set<String> names = registry.acceptedNames(operation.key());
    Instant now = Instant.now();
    var matched =
        grants.stream()
            .filter(
                grant ->
                    grant.get("expires_at") == null
                        || Instant.parse(grant.get("expires_at").toString()).isAfter(now))
            .filter(
                grant ->
                    names.stream()
                        .anyMatch(
                            acceptedName ->
                                OperationRegistry.matches(
                                    JsonUtils.str(grant, "operation_pattern"), acceptedName)))
            .toList();
    var denied =
        matched.stream().filter(grant -> "deny".equals(JsonUtils.str(grant, "effect"))).toList();
    var allowed =
        matched.stream()
            .filter(
                grant ->
                    "allow".equals(JsonUtils.str(grant, "effect"))
                        || ("scoped".equals(JsonUtils.str(grant, "effect"))
                            && operation.key().equals(grant.get("operation_pattern"))
                            && NasDirectoryGrant.caller(JsonUtils.str(grant, "system"))))
            .filter(
                grant ->
                    !operation.sensitive()
                        || names.contains(JsonUtils.str(grant, "operation_pattern")))
            .max(
                Comparator.comparingInt(
                    grant -> JsonUtils.str(grant, "operation_pattern").replace("*", "").length()));
    boolean enabled = denied.isEmpty() && allowed.isPresent();
    String effectiveQuota = allowed.map(grant -> JsonUtils.str(grant, "quota")).orElse("");
    String reason =
        !denied.isEmpty()
            ? "被拒绝规则阻止："
                + denied.stream().map(grant -> JsonUtils.str(grant, "operation_pattern")).toList()
            : enabled ? "已授权" : operation.sensitive() ? "敏感操作需要精确授权" : "尚未授权或授权已过期";
    return JsonUtils.obj(
        "operation",
        operation.key(),
        "allowed",
        enabled,
        "reason",
        reason,
        "quota",
        effectiveQuota.isBlank() ? operation.quota() : effectiveQuota,
        "rules",
        matched.stream()
            .map(
                grant ->
                    JsonUtils.obj(
                        "id",
                        grant.get("id"),
                        "operation_pattern",
                        grant.get("operation_pattern"),
                        "effect",
                        grant.get("effect")))
            .toList());
  }

  /**
   * 布尔形式判断调用方是否有权调用指定操作。
   *
   * @param system 调用方系统标识
   * @param operation 目标操作定义
   * @return 已授权返回 true，否则返回 false
   */
  public boolean allowed(String system, OperationDefinition operation) {
    try {
      check(system, operation);
      return true;
    } catch (GatewayException error) {
      return false;
    }
  }

  /**
   * 计算指定系统在全部操作目录上的生效权限清单。
   *
   * @param system 调用方系统标识
   * @return 系统标识与操作生效权限列表
   */
  public Object effective(String system) {
    var grants = store.rows("SELECT * FROM gateway_grant WHERE system=?", system);
    return JsonUtils.obj(
        "system",
        system,
        "operations",
        registry.operations().stream().map(operation -> decision(operation, grants)).toList());
  }

  /**
   * 构建全部启用系统对操作目录的授权矩阵。
   *
   * @return 操作总数与各系统已授权操作列表
   */
  public Object matrix() {
    var operations = registry.operations();
    var allGrants = store.rows("SELECT * FROM gateway_grant");
    var grantsBySystem =
        allGrants.stream().collect(Collectors.groupingBy(grant -> JsonUtils.str(grant, "system")));
    return JsonUtils.obj(
        "operation_count",
        operations.size(),
        "systems",
        store
            .rows("SELECT key,display_name FROM gateway_system WHERE enabled=true ORDER BY id")
            .stream()
            .map(
                systemRow -> {
                  String systemKey = JsonUtils.str(systemRow, "key");
                  var systemGrants = grantsBySystem.getOrDefault(systemKey, List.of());
                  return JsonUtils.obj(
                      "key",
                      systemKey,
                      "display_name",
                      systemRow.get("display_name"),
                      "admin_simulation_supported",
                      !NasDirectoryGrant.caller(systemKey),
                      "allowed",
                      operations.stream()
                          .filter(
                              operation ->
                                  JsonUtils.bool(decision(operation, systemGrants).get("allowed")))
                          .map(OperationDefinition::key)
                          .toList());
                })
            .toList());
  }

  /**
   * 新增或更新单条授权规则，写入授权审计并在提交时失效该系统授权缓存。
   *
   * @param body 授权规则字段映射
   * @param actor 操作人标识
   * @return 包含规则 ID 与动作类型（create/update）的结果对象
   */
  @Transactional(rollbackFor = Throwable.class)
  public Object upsert(Map<String, Object> body, String actor) {
    String system = JsonUtils.str(body, "system");
    String pattern = JsonUtils.str(body, "operation_pattern");
    String effect = JsonUtils.str(body, "effect", "allow");
    if (store.one("SELECT id FROM gateway_system WHERE key=? FOR UPDATE", system) == null) {
      throw GatewayException.invalid("系统不存在");
    }
    boolean directoryCaller = NasDirectoryGrant.caller(system);
    String bucket = JsonUtils.str(body, "scope_bucket");
    String prefix = JsonUtils.str(body, "scope_prefix");
    validateGrantRule(body, directoryCaller, pattern, effect, bucket, prefix);
    String quota = JsonUtils.str(body, "quota");
    if (!quota.isBlank()) {
      QuotaService.parse(quota);
    }
    var data =
        JsonUtils.obj(
            "system",
            system,
            "operation_pattern",
            pattern,
            "effect",
            effect,
            "scope_bucket",
            directoryCaller ? bucket : null,
            "scope_prefix",
            directoryCaller ? prefix : null,
            "quota",
            quota.isBlank() ? null : quota,
            "expires_at",
            GatewayStore.timestamp(body.get("expires_at")),
            "note",
            JsonUtils.str(body, "note"),
            "granted_by",
            actor);
    var existing =
        store.one(
            "SELECT id FROM gateway_grant WHERE system=? AND operation_pattern=?", system, pattern);
    long id;
    if (existing == null) {
      id = store.insert("gateway_grant", data);
    } else {
      id = ((Number) existing.get("id")).longValue();
      store.edit("gateway_grant", id, data);
    }
    cache.invalidateGrants(system);
    String action = existing == null ? "create" : "update";
    store.insert(
        "gateway_grant_audit",
        JsonUtils.obj(
            "actor",
            actor,
            "action",
            action,
            "system",
            system,
            "operation_pattern",
            pattern,
            "detail",
            JsonUtils.write(data)));
    store.audit(actor, "grant_upsert", system + ":" + pattern, JsonUtils.obj("effect", effect));
    return JsonUtils.obj("ok", true, "id", id, "action", action);
  }

  /**
   * 切换指定系统对单个精确操作的允许/拒绝状态，保留原配额与备注。
   *
   * @param system 系统标识
   * @param operation 操作标识或别名
   * @param enabled true 表示允许，false 表示拒绝
   * @param confirm 敏感操作二次确认标记
   * @param actor 操作人标识
   * @return 写入结果对象
   */
  @Transactional(rollbackFor = Throwable.class)
  public Object toggle(
      String system, String operation, boolean enabled, boolean confirm, String actor) {
    String canonicalKey = registry.canonical(operation);
    if (store.one("SELECT id FROM gateway_system WHERE key=? FOR UPDATE", system) == null) {
      throw GatewayException.invalid("系统不存在");
    }
    var existing =
        store.one(
            "SELECT * FROM gateway_grant WHERE system=? AND operation_pattern=?",
            system,
            canonicalKey);
    var body = existing == null ? new LinkedHashMap<String, Object>() : new LinkedHashMap<>(existing);
    body.putAll(
        JsonUtils.obj(
            "system",
            system,
            "operation_pattern",
            canonicalKey,
            "effect",
            enabled ? (NasDirectoryGrant.caller(system) ? "scoped" : "allow") : "deny",
            "confirm_sensitive",
            confirm));
    return upsert(body, actor);
  }

  /**
   * 删除指定授权规则，记录审计并失效对应系统的授权缓存。
   *
   * @param id 授权规则主键
   * @param actor 操作人标识
   * @throws GatewayException 规则不存在时抛出 404
   */
  @Transactional(rollbackFor = Throwable.class)
  public void delete(long id, String actor) {
    var row = store.one("SELECT * FROM gateway_grant WHERE id=?", id);
    if (row == null) {
      throw GatewayException.missing("授权不存在");
    }
    store.one("SELECT id FROM gateway_system WHERE key=? FOR UPDATE", row.get("system"));
    row = store.one("SELECT * FROM gateway_grant WHERE id=?", id);
    if (row == null) {
      throw GatewayException.missing("授权不存在");
    }
    store.update("DELETE FROM gateway_grant WHERE id=?", id);
    cache.invalidateGrants(JsonUtils.str(row, "system"));
    store.insert(
        "gateway_grant_audit",
        JsonUtils.obj(
            "actor",
            actor,
            "action",
            "delete",
            "system",
            row.get("system"),
            "operation_pattern",
            row.get("operation_pattern"),
            "detail",
            ""));
    store.audit(actor, "grant_delete", Long.toString(id), Map.of());
  }

  private String check(String system, OperationDefinition operation, Map<String, Object> params) {
    List<Map<String, Object>> grants;
    try {
      grants =
          cache.getGrants(
              system,
              () -> List.copyOf(store.rows("SELECT * FROM gateway_grant WHERE system=?", system)));
    } catch (DataAccessException error) {
      throw GatewayException.forbidden("授权策略暂不可用，已拒绝调用");
    }
    if (params != null) {
      grants =
          grants.stream()
              .filter(
                  grant ->
                      "deny".equals(grant.get("effect"))
                          || ("scoped".equals(grant.get("effect"))
                              && operation.key().equals(grant.get("operation_pattern"))
                              && NasDirectoryGrant.permits(
                                  operation.key(),
                                  JsonUtils.str(grant, "scope_bucket"),
                                  JsonUtils.str(grant, "scope_prefix"),
                                  params)))
              .toList();
    }
    var decisionResult = decision(operation, grants);
    if (!JsonUtils.bool(decisionResult.get("allowed"))) {
      throw GatewayException.forbidden(JsonUtils.str(decisionResult, "reason"));
    }
    return JsonUtils.str(decisionResult, "quota");
  }

  private void validateGrantRule(
      Map<String, Object> body,
      boolean directoryCaller,
      String pattern,
      String effect,
      String bucket,
      String prefix) {
    boolean scoped = "scoped".equals(effect);
    if (scoped
        && (!directoryCaller
            || !NasDirectoryGrant.OPERATIONS.contains(pattern)
            || !NasDirectoryGrant.validScope(bucket, prefix))) {
      throw GatewayException.invalid("目录授权需要明确的 NAS 操作、桶和目录");
    }
    Set<String> allowedEffects =
        directoryCaller ? Set.of("scoped", "deny") : Set.of("allow", "deny");
    if (!allowedEffects.contains(effect) || !pattern.matches(PATTERN_REGEX)) {
      throw GatewayException.invalid("授权规则格式无效");
    }
    if (!pattern.contains("*")) {
      var operation = registry.grantTarget(pattern);
      if (operation.sensitive()
          && !"deny".equals(effect)
          && !JsonUtils.bool(body.get("confirm_sensitive"))) {
        throw GatewayException.invalid("敏感操作需要 confirm_sensitive=true");
      }
    }
    if (JsonUtils.str(body, "note").length() > 255 || pattern.length() > 128) {
      throw GatewayException.invalid("授权字段过长");
    }
  }
}
