package group.cyt.common.module.grant.service;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.registry.model.OperationDefinition;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 批量授权预览与提交服务。
 *
 * 仅对调用方显式勾选的操作生成精确规则，不通过通配符隐式授权未来新增操作，并通过修订摘要防止并发覆盖。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@Service
public class GrantBatchService {
  private final GatewayStore store;
  private final OperationRegistry registry;
  private final AuthorizationService authorization;

  /**
   * 构造批量授权服务。
   *
   * @param store JDBC 持久化仓库
   * @param registry 操作目录注册表
   * @param authorization 单条授权服务
   */
  public GrantBatchService(
      GatewayStore store, OperationRegistry registry, AuthorizationService authorization) {
    this.store = store;
    this.registry = registry;
    this.authorization = authorization;
  }

  /**
   * 锁定系统记录并计算批量授权预览计划及修订摘要。
   *
   * @param body 包含 system、effect 与 operations 列表的请求体
   * @return 变更明细、冲突项、敏感项统计及 revision 摘要
   */
  @Transactional(rollbackFor = Throwable.class)
  public Map<String, Object> preview(Map<String, Object> body) {
    String system = JsonUtils.str(body, "system");
    if (store.one("SELECT id FROM gateway_system WHERE key=? FOR UPDATE", system) == null) {
      throw GatewayException.invalid("系统不存在");
    }
    String effect = JsonUtils.str(body, "effect");
    if (!Set.of("allow", "deny").contains(effect)) {
      throw GatewayException.invalid("批量策略必须为 allow 或 deny");
    }
    var requested = JsonUtils.list(body.get("operations"));
    if (requested.isEmpty() || requested.size() > 500) {
      throw GatewayException.invalid("每批请选择 1–500 个操作");
    }
    var selected = new TreeMap<String, OperationDefinition>();
    for (Object name : requested) {
      if (!(name instanceof String key)) {
        throw GatewayException.invalid("操作必须为字符串标识");
      }
      var operation = registry.get(key);
      selected.put(operation.key(), operation);
    }
    var grants = store.rows("SELECT * FROM gateway_grant WHERE system=? ORDER BY id", system);
    var items = new ArrayList<Map<String, Object>>();
    boolean targetAllow = "allow".equals(effect);
    for (var operation : selected.values()) {
      items.add(simulateOperation(operation, grants, effect, targetAllow));
    }
    long changed =
        items.stream()
            .filter(item -> !JsonUtils.bool(item.get("noop")) && !JsonUtils.bool(item.get("blocked")))
            .count();
    long sensitive =
        targetAllow
            ? items.stream()
                .filter(
                    item ->
                        !JsonUtils.bool(item.get("noop"))
                            && !JsonUtils.bool(item.get("blocked"))
                            && JsonUtils.bool(item.get("sensitive")))
                .count()
            : 0L;
    String revision =
        JsonUtils.sha(
            JsonUtils.write(
                JsonUtils.sorted(
                    JsonUtils.obj(
                        "system", system, "effect", effect, "grants", grants, "items", items))));
    return JsonUtils.obj(
        "system",
        system,
        "effect",
        effect,
        "revision",
        revision,
        "items",
        items,
        "changed",
        changed,
        "sensitive_count",
        sensitive,
        "blocked_count",
        items.stream().filter(item -> JsonUtils.bool(item.get("blocked"))).count(),
        "noop_count",
        items.stream().filter(item -> JsonUtils.bool(item.get("noop"))).count());
  }

