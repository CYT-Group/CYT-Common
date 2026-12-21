package group.cyt.common.module.gateway.controller;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.BinaryUpload;
import group.cyt.common.core.http.BinaryUploadFilter;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.portal.PortalDirectoryAdapter;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.gateway.service.GatewayExecutor;
import group.cyt.common.module.registry.service.OperationRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class IntegrationController {
  private final AuthenticationService authentication;
  private final GatewayExecutor executor;
  private final OperationRegistry registry;
  private final GatewaySettings settings;

  public IntegrationController(
      AuthenticationService authentication,
      GatewayExecutor executor,
      OperationRegistry registry,
      GatewaySettings settings) {
    this.authentication = authentication;
    this.executor = executor;
    this.registry = registry;
    this.settings = settings;
  }

  @PutMapping("/integrations/nas/objects/upload")
  public Object upload(HttpServletRequest request) {
    String system = authentication.system(request);
    var query = new LinkedHashMap<String, Object>();
    String raw = request.getQueryString();
    if (raw != null && raw.length() > 8192) throw GatewayException.invalid("上传 query 过长");
    if (raw != null && !raw.isBlank()) {
      try {
        for (String part : raw.split("&")) {
          String[] pair = part.split("=", 2);
          String name =
              java.net.URLDecoder.decode(pair[0], java.nio.charset.StandardCharsets.UTF_8);
          String value =
              pair.length == 1
                  ? ""
                  : java.net.URLDecoder.decode(pair[1], java.nio.charset.StandardCharsets.UTF_8);
          if (query.putIfAbsent(name, value) != null)
            throw GatewayException.invalid("上传 query 不允许重复参数");
        }
      } catch (IllegalArgumentException e) {
        throw GatewayException.invalid("上传 query 编码无效");
      }
    }
    String contentType =
        request.getAttribute(BinaryUploadFilter.ORIGINAL_TYPE) instanceof String original
            ? original
            : request.getContentType();
    return executor.executeUpload(
        system,
        query,
        new BinaryUpload(
            request::getInputStream,
            request.getHeader("Content-Length"),
            request.getHeader("Transfer-Encoding"),
            contentType,
            settings),
        request.getHeader("X-Trace-Id"));
  }

  @PostMapping("/integrations/nas/shares/download")
  public void downloadShare(@RequestBody Map<String, Object> params, HttpServletRequest request,
      HttpServletResponse response) throws IOException {
    try {
      executor.executeShareDownload(authentication.system(request), params, request.getHeader("X-Trace-Id"), response);
    } catch (GatewayException e) {
      if (response.isCommitted()) throw new IOException("群晖文件传输中断", e);
      response.resetBuffer();
      response.setHeader("Content-Disposition", null);
      response.setHeader("Content-Length", null);
      response.setContentType(null);
      throw e;
    }
  }

  @PostMapping("/integrations/{platform}/{resource}/{action}")
  public Object invoke(
      @PathVariable String platform,
      @PathVariable String resource,
      @PathVariable String action,
      @RequestBody Map<String, Object> params,
      HttpServletRequest request) {
    String key =
        platform.replace('-', '_')
            + "."
            + resource.replace('-', '_')
            + "."
            + action.replace('-', '_');
    requireDirectoryCredential(request, List.of(key));
    return executor.execute(
        authentication.system(request),
        key,
        params,
        request.getHeader("Idempotency-Key"),
        request.getHeader("X-Trace-Id"));
  }

  @PostMapping("/integrations/batch")
  public Object batch(@RequestBody Map<String, Object> body, HttpServletRequest request) {
    if (!body.keySet().stream().allMatch(Set.of("calls", "stop_on_error")::contains))
      throw GatewayException.invalid("批量请求包含未知字段");
    var calls = JsonUtils.list(body.get("calls")).stream().map(JsonUtils::map).toList();
    requireDirectoryCredential(request, calls.stream().map(call -> JsonUtils.str(call, "operation")).toList());
    return executor.batch(
        authentication.system(request),
        calls,
        JsonUtils.bool(body.get("stop_on_error")));
  }

  private void requireDirectoryCredential(HttpServletRequest request, List<String> operations) {
    if (!settings.dev()) return;
    String devIdentity = request.getHeader("X-System-Id");
    if (devIdentity == null || devIdentity.isBlank()) return;
    String system = devIdentity.trim().toLowerCase(Locale.ROOT);
    if (operations.stream().anyMatch(key -> key.equals(PortalDirectoryAdapter.DEPARTMENT_LEADERS)
        || PortalDirectoryAdapter.financeDirectory(system, key)
        || ("marketing".equals(system) && "wecom.directory.list".equals(key))))
      throw GatewayException.unauth("企微通讯录查询需要网关服务凭据");
  }

  @GetMapping("/admin/api/simulate/readiness")
  public Object simulationReadiness(@RequestParam String operation,
      @RequestParam(name = "portal_snapshot", defaultValue = "false") boolean portalSnapshot) {
    return executor.simulationReadiness(operation, portalSnapshot);
  }

  @PostMapping("/admin/api/simulate")
  public Object simulate(@RequestBody Map<String, Object> body) {
    return executor.execute(
        JsonUtils.str(body, "system"),
        JsonUtils.str(body, "operation"),
        JsonUtils.map(body.get("params")),
        JsonUtils.str(body, "idempotency_key"),
        null);
  }
}
