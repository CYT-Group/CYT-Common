package group.cyt.common;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.exception.GlobalExceptionHandler;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.module.adapter.AdapterDispatcher;
import group.cyt.common.module.adapter.wecom.WecomAdapter;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.gateway.controller.DirectoryRefreshController;
import group.cyt.common.module.gateway.service.GatewayExecutor;
import group.cyt.common.module.grant.service.AuthorizationService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class DirectoryRefreshControllerTest {
  @Test
  void requiresARefreshTokenForTheAuthenticatedSystemAndAlwaysUsesLiveParams() throws Exception {
    var settings = mock(GatewaySettings.class);
    var auth = mock(AuthenticationService.class);
    var credentials = mock(CredentialService.class);
    var executor = mock(GatewayExecutor.class);
    when(auth.system(any())).thenReturn("oa", "cs", "oa");
    when(credentials.raw("PORTAL_DIRECTORY_REFRESH_TOKEN_OA")).thenReturn("refresh-oa");
    when(credentials.raw("PORTAL_DIRECTORY_REFRESH_TOKEN_CS")).thenReturn("");
    var refreshParams = Map.<String, Object>of("include_department_leaders", true);
    when(executor.execute("oa", "wecom.directory.list", refreshParams, null, "sync-test"))
        .thenReturn(Map.of("ok", true));
    var mvc = MockMvcBuilders.standaloneSetup(
            new DirectoryRefreshController(settings, auth, credentials, executor,
                mock(AuthorizationService.class), mock(OperationRegistry.class),
                mock(AdapterDispatcher.class), mock(WecomAdapter.class)))
        .setControllerAdvice(new GlobalExceptionHandler()).build();
    String path = "/integrations/internal/wecom/directory-refresh";

    mvc.perform(post(path)).andExpect(status().isUnauthorized());
    mvc.perform(post(path).header("X-Cyt-Directory-Refresh-Token", "refresh-oa"))
        .andExpect(status().isUnauthorized());
    verifyNoInteractions(executor);

    mvc.perform(post(path).header("X-Cyt-Directory-Refresh-Token", "refresh-oa")
            .header("X-Trace-Id", "sync-test").contentType("application/json")
            .content("{\"snapshot\":{}}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true));
    verify(executor).execute("oa", "wecom.directory.list", refreshParams, null, "sync-test");
  }

  @Test
  void searchWarmupRequiresTheSearchGrantAndReportsWhetherTheSnapshotIsReady() throws Exception {
    var settings = mock(GatewaySettings.class);
    var auth = mock(AuthenticationService.class);
    var credentials = mock(CredentialService.class);
    var authorization = mock(AuthorizationService.class);
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var adapters = mock(AdapterDispatcher.class);
    var wecom = mock(WecomAdapter.class);
    var op = registry.get("wecom.directory.search_users");
    when(auth.system(any())).thenReturn("rd");
    when(credentials.raw("PORTAL_DIRECTORY_REFRESH_TOKEN_RD")).thenReturn("refresh-rd");
    when(authorization.check("rd", op)).thenThrow(GatewayException.forbidden("无搜索授权"))
        .thenReturn("10/min");
    when(wecom.refreshMemberSearchSnapshot("rd")).thenReturn(false, true);
    var mvc = MockMvcBuilders.standaloneSetup(new DirectoryRefreshController(
            settings, auth, credentials, mock(GatewayExecutor.class), authorization, registry, adapters, wecom))
        .setControllerAdvice(new GlobalExceptionHandler()).build();
    String path = "/integrations/internal/wecom/directory-search-refresh";
    mvc.perform(post(path).header("X-Cyt-Directory-Refresh-Token", "refresh-rd"))
        .andExpect(status().isForbidden());
    verifyNoInteractions(wecom);
    mvc.perform(post(path).header("X-Cyt-Directory-Refresh-Token", "refresh-rd"))
        .andExpect(status().isServiceUnavailable()).andExpect(header().string("Retry-After", "5"));
    mvc.perform(post(path).header("X-Cyt-Directory-Refresh-Token", "refresh-rd"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.ready").value(true));
  }
}