  /**
   * 在同一事务中重新核对预览修订摘要并提交批量授权变更。
   *
   * @param body 包含 preview 参数、revision、skip_blocked 与 confirm_sensitive 的请求体
   * @param actor 操作人标识
   * @return 实际变更与跳过计数
   * @throws GatewayException 规则并发变化时抛出 409，缺少冲突或敏感确认时抛出 422
   */
  @Transactional(rollbackFor = Throwable.class)
  public Map<String, Object> apply(Map<String, Object> body, String actor) {
    // 复用同一事务下的系统行锁重算计划，避免并发修改造成提交结果漂移。
    var plan = preview(body);
    if (!Objects.equals(plan.get("revision"), body.get("revision"))) {
      throw new GatewayException(409, "conflict", "授权规则已变化，请重新预览后保存", false);
    }
    if (((Number) plan.get("blocked_count")).longValue() > 0L
        && !JsonUtils.bool(body.get("skip_blocked"))) {
      throw GatewayException.invalid("存在冲突，须先处理或明确选择跳过冲突项");
    }
    if (((Number) plan.get("sensitive_count")).longValue() > 0L
        && !JsonUtils.bool(body.get("confirm_sensitive"))) {
      throw GatewayException.invalid("批量授权包含敏感操作，需要统一确认");
    }
    for (Object item : JsonUtils.list(plan.get("items"))) {
      var row = JsonUtils.map(item);
      if (JsonUtils.bool(row.get("noop")) || JsonUtils.bool(row.get("blocked"))) {
        continue;
      }
      authorization.toggle(
          JsonUtils.str(plan, "system"),
          JsonUtils.str(row, "operation"),
          "allow".equals(JsonUtils.str(plan, "effect")),
          true,
          actor);
    }
    store.audit(
        actor,
        "grant_batch",
        JsonUtils.str(plan, "system"),
        JsonUtils.obj(
            "effect",
            plan.get("effect"),
            "changed",
            plan.get("changed"),
            "skipped",
            plan.get("blocked_count"),
            "revision",
            plan.get("revision")));
    return JsonUtils.obj(
        "ok", true, "changed", plan.get("changed"), "skipped", plan.get("blocked_count"));
  }

  private Map<String, Object> simulateOperation(
      OperationDefinition operation,
      List<Map<String, Object>> grants,
      String effect,
      boolean targetAllow) {
    var before = authorization.decision(operation, grants);
    var direct =
        grants.stream()
            .filter(grant -> operation.key().equals(grant.get("operation_pattern")))
            .findFirst();
    var replacement = direct.map(LinkedHashMap::new).orElseGet(LinkedHashMap::new);
    replacement.putAll(JsonUtils.obj("operation_pattern", operation.key(), "effect", effect));
    var simulated =
        new ArrayList<>(
            grants.stream()
                .filter(grant -> !operation.key().equals(grant.get("operation_pattern")))
                .toList());
    simulated.add(replacement);
    var after = authorization.decision(operation, simulated);
    boolean noop = JsonUtils.bool(before.get("allowed")) == targetAllow;
    boolean blocked = !noop && JsonUtils.bool(after.get("allowed")) != targetAllow;
    var blockers =
        blocked
            ? JsonUtils.list(after.get("rules")).stream()
                .filter(rule -> JsonUtils.map(rule).get("id") != null)
                .filter(rule -> !targetAllow || "deny".equals(JsonUtils.map(rule).get("effect")))
                .toList()
            : List.of();
    String reason =
        noop
            ? "当前已是目标状态，无需修改"
            : blocked ? "保留现有期限和其他规则后仍无法生效；请先处理冲突或过期规则" : "将保存精确规则，保留原配额、期限和备注";
    if (blocked && replacement.get("expires_at") != null && blockers.isEmpty()) {
      blockers =
          List.of(
              JsonUtils.obj(
                  "id",
                  replacement.get("id"),
                  "operation_pattern",
                  operation.key(),
                  "effect",
                  effect));
    }
    return JsonUtils.obj(
        "operation",
        operation.key(),
        "summary",
        operation.summary(),
        "sensitive",
        operation.sensitive(),
        "before",
        before.get("allowed"),
        "after",
        noop ? before.get("allowed") : after.get("allowed"),
        "noop",
        noop,
        "blocked",
        blocked,
        "reason",
        reason,
        "blocking_rules",
        blockers,
        "quota",
        replacement.get("quota"),
        "expires_at",
        replacement.get("expires_at"));
  }
}
