package group.cyt.common.module.custom.service;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayCache;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.grant.service.AuthorizationService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 内部服务接口发布预检与启停服务。
 *
 * 在启用内部服务接口前核验提供方模块、当前环境地址、上游凭据和已授权调用方，确保缺配接口不会带病上线。
 *
 * @author linjiapeng
 * @date 2026-11-26 13:35:26
 */
@Service
public class ApiPublicationService {
  private final GatewayStore store;
  private final OperationRegistry registry;
  private final AuthorizationService authorization;
  private final CredentialService credentials;
  private final GatewaySettings settings;
  private final GatewayCache cache;

  /**
   * 构造接口发布服务（禁用配置缓存，供独立单元测试使用）。
   *
   * @param store JDBC 持久化仓库
   * @param registry 操作目录注册表
   * @param authorization 授权服务
   * @param credentials 凭据服务
   * @param settings 网关配置
   */
  public ApiPublicationService(
      GatewayStore store,
      OperationRegistry registry,
      AuthorizationService authorization,
      CredentialService credentials,
      GatewaySettings settings) {
    this(store, registry, authorization, credentials, settings, GatewayCache.disabled());
  }

  /**
   * Spring 注入构造函数，发布状态变更时主动失效自定义接口缓存。
   *
   * @param store JDBC 持久化仓库
   * @param registry 操作目录注册表
   * @param authorization 授权服务
   * @param credentials 凭据服务
   * @param settings 网关配置
   * @param cache 网关短期配置缓存
   */
  @Autowired
  public ApiPublicationService(
      GatewayStore store,
      OperationRegistry registry,
      AuthorizationService authorization,
      CredentialService credentials,
      GatewaySettings settings,
      GatewayCache cache) {
    this.store = store;
    this.registry = registry;
    this.authorization = authorization;
    this.credentials = credentials;
    this.settings = settings;
    this.cache = cache == null ? GatewayCache.disabled() : cache;
  }

  /**
   * 执行只读发布前检查，返回当前环境的地址、凭据与调用方授权状态。
   *
   * @param id 自定义接口主键
   * @return 预检报告与阻塞原因列表
   */
  public Map<String, Object> preflight(long id) {
    var api = loadApi(id, false);
    return inspect(api, loadProvider(api, false));
  }

  /**
   * 切换内部服务接口的启用状态；启用前在行锁下重跑发布预检，变更后失效接口缓存并写审计。
   *
   * @param id 自定义接口主键
   * @param enabled 目标启用状态
   * @param actor 操作人标识
   * @return 包含 ok 与最新 enabled 状态的响应
   * @throws GatewayException 启用预检未通过时抛出 422
   */
  @Transactional(rollbackFor = Throwable.class)
  public Map<String, Object> publish(long id, boolean enabled, String actor) {
    var api = loadApi(id, true);
    var provider = loadProvider(api, enabled);
    if (enabled) {
      var checks = inspect(api, provider);
      if (!JsonUtils.bool(checks.get("can_publish"))) {
        throw GatewayException.invalid("请先完成发布检查").detail(checks.get("blocking_reasons"));
      }
    }
    if (JsonUtils.bool(api.get("enabled")) != enabled) {
      store.edit(
          "gateway_custom_api",
          id,
          JsonUtils.obj("enabled", enabled, "updated_at", GatewayStore.now()));
      cache.invalidateCustomApis();
      store.audit(
          actor, "api_publication", JsonUtils.str(api, "key"), JsonUtils.obj("enabled", enabled));
    }
    return JsonUtils.obj("ok", true, "enabled", enabled);
  }

  private Map<String, Object> loadApi(long id, boolean forUpdate) {
    var api =
        store.one(
            "SELECT * FROM gateway_custom_api WHERE id=?" + (forUpdate ? " FOR UPDATE" : ""), id);
    if (api == null) {
      throw GatewayException.missing("配置不存在");
    }
    return api;
  }

  private Map<String, Object> loadProvider(Map<String, Object> api, boolean forShare) {
    var provider =
        store.one(
            "SELECT * FROM gateway_module WHERE key=? AND service_kind='internal'"
                + (forShare ? " FOR SHARE" : ""),
            JsonUtils.str(api, "module_key"));
    if (provider == null) {
      throw GatewayException.invalid("仅内部服务接口支持发布检查");
    }
    return provider;
  }

