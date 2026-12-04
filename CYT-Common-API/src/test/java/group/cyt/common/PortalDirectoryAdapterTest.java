package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.AdapterDispatcher;
import group.cyt.common.module.adapter.MockAdapter;
import group.cyt.common.module.adapter.PlatformAdapter;
import group.cyt.common.module.adapter.portal.PortalDirectoryAdapter;
import group.cyt.common.module.adapter.support.BusinessWorkflows;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.adapter.wecom.approval.WecomApprovalService;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.gateway.controller.IntegrationController;
import group.cyt.common.module.gateway.service.CallLogService;
import group.cyt.common.module.gateway.service.GatewayExecutor;
import group.cyt.common.module.grant.service.AuthorizationService;
import group.cyt.common.module.grant.service.QuotaService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class PortalDirectoryAdapterTest {
  private final UpstreamHttp http = mock(UpstreamHttp.class);
  private final CredentialService credentials = mock(CredentialService.class);
  private final PortalDirectoryAdapter adapter = new PortalDirectoryAdapter(mock(GatewaySettings.class), credentials, http);
  private final OperationRegistry registry = new OperationRegistry(null);

  @Test void forwardsOnlyTheAuthenticatedSystemAndPreservesBothOriginalIds() {
    init();
    var members = List.of(Map.of("userid", "Zhang_1", "name", "张三", "departments", List.of()),
        Map.of("userid", "ZHANG_2", "name", "张三", "departments", List.of()));
    var body = Map.of("code", 0, "data", Map.of(
        "users", members, "total", 2, "version", "9", "synced_at", "2026-12-01T06:30:00Z"));
    when(http.quietExchange(eq("POST"), eq("http://portal.test/api/portal/internal/wecom-directory/search"),
        anyMap(), any(), eq(5d))).thenAnswer(call -> {
          assertEquals("test-token", ((Map<?, ?>) call.getArgument(2)).get("X-Cyt-Directory-Token"));
          byte[] request = call.getArgument(3);
          assertEquals(Map.of("caller", "oa", "keyword", "张三"), JsonUtils.read(new String(request, StandardCharsets.UTF_8)));
          return new UpstreamHttp.ResponseData(200, Map.of(), JsonUtils.write(body).getBytes(StandardCharsets.UTF_8));
        });
    var op = registry.get(PortalDirectoryAdapter.OPERATION);
    var response = JsonUtils.map(adapter.invoke(op, Map.of("keyword", " 张三 ", "caller", "cs"), "oa"));
    assertEquals(members, response.get("users"));
    assertEquals(9L, response.get("version"));
    assertThrows(GatewayException.class, () -> registry.validate(op, Map.of("keyword", "张三", "caller", "cs")));
  }

  @Test void preservesScopeDenialAndNeverFallsBackToUpstreamDirectory() {
    init();
    when(http.quietExchange(eq("POST"), anyString(), anyMap(), any(), eq(5d)))
        .thenReturn(new UpstreamHttp.ResponseData(200, Map.of(), "{\"code\":403}".getBytes(StandardCharsets.UTF_8)));
    var op = registry.get(PortalDirectoryAdapter.OPERATION);
    assertEquals(403, assertThrows(GatewayException.class,
        () -> adapter.invoke(op, Map.of("keyword", "张三"), "oa")).status);
  }

  @Test void queriesDepartmentLeadersUsingOnlyTheAuthenticatedCallerAndDepartmentIds() {
    when(credentials.required("PORTAL_DIRECTORY_BASE_URL", "finance")).thenReturn("http://portal.test");
    when(credentials.required("PORTAL_DIRECTORY_QUERY_TOKEN", "finance")).thenReturn("test-token");
    var op = registry.get(PortalDirectoryAdapter.DEPARTMENT_LEADERS);
    var ids = List.of(12, 23);
    var departments = List.of(Map.of("id", 12, "name", "销售", "synced", true,
        "leaders", List.of(Map.of("userid", "Zhang_A", "name", "张三"))));
    var reply = Map.of("departments", departments, "missing_department_ids", List.of(23));
    when(http.quietExchange(eq("POST"), eq("http://portal.test/api/portal/internal/wecom-directory/department-leaders"),
        anyMap(), any(), eq(5d))).thenAnswer(call -> {
          byte[] request = call.getArgument(3);
          assertEquals(Map.of("caller", "finance", "department_ids", ids),
              JsonUtils.read(new String(request, StandardCharsets.UTF_8)));
          return new UpstreamHttp.ResponseData(200, Map.of(),
              JsonUtils.write(Map.of("code", 0, "data", reply)).getBytes(StandardCharsets.UTF_8));
        });
    assertEquals(reply, adapter.invoke(op, registry.validate(op, Map.of("department_ids", ids)), "finance"));
    assertThrows(GatewayException.class, () -> registry.validate(op, Map.of("department_ids", ids, "caller", "oa")));
    assertThrows(GatewayException.class, () -> registry.validate(op, Map.of("department_ids", List.of())));
  }

  @Test void testIdentityHeaderCannotReplaceCredentialsForDirectOrBatchLeaderQueries() {
    var settings = mock(GatewaySettings.class);
    var auth = mock(AuthenticationService.class);
    var executor = mock(GatewayExecutor.class);
    when(settings.dev()).thenReturn(true);
    var controller = new IntegrationController(auth, executor, registry, settings);
    var fake = new MockHttpServletRequest();
    fake.addHeader("X-System-Id", "finance");
    var params = Map.<String, Object>of("department_ids", List.of(12));
    assertEquals(401, assertThrows(GatewayException.class,
        () -> controller.invoke("portal", "directory", "department-leaders", params, fake)).status);
    var batch = Map.<String, Object>of("calls", List.of(Map.of(
        "operation", PortalDirectoryAdapter.DEPARTMENT_LEADERS, "params", params)));
    assertEquals(401, assertThrows(GatewayException.class, () -> controller.batch(batch, fake)).status);
    assertEquals(401, assertThrows(GatewayException.class,
        () -> controller.invoke("wecom", "directory", "list", Map.of(), fake)).status);
    var financeBatch = Map.<String, Object>of("calls", List.of(Map.of("operation", "wecom.directory.list",
        "params", Map.of("snapshot", Map.of()))));
    assertEquals(401, assertThrows(GatewayException.class, () -> controller.batch(financeBatch, fake)).status);
    verifyNoInteractions(auth, executor);
  }

  @Test void listsPositionsAndDefaultsUnderTheActualCallerIdentity() {
    init();
    var op = registry.get("wecom.directory.list");
    var params = registry.validate(op, Map.of("snapshot", Map.of("department_id", 12, "version", 17)));
    var members = List.of(Map.of("userid", "LeeMixedCase", "name", "李一", "departments", List.of(),
        "is_department_leader", true, "leader_department_ids", List.of(12)));
    var page = Map.of("users", members, "total", 1, "page", 1, "page_size", 50, "has_more", false,
        "departments", List.of(Map.of("id", 12, "name", "销售")), "version", "17", "synced_at", "2026-12-01T06:30:00Z");
    when(http.quietExchange(eq("POST"), eq("http://portal.test/api/portal/internal/wecom-directory/list"),
        anyMap(), any(), eq(5d))).thenAnswer(call -> {
          byte[] request = call.getArgument(3);
          assertEquals(Map.of("caller", "oa", "page", 1, "page_size", 50, "department_id", 12, "version", 17),
              JsonUtils.read(new String(request, StandardCharsets.UTF_8)));
          return new UpstreamHttp.ResponseData(200, Map.of(), JsonUtils.write(Map.of("code", 0, "data", page)).getBytes(StandardCharsets.UTF_8));
        });
    var data = JsonUtils.map(adapter.invoke(op, params, "oa"));
    assertEquals(members, data.get("users"));
    assertEquals(17L, data.get("version"));
    assertThrows(GatewayException.class, () -> registry.validate(op, Map.of("snapshot", Map.of("page_size", 201))));
    assertThrows(GatewayException.class, () -> registry.validate(op, Map.of("snapshot", Map.of("caller", "cs"))));
  }

  @Test void aChangedSnapshotRequiresRestartingAtTheFirstPage() {
    init();
    when(http.quietExchange(eq("POST"), anyString(), anyMap(), any(), eq(5d)))
        .thenReturn(new UpstreamHttp.ResponseData(200, Map.of(), "{\"code\":409}".getBytes(StandardCharsets.UTF_8)));
    var op = registry.get("wecom.directory.list");
    var error = assertThrows(GatewayException.class, () -> adapter.invoke(op, Map.of("snapshot", Map.of("page", 2, "version", 7)), "oa"));
    assertEquals(409, error.status);
    assertEquals("directory_snapshot_changed", error.type);
  }

  @Test void reportsTheActualCallerWhenOaHasNoDirectoryScope() {
    when(credentials.required("PORTAL_DIRECTORY_BASE_URL", "financial")).thenReturn("http://portal.test");
    when(credentials.required("PORTAL_DIRECTORY_QUERY_TOKEN", "financial")).thenReturn("test-token");
    when(http.quietExchange(eq("POST"), anyString(), anyMap(), any(), eq(5d)))
        .thenReturn(new UpstreamHttp.ResponseData(200, Map.of(),
            JsonUtils.write(Map.of("code", 403, "msg", "当前系统未配置通讯录可见范围"))
                .getBytes(StandardCharsets.UTF_8)));
    var error = assertThrows(GatewayException.class, () -> adapter.invoke(
        registry.get("wecom.directory.list"), Map.of("snapshot", Map.of()), "financial"));
    assertEquals(403, error.status);
    assertEquals("调用方 financial 未配置 OA 通讯录可见范围", error.getMessage());
  }

  @Test void readinessUsesSnapshotCredentialsEvenWhenLiveWecomCallsAreMocked() {
    var operation = registry.get("wecom.directory.list");
    var settings = mock(GatewaySettings.class);
    when(settings.mock()).thenReturn(true);
    var live = mock(PlatformAdapter.class);
    when(live.supports("wecom")).thenReturn(true);
    var dispatcher = new AdapterDispatcher(List.of(adapter, live), new MockAdapter(), settings,
        registry, mock(WecomApprovalService.class), mock(BusinessWorkflows.class));
    var store = mock(GatewayStore.class);
    when(store.rows("SELECT key FROM gateway_system WHERE enabled=true ORDER BY id"))
        .thenReturn(List.of(Map.of("key", "finance"), Map.of("key", "financial")));
    var auth = mock(AuthorizationService.class);
    when(auth.allowed("finance", operation)).thenReturn(true);
    when(auth.allowed("financial", operation)).thenReturn(true);
    for (String caller : List.of("finance", "financial")) {
      when(credentials.required("PORTAL_DIRECTORY_BASE_URL", caller)).thenReturn("http://portal.test");
    }
    when(credentials.required("PORTAL_DIRECTORY_QUERY_TOKEN", "finance")).thenReturn("test-token");
    when(credentials.required("PORTAL_DIRECTORY_QUERY_TOKEN", "financial"))
        .thenThrow(GatewayException.config("缺少门户通讯录查询凭据"));
    var executor = new GatewayExecutor(registry, auth, mock(QuotaService.class), dispatcher, store,
        mock(CallLogService.class), mock(TestWritePolicy.class));
    try {
      var defaultMode = JsonUtils.map(executor.simulationReadiness(operation.key(), false));
      assertEquals(List.of("finance"), defaultMode.get("snapshot_callers"));
      assertEquals(Map.of(), defaultMode.get("blockers"));
      var explicitSnapshot = JsonUtils.map(executor.simulationReadiness(operation.key(), true));
      assertEquals(List.of("finance", "financial"), explicitSnapshot.get("snapshot_callers"));
      assertEquals(Map.of("financial", "缺少门户通讯录查询凭据"), explicitSnapshot.get("blockers"));
      verifyNoInteractions(http);
      verify(live, never()).checkSimulationConfiguration(any(), anyString());
    } finally {
      executor.close();
    }
  }

  @Test void onlyExplicitSnapshotSelectionUsesThePortalAdapter() {
    var op = registry.get("wecom.directory.list");
    var portal = mock(PlatformAdapter.class);
    var live = mock(PlatformAdapter.class);
    when(portal.supports("portal")).thenReturn(true);
    when(live.supports("wecom")).thenReturn(true);
    var settings = mock(GatewaySettings.class);
    var dispatcher = new AdapterDispatcher(List.of(portal, live), new MockAdapter(), settings,
        registry, mock(WecomApprovalService.class), mock(BusinessWorkflows.class));
    assertThrows(GatewayException.class, () -> registry.validate(op,
        Map.of("snapshot", Map.of(), "department_id", 1)));
    var liveParams = registry.validate(op, Map.of());
    assertEquals(1, liveParams.get("department_id"));
    dispatcher.invoke(op, liveParams, "oa");
    verify(live).invoke(op, liveParams, "oa");
    var snapshotParams = registry.validate(op, Map.of("snapshot", Map.of()));
    when(settings.mock()).thenReturn(true);
    dispatcher.invoke(op, snapshotParams, "oa");
    assertFalse(dispatcher.mock(op, snapshotParams));
    verify(portal).invoke(op, snapshotParams, "oa");
  }

  private void init() {
    when(credentials.required("PORTAL_DIRECTORY_BASE_URL", "oa")).thenReturn("http://portal.test");
    when(credentials.required("PORTAL_DIRECTORY_QUERY_TOKEN", "oa")).thenReturn("test-token");
  }
}
