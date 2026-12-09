package group.cyt.common;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.exception.GlobalExceptionHandler;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.AdapterDispatcher;
import group.cyt.common.module.adapter.MockAdapter;
import group.cyt.common.module.adapter.support.BusinessWorkflows;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.adapter.support.TokenCache;
import group.cyt.common.module.adapter.wecom.WecomAdapter;
import group.cyt.common.module.adapter.wecom.approval.WecomApprovalService;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.gateway.controller.IntegrationController;
import group.cyt.common.module.gateway.service.CallLogService;
import group.cyt.common.module.gateway.service.GatewayExecutor;
import group.cyt.common.module.grant.service.AuthorizationService;
import group.cyt.common.module.grant.service.QuotaService;
import group.cyt.common.module.registry.controller.RegistryController;
import group.cyt.common.module.registry.service.DocumentationContracts;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class WecomMemberSearchTest {
  private static final String OPERATION = "wecom.directory.search_users";
  private static final String PATH = "/integrations/wecom/directory/search-users";
  private static final String API_KEY = "cyt_oa_member-search-test";
  private final GatewayStore store = mock(GatewayStore.class);
  private final OperationRegistry registry = new OperationRegistry(store);
  private final CredentialService credentials = mock(CredentialService.class);
  private final UpstreamHttp http = mock(UpstreamHttp.class);
  private final WecomAdapter adapter =
      new WecomAdapter(credentials, http, new TokenCache(), registry);

  WecomMemberSearchTest() {
    when(credentials.resolve(anyString(), eq("oa"))).thenReturn("");
    when(credentials.resolve("WEWORK_APP_OA_SECRET", "oa")).thenReturn("app-secret");
    when(credentials.resolve("WEWORK_APP_OA_AGENT_ID", "oa")).thenReturn("10001");
    when(credentials.resolve("WEWORK_APP_OA_CONTACT_SECRET", "oa")).thenReturn("contact-secret");
    when(credentials.required("WEWORK_CORP_ID", "oa")).thenReturn("corp");
    when(http.object(eq("GET"), anyString(), anyMap(), isNull()))
        .thenAnswer(
            request -> {
              var uri = URI.create(request.getArgument(1));
              assertEquals("/cgi-bin/gettoken", uri.getPath());
              assertTrue(uri.getQuery().contains("corpsecret=app-secret"), "必须使用自建应用 Secret");
              return ok("access_token", "app-token", "expires_in", 7200);
            });
  }

  @AfterEach
  void close() {
    adapter.close();
  }

  @Test
  void searchesAuthorizedDepartmentsPeopleAndTagsAndKeepsSameNames() {
    when(http.json(eq("GET"), anyString(), anyMap(), isNull(), anyDouble()))
        .thenAnswer(
            request -> {
              var uri = appRequest(request.getArgument(1));
              String query = uri.getQuery();
              return switch (uri.getPath()) {
                case "/cgi-bin/agent/get" -> {
                  assertTrue(query.contains("agentid=10001"));
                  yield scope(List.of(10), List.of("explicit", "deleted", "a"), List.of(7));
                }
                case "/cgi-bin/department/list" ->
                    ok(
                        "department",
                        List.of(
                            department(10, 1, "采购部"),
                            department(20, 10, "售后部"),
                            department(99, 1, "其他部门")));
                case "/cgi-bin/department/get" -> {
                  assertTrue(query.contains("id=30&"));
                  yield ok("department", department(30, 1, "标签部门"));
                }
                case "/cgi-bin/user/simplelist" -> {
                  if (query.contains("department_id=10&"))
                    yield ok(
                        "userlist", List.of(member("a", "张三", 10, 99), member("p", "张三丰", 10)));
                  if (query.contains("department_id=20&"))
                    yield ok(
                        "userlist",
                        List.of(
                            member("a", "张三", 20),
                            member("b", "张三", 20),
                            member("other", "李四", 20)));
                  if (query.contains("department_id=30&"))
                    yield ok("userlist", List.of(member("c", "小张三", 30)));
                  throw new AssertionError("不能枚举应用授权范围外的部门");
                }
                case "/cgi-bin/tag/get" -> {
                  assertTrue(query.contains("tagid=7&"));
                  yield ok(
                      "partylist",
                      List.of(30),
                      "userlist",
                      List.of(
                          member("tag-only", "张三"),
                          member("a", "张三"),
                          member("unmatched-tag", "李四")));
                }
                case "/cgi-bin/user/get" -> {
                  if (query.contains("userid=deleted&")) yield Map.of("errcode", 60111);
                  if (query.contains("userid=explicit&")) yield member("explicit", "张三", 99);
                  if (query.contains("userid=tag-only&")) yield member("tag-only", "张三", 20);
                  throw new AssertionError("只补齐尚未取得的成员");
                }
                default -> throw new AssertionError(uri.getPath());
              };
            });

    var result = search("　张三  ");
    var members = JsonUtils.list(result.get("users")).stream().map(JsonUtils::map).toList();
    assertEquals(6, result.get("total"));
    assertEquals(
        List.of("a", "b", "explicit", "tag-only", "p", "c"),
        members.stream().map(row -> row.get("userid")).toList());
    assertEquals(
        Map.of(
            "userid",
            "a",
            "name",
            "张三",
            "departments",
            List.of(Map.of("id", 10, "name", "采购部"), Map.of("id", 20, "name", "售后部"))),
        members.getFirst());
    assertEquals(List.of(), members.get(2).get("departments"));
    assertEquals(List.of(Map.of("id", 20, "name", "售后部")), members.get(3).get("departments"));
    assertEquals(List.of(Map.of("id", 30, "name", "标签部门")), members.getLast().get("departments"));
    verify(http, times(3)).json(eq("GET"), contains("/user/get"), anyMap(), isNull(), anyDouble());
  }

  @Test
  void supportsUserOnlyScopeAndChecksItAgainForEverySearch() {
    var calls = new AtomicInteger();
    when(http.json(eq("GET"), anyString(), anyMap(), isNull(), anyDouble()))
        .thenAnswer(
            request -> {
              var uri = appRequest(request.getArgument(1));
              return switch (uri.getPath()) {
                case "/cgi-bin/agent/get" ->
                    scope(
                        List.of(),
                        calls.getAndIncrement() == 0 ? List.of("direct") : List.of(),
                        List.of());
                case "/cgi-bin/user/get" -> member("direct", "Alice Wu", 10);
                default -> throw new AssertionError(uri.getPath());
              };
            });

    assertEquals(
        Map.of(
            "total",
            1,
            "users",
            List.of(Map.of("userid", "direct", "name", "Alice Wu", "departments", List.of()))),
        search("　ＡＬＩＣＥ　"));
    assertEquals(Map.of("total", 0, "users", List.of()), search("Alice"));
    verify(http, times(1)).json(eq("GET"), contains("/user/get"), anyMap(), isNull(), anyDouble());
  }

  @Test
  void sharesDepartmentScanAcrossKeywordsAndRechecksDepartmentVisibility() throws Exception {
    var directoryLists = new CountDownLatch(2);
    var scopeCalls = new AtomicInteger();
    when(http.json(eq("GET"), anyString(), anyMap(), isNull(), anyDouble()))
        .thenAnswer(request -> {
          var uri = appRequest(request.getArgument(1));
          return switch (uri.getPath()) {
            case "/cgi-bin/agent/get" -> scope(
                scopeCalls.getAndIncrement() < 2 ? List.of(10) : List.of(20), List.of(), List.of());
            case "/cgi-bin/department/list" -> {
              directoryLists.countDown();
              yield ok("department", List.of(department(10, 1, "采购部"), department(20, 1, "售后部")));
            }
            case "/cgi-bin/user/simplelist" -> {
              if (uri.getQuery().contains("department_id=10&")) {
                assertTrue(directoryLists.await(5, TimeUnit.SECONDS));
                yield ok("userlist", List.of(member("a", "Alice", 10), member("b", "Bob", 10)));
              }
              yield ok("userlist", List.of(member("c", "Carol", 20)));
            }
            default -> throw new AssertionError(uri.getPath());
          };
        });

    try (var searches = Executors.newVirtualThreadPerTaskExecutor()) {
      var alice = searches.submit(() -> search("Alice"));
      var bob = searches.submit(() -> search("Bob"));
      assertEquals(1, alice.get(10, TimeUnit.SECONDS).get("total"));
      assertEquals(1, bob.get(10, TimeUnit.SECONDS).get("total"));
    }
    assertEquals(0, search("Alice").get("total"));
    assertEquals(1, search("Carol").get("total"));
    verify(http, times(4)).json(eq("GET"), contains("/agent/get"), anyMap(), isNull(), anyDouble());
    verify(http, times(2)).json(eq("GET"), contains("/user/simplelist"), anyMap(), isNull(), anyDouble());
  }

  @Test
  void limitsDepartmentConcurrencyAndRetriesTransientWecomConcurrencyLimits() {
    var firstWave = new CountDownLatch(2);
    var active = new AtomicInteger();
    var peak = new AtomicInteger();
    var retries = new AtomicInteger();
    var departments = List.of(10, 20, 30, 40, 50, 60);
    when(http.json(eq("GET"), anyString(), anyMap(), isNull(), anyDouble()))
        .thenAnswer(request -> {
          var uri = appRequest(request.getArgument(1));
          return switch (uri.getPath()) {
            case "/cgi-bin/agent/get" -> scope(departments, List.of(), List.of());
            case "/cgi-bin/department/list" -> ok(
                "department", departments.stream().map(id -> department(id, 1, "部门 " + id)).toList());
            case "/cgi-bin/user/simplelist" -> {
              int concurrent = active.incrementAndGet();
              peak.accumulateAndGet(concurrent, Math::max);
              try {
                firstWave.countDown();
                assertTrue(firstWave.await(5, TimeUnit.SECONDS));
                int id = Integer.parseInt(uri.getQuery().split("[=&]")[1]);
                if (id == 10 && retries.getAndIncrement() == 0) yield Map.of("errcode", 45033);
                yield ok("userlist", List.of(member("u" + id, "张三", id)));
              } finally {
                active.decrementAndGet();
              }
            }
            default -> throw new AssertionError(uri.getPath());
          };
        });

    assertEquals(6, search("张三").get("total"));
    assertEquals(2, peak.get());
    assertEquals(2, retries.get());
  }

  @ParameterizedTest
  @ValueSource(ints = {45009, 45033})
  void preservesRateLimitAndFailsWithoutPartialResults(int code) {
    var rateLimited = new AtomicBoolean(true);
    when(http.json(eq("GET"), anyString(), anyMap(), isNull(), anyDouble()))
        .thenAnswer(
            request -> {
              var uri = appRequest(request.getArgument(1));
              return switch (uri.getPath()) {
                case "/cgi-bin/agent/get" -> scope(List.of(10, 20), List.of(), List.of());
                case "/cgi-bin/department/list" ->
                    ok("department", List.of(department(10, 1, "采购部"), department(20, 1, "售后部")));
                case "/cgi-bin/user/simplelist" -> {
                  if (uri.getQuery().contains("department_id=10&"))
                    yield ok("userlist", List.of(member("a", "张三", 10)));
                  if (rateLimited.get()) yield Map.of("errcode", code);
                  yield ok("userlist", List.of(member("b", "张三", 20)));
                }
                default -> throw new AssertionError(uri.getPath());
              };
            });
    var error = assertThrows(GatewayException.class, () -> search("张三"));
    assertEquals(429, error.status);
    assertEquals("WECOM_" + code, error.code);
    verify(http, times(code == 45033 ? 3 : 1))
        .json(eq("GET"), contains("department_id=20&"), anyMap(), isNull(), anyDouble());
    rateLimited.set(false);
    assertEquals(2, search("张三").get("total"));
  }

  @Test
  void rejectsBadParametersAndAttemptsToSwitchApplications() {
    var op = registry.get(OPERATION);
    for (var params :
        List.<Map<String, Object>>of(
            Map.of(),
            Map.of("keyword", 123),
            Map.of("keyword", ""),
            Map.of("keyword", " \u00a0\u3000 "),
            Map.of("keyword", "人".repeat(65)),
            Map.of("keyword", "张", "department_id", 1))) {
      assertEquals(
          422, assertThrows(GatewayException.class, () -> registry.validate(op, params)).status);
    }
    var foreignApp = registry.validate(op, Map.of("keyword", "张", "app", "erp"));
    assertEquals(
        403,
        assertThrows(GatewayException.class, () -> adapter.invoke(op, foreignApp, "oa")).status);
    verifyNoInteractions(http);
  }

  @Test
  void gatewayAndOpenApiUseTheSameJavaExample() throws Exception {
    var op = registry.get(OPERATION);
    var example = op.schema().path("examples").get(0);
    var docs = new DocumentationContracts(store, registry);
    var openApi =
        JsonUtils.tree(new RegistryController(registry, store, docs).openapiFor(List.of(op)));
    assertEquals(
        example, openApi.at("/components/schemas/wecom_directory_search_users/examples/0"));
    var sampleResult = JsonUtils.tree(docs.response(op)).at("/examples/0");
    assertEquals(PATH, op.path());

    var env = new MockEnvironment().withProperty("MOCK_ALL", "true");
    var settings = new GatewaySettings(env);
    var auth = new AuthenticationService(settings, store);
    var dispatcher =
        new AdapterDispatcher(
            List.of(adapter),
            new MockAdapter(),
            settings,
            registry,
            mock(WecomApprovalService.class),
            mock(BusinessWorkflows.class));
    when(store.one("SELECT enabled FROM gateway_system WHERE key=?", "oa"))
        .thenReturn(Map.of("enabled", true));
    when(store.one("SELECT * FROM gateway_system_apikey WHERE prefix=? AND revoked=false", "oa"))
        .thenReturn(
            Map.of("id", 1, "system", "oa", "secret_hash", JsonUtils.sha("member-search-test")));
    when(store.rows("SELECT * FROM gateway_grant WHERE system=?", "oa"))
        .thenReturn(List.of(Map.of("operation_pattern", OPERATION, "effect", "allow")));
    when(store.rows("SELECT key FROM gateway_system WHERE enabled=true ORDER BY id"))
        .thenReturn(List.of(Map.of("key", "oa"), Map.of("key", "cs")));
    try (var quota = new QuotaService(settings)) {
      var executor =
          new GatewayExecutor(
              registry,
              new AuthorizationService(store, registry),
              quota,
              dispatcher,
              store,
              mock(CallLogService.class),
              mock(TestWritePolicy.class));
      try {
        var mvc =
            MockMvcBuilders.standaloneSetup(
                    new IntegrationController(auth, executor, registry, settings))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        var response =
            mvc.perform(
                    post(PATH)
                        .header("Authorization", "Bearer " + API_KEY)
                        .contentType("application/json")
                        .content(example.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.mock").value(true))
                .andReturn()
                .getResponse();
        assertEquals(
            sampleResult, JsonUtils.MAPPER.readTree(response.getContentAsByteArray()).path("data"));
        var readiness = get("/admin/api/simulate/readiness").param("operation", OPERATION);
        mvc.perform(readiness)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.mock").value(true))
            .andExpect(jsonPath("$.blockers").isEmpty());
        env.setProperty("MOCK_ALL", "false");
        mvc.perform(readiness)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.mock").value(false))
            .andExpect(jsonPath("$.blockers").isEmpty());
        when(credentials.resolve("WEWORK_APP_OA_AGENT_ID", "oa")).thenReturn("");
        mvc.perform(readiness)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.blockers.oa").value(containsString("AgentId")))
            .andExpect(jsonPath("$.blockers.cs").doesNotExist());
        when(credentials.resolve("WEWORK_APP_OA_SECRET", "oa")).thenReturn("");
        when(credentials.required("WEWORK_SECRET", "oa"))
            .thenThrow(GatewayException.config("缺少凭据: WEWORK_SECRET"));
        mvc.perform(readiness)
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.blockers.oa").value(containsString("WEWORK_SECRET")));
        env.setProperty("MOCK_ALL", "true");
        mvc.perform(
                post(PATH)
                    .header("Authorization", "Bearer " + API_KEY)
                    .contentType("application/json")
                    .content("{\"keyword\": \"\u3000\"}"))
            .andExpect(status().isUnprocessableEntity());
        when(store.rows("SELECT * FROM gateway_grant WHERE system=?", "oa")).thenReturn(List.of());
        mvc.perform(
                post(PATH)
                    .header("Authorization", "Bearer " + API_KEY)
                    .contentType("application/json")
                    .content(example.toString()))
            .andExpect(status().isForbidden());
      } finally {
        executor.close();
      }
    }
    verifyNoInteractions(http);
  }

  private Map<String, Object> search(String keyword) {
    var op = registry.get(OPERATION);
    return JsonUtils.map(
        adapter.invoke(op, registry.validate(op, Map.of("keyword", keyword)), "oa"));
  }

  private static URI appRequest(String url) {
    var uri = URI.create(url);
    assertTrue(uri.getQuery().contains("access_token=app-token"));
    return uri;
  }

  private static Map<String, Object> ok(Object... entries) {
    var result = JsonUtils.obj(entries);
    result.put("errcode", 0);
    return result;
  }

  private static Object department(int id, int parent, String name) {
    return Map.of("id", id, "parentid", parent, "name", name);
  }

  private static Map<String, Object> member(String id, String name, Integer... departments) {
    return ok("userid", id, "name", name, "department", List.of(departments), "mobile", "private");
  }

  private static Map<String, Object> scope(
      List<Integer> departments, List<String> users, List<Integer> tags) {
    return ok(
        "agentid",
        10001,
        "allow_partys",
        Map.of("partyid", departments),
        "allow_userinfos",
        Map.of("user", users.stream().map(id -> Map.of("userid", id)).toList()),
        "allow_tags",
        Map.of("tagid", tags));
  }
}
