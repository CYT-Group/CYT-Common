package group.cyt.common.module.custom.controller;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayCache;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.custom.service.ApiPublicationService;
import group.cyt.common.module.custom.service.ConfigurationService;
import group.cyt.common.module.custom.service.ConfigurationService.Kind;
import group.cyt.common.module.gateway.service.GatewayExecutor;
import group.cyt.common.module.registry.service.OperationRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 自定义模块与 HTTP 接口管理控制器。
 *
 * 提供后台模块连接与自定义接口的增删改查、排序、预检发布及在线调试入口。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@RestController
@RequestMapping("/admin/api")
public class CustomApiController {
  private final ConfigurationService config;
  private final GatewayStore store;
  private final OperationRegistry registry;
  private final GatewayExecutor executor;
  private final ApiPublicationService publication;
  private final GatewayCache cache;

  /**
   * 构造控制器（禁用配置缓存，供独立单元测试使用）。
   *
   * @param config 通用配置服务
   * @param store JDBC 持久化仓库
   * @param registry 操作目录注册表
   * @param executor 网关执行管道
   * @param publication 接口发布服务
   */
  public CustomApiController(
      ConfigurationService config,
      GatewayStore store,
      OperationRegistry registry,
      GatewayExecutor executor,
      ApiPublicationService publication) {
    this(config, store, registry, executor, publication, GatewayCache.disabled());
  }

  /**
   * Spring 注入构造函数，排序变更时主动失效自定义接口缓存。
   *
   * @param config 通用配置服务
   * @param store JDBC 持久化仓库
   * @param registry 操作目录注册表
   * @param executor 网关执行管道
   * @param publication 接口发布服务
   * @param cache 网关短期配置缓存
   */
  @Autowired
  public CustomApiController(
      ConfigurationService config,
      GatewayStore store,
      OperationRegistry registry,
      GatewayExecutor executor,
      ApiPublicationService publication,
      GatewayCache cache) {
    this.config = config;
    this.store = store;
    this.registry = registry;
    this.executor = executor;
    this.publication = publication;
    this.cache = cache == null ? GatewayCache.disabled() : cache;
  }

  /**
   * 查询全部自定义模块并批量汇总每个模块下的接口数量。
   *
   * @return 模块列表响应
   */
  @GetMapping("/modules")
  public Object modules() {
    var rows = config.list(Kind.MODULE);
    // 批量按 module_key 统计接口数，避免逐模块循环查询（N+1）。
    Map<String, Long> countByModule = new HashMap<>();
    for (var item :
        store.rows(
            "SELECT module_key, COUNT(*) AS n FROM gateway_custom_api WHERE module_key<>'' GROUP BY module_key")) {
      countByModule.put(JsonUtils.str(item, "module_key"), ((Number) item.get("n")).longValue());
    }
    rows.forEach(
        moduleRow ->
            moduleRow.put(
                "operation_count",
                countByModule.getOrDefault(JsonUtils.str(moduleRow, "key"), 0L)));
    return JsonUtils.obj("items", rows);
  }

  /**
   * 查询全部自定义接口定义。
   *
   * @return 自定义接口列表响应
   */
  @GetMapping("/custom-apis")
  public Object apis() {
    return JsonUtils.obj("items", config.list(Kind.API));
  }

  /**
   * 新建自定义模块配置。
   *
   * @param body 模块配置请求体
   * @param req HTTP 请求
   * @return 包含新建主键的响应
   */
  @PostMapping("/modules")
  public Object createModule(@RequestBody Map<String, Object> body, HttpServletRequest req) {
    return save(Kind.MODULE, null, body, req);
  }

  /**
   * 更新自定义模块配置。
   *
   * @param id 模块主键
   * @param body 模块配置请求体
   * @param req HTTP 请求
   * @return 更新结果响应
   */
  @PutMapping("/modules/{id}")
  public Object updateModule(
      @PathVariable long id, @RequestBody Map<String, Object> body, HttpServletRequest req) {
    return save(Kind.MODULE, id, body, req);
  }

  /**
   * 删除自定义模块配置。
   *
   * @param id 模块主键
   * @param req HTTP 请求
   * @return 删除结果响应
   */
  @DeleteMapping("/modules/{id}")
  public Object deleteModule(@PathVariable long id, HttpServletRequest req) {
    return delete(Kind.MODULE, id, req);
  }