  private Map<String, Object> inspect(Map<String, Object> api, Map<String, Object> provider) {
    var operation = registry.custom(api);
    boolean production = settings.production();
    boolean scopedAddress = ConfigurationService.hasEnvironmentAddresses(provider);
    var config = ConfigurationService.customHttpConfig(api, provider, production);
    String upstreamAddress = JsonUtils.str(config, "base_url");
    String auth = JsonUtils.str(config, "auth_type", "none");
    var refs =
        switch (auth) {
          case "bearer", "basic", "header", "query" -> List.of(JsonUtils.str(config, "secret_ref"));
          case "oauth2_refresh" ->
              List.of(
                  JsonUtils.str(config, "client_id_ref"),
                  JsonUtils.str(config, "client_secret_ref"),
                  JsonUtils.str(config, "refresh_token_ref"));
          default -> List.<String>of();
        };
    var grantsBySystem =
        store.rows("SELECT * FROM gateway_grant ORDER BY system,operation_pattern").stream()
            .collect(Collectors.groupingBy(grant -> JsonUtils.str(grant, "system")));
    var callers =
        store.rows("SELECT key,display_name,enabled FROM gateway_system ORDER BY id").stream()
            .map(
                system -> {
                  String key = JsonUtils.str(system, "key");
                  var decision =
                      authorization.decision(
                          operation, grantsBySystem.getOrDefault(key, List.of()));
                  boolean active = JsonUtils.bool(system.get("enabled"));
                  return JsonUtils.obj(
                      "key",
                      key,
                      "display_name",
                      system.get("display_name"),
                      "enabled",
                      active,
                      "allowed",
                      active && JsonUtils.bool(decision.get("allowed")),
                      "reason",
                      active ? decision.get("reason") : "调用系统已停用",
                      "quota",
                      decision.get("quota"),
                      "rules",
                      decision.get("rules"));
                })
            .toList();
    var authorized =
        callers.stream()
            .filter(caller -> JsonUtils.bool(caller.get("allowed")))
            .map(caller -> JsonUtils.str(caller, "key"))
            .toList();
    boolean apiEnabled = JsonUtils.bool(api.get("enabled"));
    boolean providerEnabled = JsonUtils.bool(provider.get("enabled"));
    boolean addressConfigured = !upstreamAddress.isBlank();
    String credentialStatus = credentialStatus(config, auth, refs, authorized);

    List<Map<String, Object>> blockers = new ArrayList<>();
    if (!providerEnabled) {
      blockers.add(blocker("provider_disabled", "后端服务尚未启用"));
    }
    if (!addressConfigured) {
      blockers.add(
          blocker(
              "upstream_address_missing",
              scopedAddress
                  ? "缺少" + (production ? "正式" : "测试") + "环境后端服务地址"
                  : "缺少后端服务地址"));
    }
    switch (credentialStatus) {
      case "missing_reference" ->
          blockers.add(blocker("credential_missing_reference", "上游鉴权配置不完整"));
      case "missing_value" -> blockers.add(blocker("credential_missing_value", "未找到所需上游凭据"));
      case "unverified" -> blockers.add(blocker("credential_unverified", "当前无法核实上游凭据配置"));
      default -> {
        // 凭据完整或无需鉴权，不阻断发布。
      }
    }
    if (authorized.isEmpty()) {
      blockers.add(blocker("caller_missing", "尚无已授权的启用调用方"));
    }

    return JsonUtils.obj(
        "operation_key",
        operation.key(),
        "gateway_path",
        operation.path(),
        "api_enabled",
        apiEnabled,
        "provider_enabled",
        providerEnabled,
        "enabled",
        apiEnabled && providerEnabled,
        "upstream_address_configured",
        addressConfigured,
        "upstream_environment",
        production ? "production" : "test",
        "upstream_base_url",
        upstreamAddress,
        "environment_specific",
        scopedAddress,
        "auth_type",
        auth,
        "credential_refs",
        refs.stream().filter(ref -> ref.matches("CUSTOM_[A-Z0-9_]{1,57}")).distinct().toList(),
        "credential_status",
        credentialStatus,
        "callers",
        callers,
        "authorized_count",
        authorized.size(),
        "can_publish",
        blockers.isEmpty(),
        "blocking_reasons",
        blockers);
  }

  private String credentialStatus(
      Map<String, Object> config, String auth, List<String> refs, List<String> authorized) {
    if (refs.isEmpty()) {
      return "not_required";
    }
    if (refs.stream().anyMatch(ref -> !ref.matches("CUSTOM_[A-Z0-9_]{1,57}"))
        || ("oauth2_refresh".equals(auth) && JsonUtils.str(config, "token_url").isBlank())
        || (Set.of("header", "query").contains(auth)
            && JsonUtils.str(config, "auth_name").isBlank())) {
      return "missing_reference";
    }
    try {
      boolean found =
          authorized.isEmpty()
              ? refs.stream().allMatch(ref -> !credentials.raw(ref).isBlank())
              : authorized.stream()
                  .allMatch(
                      system ->
                          refs.stream()
                              .allMatch(ref -> !credentials.resolve(ref, system).isBlank()));
      return found ? "configured" : "missing_value";
    } catch (GatewayException error) {
      return "unverified";
    }
  }

  private static Map<String, Object> blocker(String code, String message) {
    return JsonUtils.obj("code", code, "message", message);
  }
}
