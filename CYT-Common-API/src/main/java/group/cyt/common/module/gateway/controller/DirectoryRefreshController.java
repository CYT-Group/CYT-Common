package group.cyt.common.module.gateway.controller;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.gateway.service.GatewayExecutor;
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

  public DirectoryRefreshController(
      GatewaySettings settings,
      AuthenticationService authentication,
      CredentialService credentials,
      GatewayExecutor executor) {
    this.settings = settings;
    this.authentication = authentication;
    this.credentials = credentials;
    this.executor = executor;
  }

  @PostMapping("/integrations/internal/wecom/directory-refresh")
  public Object refresh(HttpServletRequest request) {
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
    return executor.execute(
        system, "wecom.directory.list", Map.of("include_department_leaders", true), null,
        request.getHeader("X-Trace-Id"));
  }
}