  /**
   * 新建自定义接口配置。
   *
   * @param body 接口配置请求体
   * @param req HTTP 请求
   * @return 包含新建主键的响应
   */
  @PostMapping("/custom-apis")
  public Object createApi(@RequestBody Map<String, Object> body, HttpServletRequest req) {
    return save(Kind.API, null, body, req);
  }

  /**
   * 更新自定义接口配置。
   *
   * @param id 接口主键
   * @param body 接口配置请求体
   * @param req HTTP 请求
   * @return 更新结果响应
   */
  @PutMapping("/custom-apis/{id}")
  public Object updateApi(
      @PathVariable long id, @RequestBody Map<String, Object> body, HttpServletRequest req) {
    return save(Kind.API, id, body, req);
  }

  /**
   * 删除自定义接口配置。
   *
   * @param id 接口主键
   * @param req HTTP 请求
   * @return 删除结果响应
   */
  @DeleteMapping("/custom-apis/{id}")
  public Object deleteApi(@PathVariable long id, HttpServletRequest req) {
    return delete(Kind.API, id, req);
  }

  /**
   * 执行内部服务接口发布前预检。
   *
   * @param id 接口主键
   * @return 预检结果
   */
  @GetMapping("/custom-apis/{id}/preflight")
  public Object preflight(@PathVariable long id) {
    return publication.preflight(id);
  }

  /**
   * 启用或停用内部服务接口。
   *
   * @param id 接口主键
   * @param body 包含布尔字段 enabled 的请求体
   * @param req HTTP 请求
   * @return 发布状态响应
   */
  @PostMapping("/custom-apis/{id}/publication")
  public Object publication(
      @PathVariable long id, @RequestBody Map<String, Object> body, HttpServletRequest req) {
    if (!(body.get("enabled") instanceof Boolean enabled)) {
      throw GatewayException.invalid("请指定布尔值 enabled");
    }
    return publication.publish(id, enabled, AuthenticationService.actor(req));
  }

  /**
   * 通过统一网关执行管道在线调试指定自定义接口。
   *
   * @param id 接口主键
   * @param body 包含 system 与 params 的调试请求体
   * @param request HTTP 请求
   * @return 调试调用响应
   */
  @PostMapping("/custom-apis/{id}/test")
  public Object test(
      @PathVariable long id, @RequestBody Map<String, Object> body, HttpServletRequest request) {
    var row = config.get(Kind.API, id);
    var operation = registry.get(JsonUtils.str(row, "key"));
    String system = JsonUtils.str(body, "system");
    if (system.isBlank()) {
      system = "portal";
    }
    return executor.execute(
        system,
        operation.key(),
        JsonUtils.map(body.get("params")),
        request.getHeader("Idempotency-Key"),
        request.getHeader("X-Trace-Id"));
  }

  /**
   * 返回模块鉴权配置检查提示。
   *
   * @param id 模块主键
   * @return 模块鉴权类型与说明
   */
  @PostMapping("/modules/{id}/test-auth")
  public Object testAuth(@PathVariable long id) {
    var module = config.get(Kind.MODULE, id);
    return JsonUtils.obj(
        "ok",
        true,
        "verified",
        false,
        "auth_type",
        module.get("auth_type"),
        "note",
        "配置已加载；请使用模块下接口的调试功能验证真实鉴权。");
  }

  /**
   * 批量更新自定义接口的展示顺序，并失效自定义接口缓存。
   *
   * @param body 包含有序接口 ID 列表 items 的请求体
   * @param req HTTP 请求
   * @return 操作结果响应
   */
  @PostMapping("/custom-apis/order")
  public Object order(@RequestBody Map<String, Object> body, HttpServletRequest req) {
    store.atomic(
        () -> {
          int order = 0;
          for (Object id : JsonUtils.list(body.get("items"))) {
            store.update("UPDATE gateway_custom_api SET sort_order=? WHERE id=?", order++, id);
          }
          cache.invalidateCustomApis();
          store.audit(
              AuthenticationService.actor(req), "custom_api_order", "custom_apis", Map.of());
          return null;
        });
    return JsonUtils.obj("ok", true);
  }

  private Object save(Kind kind, Long id, Map<String, Object> body, HttpServletRequest req) {
    return JsonUtils.obj(
        "ok", true, "id", config.save(kind, id, body, AuthenticationService.actor(req)));
  }

  private Object delete(Kind kind, long id, HttpServletRequest req) {
    config.delete(kind, id, AuthenticationService.actor(req));
    return JsonUtils.obj("ok", true);
  }
}
