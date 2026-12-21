package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.wecom.WecomAdapter;
import group.cyt.common.module.adapter.support.TokenCache;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.net.URI;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class WecomDirectoryTest {
  WecomDirectoryTest() throws Exception {}
  final OperationRegistry registry = new OperationRegistry(mock(GatewayStore.class));
  final CredentialService credentials = mock(CredentialService.class);
  final UpstreamHttp http = mock(UpstreamHttp.class);

  WecomAdapter adapter(boolean contact) {
    when(credentials.resolve(anyString(), eq("oa"))).thenReturn("");
    when(credentials.required("WEWORK_SECRET", "oa")).thenReturn("fixture-secret");
    when(credentials.required("WEWORK_CORP_ID", "oa")).thenReturn("fixture-corp");
    if (contact) when(credentials.resolve("WEWORK_CONTACT_SECRET", "oa")).thenReturn("fixture-contact");
    when(http.object(eq("GET"), anyString(), anyMap(), isNull()))
        .thenReturn(JsonUtils.obj("errcode", 0, "access_token", "fixture-token", "expires_in", 7200));
    return new WecomAdapter(credentials, http, new TokenCache(), registry);
  }
  Object departments() {
    return JsonUtils.obj("errcode", 0, "department", List.of(JsonUtils.obj("id", 1, "parentid", 0, "name", "Company")));
  }
  Object members(int count) {
    return JsonUtils.obj("errcode", 0, "userlist", IntStream.range(0, count)
        .mapToObj(i -> JsonUtils.obj("userid", "u" + i, "name", "Member " + i)).toList());
  }
  Map<String, Object> member(String url) {
    String id = Arrays.stream(URI.create(url).getQuery().split("&"))
        .filter(s -> s.startsWith("userid=")).findFirst().orElseThrow().substring(7);
    return JsonUtils.obj("errcode", 0, "userid", id, "name", id, "department", List.of(1), "status", 1);
  }

  @Test void marketingCanReadOnlyDepartmentStructureAndNeverRequestsMembers() {
    var adapter = adapter(false);
    var op = registry.get("wecom.directory.list");
    when(credentials.resolve(anyString(), eq("marketing"))).thenReturn("");
    when(credentials.required("WEWORK_DIRECTORY_TREE_SECRET", "marketing")).thenReturn("tree-secret");
    when(credentials.required("WEWORK_DIRECTORY_TREE_CORP_ID", "marketing")).thenReturn("tree-corp");
    when(http.json(eq("GET"), contains("/department/list?"), anyMap(), isNull(), anyDouble()))
        .thenReturn(JsonUtils.obj("errcode", 0, "department", List.of(
            JsonUtils.obj("id", 1, "parentid", 0, "name", "Company", "department_leader", List.of("private")),
            JsonUtils.obj("id", 6, "parentid", 1, "name", "Market"),
            JsonUtils.obj("id", 40, "parentid", 6, "name", "Empty"))))
        .thenReturn(JsonUtils.obj("department", List.of(
            JsonUtils.obj("id", 1, "parentid", 0, "name", "Company"),
            JsonUtils.obj("id", 6, "parentid", 9, "name", "Missing parent"))));
    var request = registry.validate(op, Map.of("department_id", 1, "fetch_child", 0));
    assertNull(request.get("app"));
    var tree = JsonUtils.map(adapter.invoke(op, request, "marketing"));
    assertEquals(6, JsonUtils.at(tree, "departments.2.parent_id"));
    assertFalse(tree.toString().contains("private"));
    assertEquals(List.of(), tree.get("users"));
    assertEquals(false, JsonUtils.at(tree, "completeness.users"));
    assertEquals(502, assertThrows(GatewayException.class, () -> adapter.invoke(op, request, "marketing")).status);
    for (var params : List.<Map<String, Object>>of(Map.of(), Map.of("fetch_child", 1), Map.of("fetch_child", 0, "app", "oa"),
        Map.of("fetch_child", 0, "department_id", 6), Map.of("fetch_child", 0, "include_department_leaders", true))) {
      assertEquals(403, assertThrows(GatewayException.class, () -> adapter.invoke(op, registry.validate(op, params), "marketing")).status);
    }
    verify(http, times(2)).json(anyString(), anyString(), anyMap(), isNull(), anyDouble());
    verify(credentials, never()).required(eq("WEWORK_SECRET"), eq("marketing"));
    adapter.close();
  }

  @Test void fallbackDetailsAreConcurrentBoundedDeduplicatedAndStable() throws Exception {
    WecomAdapter adapter = adapter(false);
    CountDownLatch firstWave = new CountDownLatch(20), release = new CountDownLatch(1);
    AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger(), reads = new AtomicInteger();
    when(http.json(eq("GET"), anyString(), anyMap(), isNull(), anyDouble())).thenAnswer(call -> {
      String url = call.getArgument(1);
      if (url.contains("/department/list")) return departments();
      if (url.contains("/user/simplelist")) return members(45);
      if (url.contains("/user/get")) {
        reads.incrementAndGet();
        peak.accumulateAndGet(active.incrementAndGet(), Math::max);
        firstWave.countDown();
        try { assertTrue(release.await(5, TimeUnit.SECONDS)); return member(url); }
        finally { active.decrementAndGet(); }
      }
      throw new AssertionError("Unexpected path");
    });
    ExecutorService caller = Executors.newSingleThreadExecutor();
    try {
      var run = caller.submit(() -> adapter.invoke(registry.get("wecom.directory.users"),
          JsonUtils.obj("department_ids", List.of(1, 2)), "oa"));
      assertTrue(firstWave.await(5, TimeUnit.SECONDS), "详情读取应并发推进");
      assertEquals(20, peak.get()); assertEquals(20, reads.get());
      release.countDown();
      var result = JsonUtils.map(run.get(5, TimeUnit.SECONDS));
      assertEquals(45, JsonUtils.list(result.get("users")).size());
      assertEquals(45, reads.get(), "跨部门重复成员只补一次详情");
      assertEquals("u0", JsonUtils.map(JsonUtils.list(result.get("users")).getFirst()).get("userid"));
      verify(http, times(1)).object(eq("GET"), contains("/gettoken"), anyMap(), isNull());
    } finally { release.countDown(); caller.shutdownNow(); adapter.close(); }
  }

  @Test void contactSecretUsesBulkFastPathWithoutMemberRequests() {
    WecomAdapter adapter = adapter(true);
    when(http.json(eq("GET"), anyString(), anyMap(), isNull(), anyDouble())).thenAnswer(call -> {
      String url = call.getArgument(1);
      if (url.contains("/department/list")) return departments();
      if (url.contains("/user/list")) return members(45);
      throw new AssertionError("Bulk path must not fetch members one by one");
    });
    try {
      var result = JsonUtils.map(adapter.invoke(registry.get("wecom.directory.list"), Map.of(), "oa"));
      assertEquals(45, JsonUtils.list(result.get("users")).size());
      assertEquals("contact_secret", result.get("mode"));
    } finally { adapter.close(); }
  }

  @Test void refreshReadsDepartmentLeadersAndPreservesUnknownWhenWecomDeniesDetails() {
    WecomAdapter adapter = adapter(true);
    when(http.json(eq("GET"), anyString(), anyMap(), isNull(), anyDouble())).thenAnswer(call -> {
      String url = call.getArgument(1);
      if (url.contains("/department/list")) return JsonUtils.obj("errcode", 0, "department", List.of(
          JsonUtils.obj("id", 1, "parentid", 0, "name", "Company", "department_leader", List.of("First_ID")),
          JsonUtils.obj("id", 2, "parentid", 1, "name", "Finance"),
          JsonUtils.obj("id", 3, "parentid", 1, "name", "Other"),
          JsonUtils.obj("id", 4, "parentid", 1, "name", "Empty")));
      if (url.contains("/department/get?id=2&")) return JsonUtils.obj("errcode", 0, "department",
          JsonUtils.obj("id", 2, "department_leader", List.of("Zhang_A", "WANG_B", "Zhang_A")));
      if (url.contains("/department/get?id=3&")) return JsonUtils.obj("errcode", 60011);
      if (url.contains("/department/get?id=4&")) return JsonUtils.obj("errcode", 0, "department",
          JsonUtils.obj("id", 4, "department_leader", List.of()));
      if (url.contains("/user/list")) return members(1);
      throw new AssertionError("Unexpected path");
    });
    try {
      var result = JsonUtils.map(adapter.invoke(registry.get("wecom.directory.list"),
          Map.of("include_department_leaders", true), "oa"));
      var departments = JsonUtils.list(result.get("departments"));
      assertEquals(List.of("First_ID"), JsonUtils.map(departments.get(0)).get("leader_userids"));
      assertEquals(List.of("Zhang_A", "WANG_B"), JsonUtils.map(departments.get(1)).get("leader_userids"));
      assertFalse(JsonUtils.map(departments.get(2)).containsKey("leader_userids"));
      assertEquals(List.of(), JsonUtils.map(departments.get(3)).get("leader_userids"));
    } finally { adapter.close(); }
  }

  @Test void anyDetailFailureRejectsTheSnapshotAndPreservesRateLimitError() {
    WecomAdapter adapter = adapter(false);
    when(http.json(eq("GET"), anyString(), anyMap(), isNull(), anyDouble())).thenAnswer(call -> {
      String url = call.getArgument(1);
      if (url.contains("/department/list")) return departments();
      if (url.contains("/user/simplelist")) return members(45);
      if (url.contains("userid=u0&")) return JsonUtils.obj("errcode", 45009);
      if (url.contains("/user/get")) return member(url);
      throw new AssertionError("Unexpected path");
    });
    try {
      var error = assertThrows(GatewayException.class,
          () -> adapter.invoke(registry.get("wecom.directory.list"), Map.of(), "oa"));
      assertEquals(429, error.status); assertEquals("WECOM_45009", error.code);
    } finally { adapter.close(); }
  }

  @Test void explicitUserLookupKeepsMissingIdsAndDoesNotRepeatDuplicateRequests() {
    WecomAdapter adapter = adapter(false);
    when(http.json(eq("GET"), anyString(), anyMap(), isNull(), anyDouble())).thenAnswer(call -> {
      String url = call.getArgument(1);
      if (url.contains("/department/list")) return departments();
      if (url.contains("userid=gone&")) return JsonUtils.obj("errcode", 60111);
      if (url.contains("/user/get")) return member(url);
      throw new AssertionError("Unexpected path");
    });
    try {
      var result = JsonUtils.map(adapter.invoke(registry.get("wecom.directory.users"),
          JsonUtils.obj("userids", List.of("u0", "gone", "u0")), "oa"));
      assertEquals(1, JsonUtils.list(result.get("users")).size());
      assertEquals(List.of("gone"), result.get("missing"));
      verify(http, times(2)).json(eq("GET"), contains("/user/get"), anyMap(), isNull(), anyDouble());
    } finally { adapter.close(); }
  }
}
