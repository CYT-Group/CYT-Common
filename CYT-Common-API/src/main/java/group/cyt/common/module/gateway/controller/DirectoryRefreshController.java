package group.cyt.common.module.gateway.controller;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.AdapterDispatcher;
import group.cyt.common.module.adapter.wecom.WecomAdapter;
import group.cyt.common.module.adapter.wecom.WecomMemberSearchSnapshots;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.gateway.service.GatewayExecutor;
import group.cyt.common.module.grant.service.AuthorizationService;
import group.cyt.common.module.registry.service.OperationRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DirectoryRefreshController {
  private final GatewaySettings settings;
  private final AuthenticationService authentication;
  private final CredentialService credentials;
  private final GatewayExecutor executor;
  private final AuthorizationService authorization;
  private final OperationRegistry registry;
  private final AdapterDispatcher adapters;
  private final WecomAdapter wecom;

  public DirectoryRefreshController(
      GatewaySettings settings,
      AuthenticationService authentication,
      CredentialService credentials,
      GatewayExecutor executor,
      AuthorizationService authorization,
      OperationRegistry registry,
      AdapterDispatcher adapters,
      WecomAdapter wecom) {
    this.settings = settings;
    this.authentication = authentication;
    this.credentials = credentials;
    this.executor = executor;
    this.authorization = authorization;
    this.registry = registry;
    this.adapters = adapters;
    this.wecom = wecom;
  }

  @PostMapping("/integrations/internal/wecom/directory-refresh")
  public Object refresh(HttpServletRequest request) {
    String system = refreshSystem(request);
    return executor.execute(
        system, "wecom.directory.list", Map.of("include_department_leaders", true), null, request.getHeader("X-Trace-Id"));
  }

  @PostMapping("/integrations/internal/wecom/directory-search-refresh")
  public Object refreshSearch(HttpServletRequest request) {
    String system = refreshSystem(request);
    var op = registry.get(WecomMemberSearchSnapshots.OPERATION);
    authorization.check(system, op);
    if (adapters.mock(op)) throw GatewayException.config("搜索快照需要连接真实企微通讯录");
    if (!wecom.refreshMemberSearchSnapshot(system)) {
      var error = new GatewayException(
          503, "directory_warming", "企微通讯录正在同步，请稍后重试", true);
      error.retryAfter = 5;
      throw error;
    }
    return JsonUtils.obj("ok", true, "data", Map.of("ready", true));
  }

  private String refreshSystem(HttpServletRequest request) {
    String devIdentity = request.getHeader("X-System-Id");
    if (settings.dev() && devIdentity != null && !devIdentity.isBlank())
      throw GatewayException.unauth("通讯录同步需要网关凭据");
    String system = authentication.system(request);
    String supplied = request.getHeader("X-Cyt-Directory-Refresh-Token");
    if (supplied == null || supplied.isBlank())
      throw GatewayException.unauth("通讯录同步凭据缺失或无效");
    String expected =
        credentials.raw("PORTAL_DIRECTORY_REFRESH_TOKEN_" + CredentialService.accountKey(system));
    if (expected.isBlank() || !JsonUtils.equal(expected, supplied))
      throw GatewayException.unauth("通讯录同步凭据缺失或无效");
    return system;
  }
}
