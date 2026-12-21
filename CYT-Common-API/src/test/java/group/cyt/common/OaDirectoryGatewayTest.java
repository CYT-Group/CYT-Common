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
import group.cyt.common.module.adapter.portal.PortalDirectoryAdapter;
import group.cyt.common.module.adapter.support.BusinessWorkflows;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.adapter.wecom.approval.WecomApprovalService;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.gateway.service.CallLogService;
import group.cyt.common.module.gateway.service.GatewayExecutor;
import group.cyt.common.module.grant.service.AuthorizationService;
import group.cyt.common.module.grant.service.QuotaService;
import group.cyt.common.module.registry.service.DocumentationContracts;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OaDirectoryGatewayTest {
  private static final String OA = "oa.directory.list";
  private static final String LIST = "wecom.directory.list";
  private static final long VERSION = 5200000000000001L;
  private static final String GRANTS = "SELECT * FROM gateway_grant WHERE system=?";
  private final GatewayStore store = mock(GatewayStore.class);
  private final OperationRegistry registry = new OperationRegistry(store);
  private final QuotaService quota = mock(QuotaService.class);
  private final UpstreamHttp http = mock(UpstreamHttp.class);
  private final CallLogService logs = new CallLogService(store);
  private GatewayExecutor gateway;

  @BeforeEach void setup() {
    var settings = mock(GatewaySettings.class);
    when(settings.mock()).thenReturn(true);
    var secrets = mock(CredentialService.class);
    when(secrets.required("PORTAL_DIRECTORY_BASE_URL", "rd")).thenReturn("https://oa.test");
    when(secrets.required("PORTAL_DIRECTORY_QUERY_TOKEN", "rd")).thenReturn("query-test");
    var adapter = new PortalDirectoryAdapter(settings, secrets, http);
    var dispatcher = new AdapterDispatcher(List.of(adapter), new MockAdapter(), settings, registry,
        mock(WecomApprovalService.class), mock(BusinessWorkflows.class));
    gateway = new GatewayExecutor(registry, new AuthorizationService(store, registry), quota,
        dispatcher, store, logs, mock(TestWritePolicy.class));
    when(store.one("SELECT enabled FROM gateway_system WHERE key=?", "rd")).thenReturn(Map.of("enabled", true));
  }

  @AfterEach void close() {
    gateway.close();
    logs.close();
  }

  private static Map<String, Object> allow(String operation) {
    return Map.of("effect", "allow", "operation_pattern", operation);
  }

  @Test void internalOperationHasItsOwnReadOnlyContractAndStrictGrant() {
    var op = registry.get(OA);
    var docs = new DocumentationContracts(store, registry);
    assertTrue(op.sensitive() && op.readOnly());
    assertEquals("/integrations/oa/directory/list", op.path());
    assertEquals("internal", docs.direction(op));
    assertEquals(List.of(op), docs.filter(List.of(op, registry.get(LIST)), "internal"));
    assertEquals(List.of(registry.get(LIST)), docs.filter(List.of(op, registry.get(LIST)), "third_party"));
    var fields = JsonUtils.tree(docs.response(op)).at("/properties/users/items/properties");
    assertTrue(fields.has("directManager") && fields.has("directReports"));
    assertTrue(fields.at("/departments/items/properties").has("leader"));
    assertThrows(GatewayException.class, () -> registry.validate(op, Map.of("caller", "oa")));
    assertThrows(GatewayException.class, () -> registry.validate(op, Map.of("pageSize", 201)));
    assertThrows(GatewayException.class, () -> registry.validate(registry.get(LIST),
        Map.of("snapshot", Map.of("include_organization", "true"))));
  }

  @Test void wildcardAndExistingWecomGrantsCannotRevealOrganization() {
    when(store.rows(GRANTS, "rd")).thenReturn(List.of(allow("oa.*"), allow(LIST)));
    assertEquals(403, assertThrows(GatewayException.class,
        () -> gateway.execute("rd", OA, Map.of(), null, "oa-no-grant")).status);
    assertEquals(403, assertThrows(GatewayException.class, () -> gateway.execute("rd", LIST,
        Map.of("snapshot", Map.of("include_organization", true)), null, "old-no-grant")).status);
    verifyNoInteractions(http);
  }

  @Test void bothEntrypointsUseTheSameCallerRelationsAndQuotaWithoutLoggingPeople() {
    when(store.rows(GRANTS, "rd")).thenReturn(List.of(allow(OA), allow(LIST)));
    var response = """
        {"code":0,"data":{"page":1,"page_size":1,"has_more":true,"total":2,
          "version":"5200000000000001","synced_at":"2026-12-14T01:00:00Z","organization_included":true,
          "departments":[{"id":12,"name":"销售","leader":{"userid":"Lead_B","name":"乙"}}],
          "users":[{"userid":"Mixed_A","name":"甲","mobile":"private",
            "departments":[{"id":12,"name":"销售","leader":{"userid":"Lead_B","name":"乙"}}],
            "direct_manager":{"userid":"Boss_C","name":"丙","salary":"private"},
            "direct_reports":[{"userid":"Report_D","name":"丁"}]}]}}
        """;
    when(http.quietExchange(eq("POST"), eq("https://oa.test/api/portal/internal/wecom-directory/list"),
        anyMap(), any(), eq(5d))).thenAnswer(call -> {
          byte[] body = call.getArgument(3);
          assertEquals(Map.of("caller", "rd", "page", 1, "page_size", 1, "department_id", 12,
              "include_organization", true, "version", VERSION), JsonUtils.read(new String(body, StandardCharsets.UTF_8)));
          return new UpstreamHttp.ResponseData(200, Map.of(), response.getBytes(StandardCharsets.UTF_8));
        });
    var result = gateway.execute("rd", OA, Map.of("pageSize", 1, "departmentId", 12, "version", VERSION), null, "new");
    assertEquals(false, JsonUtils.at(result, "meta.mock"));
    assertEquals(VERSION, JsonUtils.at(result, "data.version"));
    assertEquals("Mixed_A", JsonUtils.at(result, "data.users.0.userId"));
    assertEquals("Boss_C", JsonUtils.at(result, "data.users.0.directManager.userId"));
    assertEquals("Report_D", JsonUtils.at(result, "data.users.0.directReports.0.userId"));
    assertEquals("Lead_B", JsonUtils.at(result, "data.departments.0.leader.userId"));
    assertFalse(result.toString().contains("private"));
    var compatible = gateway.execute("rd", LIST, Map.of("snapshot", Map.of("page_size", 1,
        "department_id", 12, "version", VERSION, "include_organization", true)), null, "compat");
    assertEquals("Boss_C", JsonUtils.at(compatible, "data.users.0.direct_manager.userid"));
    assertEquals("Report_D", JsonUtils.at(compatible, "data.users.0.direct_reports.0.userid"));
    assertEquals("Lead_B", JsonUtils.at(compatible, "data.users.0.departments.0.leader.userid"));
    assertFalse(compatible.toString().contains("private"));
    verify(quota, times(2)).consume("rd:" + OA, "60/min");
    logs.flush();
    verify(store, times(2)).insert(eq("gateway_call_log"), argThat(row ->
        "".equals(row.get("request_summary")) && "".equals(row.get("response_summary"))));
  }

  @Test void exposesSourceStatusHierarchyAndExplicitManagerNullInBothConventions() {
    when(store.rows(GRANTS, "rd")).thenReturn(List.of(allow(OA), allow(LIST)));
    var body = """
        {"code":0,"data":{"page":1,"page_size":50,"has_more":false,"total":1,"version":7,
          "synced_at":"2026-12-14T01:00:00Z","organization_included":true,
          "departments":[{"id":1,"name":"公司","parent_id":0},{"id":6,"name":"市场部","parent_id":1}],
          "users":[{"userid":"A","name":"甲","status":1,"active":true,
            "departments":[{"id":6,"name":"市场部","parent_id":1}],"direct_reports":[]}]}}
        """;
    when(http.quietExchange(eq("POST"), anyString(), anyMap(), any(), eq(5d)))
        .thenReturn(new UpstreamHttp.ResponseData(200, Map.of(), body.getBytes(StandardCharsets.UTF_8)))
        .thenReturn(new UpstreamHttp.ResponseData(200, Map.of(), body.getBytes(StandardCharsets.UTF_8)))
        .thenReturn(new UpstreamHttp.ResponseData(200, Map.of(),
            body.replace("\"status\":1", "\"status\":4").getBytes(StandardCharsets.UTF_8)));
    var compat = gateway.execute("rd", LIST, Map.of("snapshot", Map.of("include_organization", true)), null, "tree");
    assertEquals(0, JsonUtils.at(compat, "data.departments.0.parent_id"));
    assertEquals(1, JsonUtils.at(compat, "data.users.0.departments.0.parent_id"));
    assertEquals(1, JsonUtils.at(compat, "data.users.0.status"));
    assertEquals(true, JsonUtils.at(compat, "data.users.0.active"));
    assertTrue(JsonUtils.write(compat).contains("\"direct_manager\":null"));
    var oa = gateway.execute("rd", OA, Map.of(), null, "tree-oa");
    assertEquals(1, JsonUtils.at(oa, "data.departments.1.parentId"));
    assertTrue(JsonUtils.write(oa).contains("\"directManager\":null"));
    assertEquals(502, assertThrows(GatewayException.class,
        () -> gateway.execute("rd", OA, Map.of(), null, "bad-status")).status);
  }

  @Test void oldUpstreamCannotSilentlyReturnAnEmptyOrganization() {
    when(store.rows(GRANTS, "rd")).thenReturn(List.of(allow(OA)));
    var body = """
        {"code":0,"data":{"page":1,"page_size":50,"has_more":false,"total":0,"version":7,
          "synced_at":"2026-12-14T01:00:00Z","departments":[],"users":[]}}
        """;
    when(http.quietExchange(eq("POST"), anyString(), anyMap(), any(), eq(5d)))
        .thenReturn(new UpstreamHttp.ResponseData(200, Map.of(), body.getBytes(StandardCharsets.UTF_8)));
    assertEquals(502, assertThrows(GatewayException.class,
        () -> gateway.execute("rd", OA, Map.of(), null, "old-upstream")).status);
  }
}
