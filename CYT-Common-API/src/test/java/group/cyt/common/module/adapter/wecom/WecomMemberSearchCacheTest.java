package group.cyt.common.module.adapter.wecom;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.support.TokenCache;
import group.cyt.common.module.adapter.support.OperationRedisCache;
import group.cyt.common.module.adapter.wecom.WecomMemberSearchSnapshots.Directory;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.env.MockEnvironment;

class WecomMemberSearchCacheTest {
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  @SuppressWarnings("unchecked")
  private final ValueOperations<String, String> values = mock(ValueOperations.class);
  private final GatewayStore store = mock(GatewayStore.class);
  private final GatewaySettings settings = new GatewaySettings(new MockEnvironment()
      .withProperty("CREDENTIAL_MASTER_KEY", "isolated-member-search-cache-test"));
  private final CredentialService credentials = new CredentialService(store, settings, null);
  private static final String OPERATION = OperationRedisCache.WECOM_SEARCH;
  private final OperationRedisCache cache = new OperationRedisCache(OPERATION, redis, credentials) {};
  private final WecomMemberSearchSnapshots snapshots =
      new WecomMemberSearchSnapshots(store, settings, cache);
  private final Directory directory = new Directory(
      List.of(Map.of("userid", "member-a", "name", "张三")), Map.of(), Map.of(10, "研发"));
  private final Map<String, String> entries = new HashMap<>();

  @BeforeEach
  void redisValues() {
    when(redis.opsForValue()).thenReturn(values);
    when(values.get(anyString())).thenAnswer(call -> entries.get(call.getArgument(0)));
    when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenAnswer(call ->
        entries.putIfAbsent(call.getArgument(0), call.getArgument(1)) == null);
  }

  @AfterEach
  void close() {
    snapshots.close();
  }

  @Test
  void readsThroughAndKeepsTheOriginalFreshnessDeadlinePerScope() {
    Instant published = Instant.now().minusSeconds(30);
    when(store.one(anyString(), eq("local"), eq("rd"), eq("scope-a")))
        .thenReturn(Map.of("payload", JsonUtils.write(directory), "refreshed_at", published.toString(),
            "fresh", true));

    assertEquals(directory, snapshots.read("rd", "scope-a").directory());
    assertEquals(directory, snapshots.read("rd", "scope-a").directory());
    verify(store, times(1)).one(anyString(), eq("local"), eq("rd"), eq("scope-a"));
    verify(values).setIfAbsent(anyString(), anyString(),
        argThat(ttl -> ttl.toMillis() > 0 && ttl.compareTo(Duration.ofSeconds(15)) <= 0));
    assertFalse(entries.values().iterator().next().contains("member-a"));
    assertNull(cache.read(OPERATION, "local", "rd", "snapshot:scope-b", Directory.class));
    assertNull(cache.read(OPERATION, "local", "oa", "snapshot:scope-a", Directory.class));
    assertNull(cache.read(OPERATION, "production", "rd", "snapshot:scope-a", Directory.class));
  }

  @Test
  void redisOutageFallsBackWithoutCachingAStaleSnapshot() {
    when(values.get(anyString())).thenThrow(new RedisConnectionFailureException("offline"));
    when(store.one(anyString(), eq("local"), eq("rd"), eq("scope-a")))
        .thenReturn(Map.of("payload", JsonUtils.write(directory), "fresh", false));

    var saved = snapshots.read("rd", "scope-a");
    assertEquals(directory, saved.directory());
    assertFalse(saved.fresh());
    assertFalse(snapshots.read("rd", "scope-a").fresh());
    verify(values, times(1)).get(anyString());
    verify(values, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
  }

  @Test
  void copiedExpiredOrInvalidRedisEntriesAreCacheMisses() {
    cache.saveFresh(OPERATION, "local", "rd", "scope-a", directory, Instant.now().plusSeconds(45));
    var original = entries.entrySet().iterator().next();
    when(values.get(anyString())).thenReturn(original.getValue());
    assertNull(cache.read(OPERATION, "local", "oa", "scope-a", Directory.class));

    when(values.get(anyString())).thenReturn(
        credentials.encrypt(JsonUtils.write(Map.of("key", original.getKey(),
            "validUntil", Instant.now().minusSeconds(1).toEpochMilli(), "data", directory))),
        credentials.encrypt("{}"), "not-ciphertext");

    assertNull(cache.read(OPERATION, "local", "rd", "scope-a", Directory.class));
    assertNull(cache.read(OPERATION, "local", "rd", "scope-a", Directory.class));
    assertNull(cache.read(OPERATION, "local", "rd", "scope-a", Directory.class));
  }

  @Test
  void theSearchOperationSharesRedisAcrossInstancesForBothRdAndCs() {
    var registry = new OperationRegistry(store);
    var wecomCredentials = mock(CredentialService.class);
    var http = mock(UpstreamHttp.class);
    when(wecomCredentials.resolve(anyString(), anyString())).thenReturn("");
    when(wecomCredentials.resolve("WEWORK_APP_RD_SECRET", "rd")).thenReturn("rd-secret");
    when(wecomCredentials.resolve("WEWORK_APP_CS_SECRET", "cs")).thenReturn("cs-secret");
    when(wecomCredentials.resolve("WEWORK_APP_RD_AGENT_ID", "rd")).thenReturn("10001");
    when(wecomCredentials.resolve("WEWORK_APP_CS_AGENT_ID", "cs")).thenReturn("10002");
    when(wecomCredentials.required(eq("WEWORK_CORP_ID"), anyString())).thenReturn("corp");
    when(http.object(eq("GET"), contains("/gettoken"), anyMap(), isNull())).thenAnswer(call -> {
      var uri = URI.create(call.getArgument(1));
      return Map.of("access_token", uri.getQuery().contains("rd-secret") ? "rd-token" : "cs-token");
    });
    when(http.json(eq("GET"), anyString(), anyMap(), isNull(), anyDouble())).thenAnswer(call -> {
      var uri = URI.create(call.getArgument(1));
      return switch (uri.getPath()) {
        case "/cgi-bin/agent/get" -> Map.of("allow_partys", Map.of("partyid", List.of(10)));
        case "/cgi-bin/department/list" -> Map.of("department", List.of(Map.of("id", 10, "name", "测试部")));
        case "/cgi-bin/user/simplelist" -> Map.of("userlist", List.of(Map.of("name", "测试成员",
            "userid", uri.getQuery().contains("rd-token") ? "rd-user" : "cs-user",
            "department", List.of(10))));
        default -> throw new AssertionError(uri.getPath());
      };
    });
    var first = new WecomAdapter(wecomCredentials, http, new TokenCache(), registry, snapshots);
    var second = new WecomAdapter(wecomCredentials, http, new TokenCache(), registry, snapshots);
    var op = registry.get(WecomMemberSearchSnapshots.OPERATION);
    try {
      for (String system : List.of("rd", "cs")) {
        var expected = List.of(Map.of("userid", system + "-user", "name", "测试成员",
            "departments", List.of(Map.of("id", 10, "name", "测试部"))));
        assertEquals(expected,
            JsonUtils.map(first.invoke(op, Map.of("keyword", "测试"), system)).get("users"));
        assertEquals(expected,
            JsonUtils.map(second.invoke(op, Map.of("keyword", "成员"), system)).get("users"));
      }
      assertEquals(2, entries.size());
      verify(http, times(2)).json(eq("GET"), contains("/user/simplelist"), anyMap(), isNull(), anyDouble());
      verify(http, times(4)).json(eq("GET"), contains("/agent/get"), anyMap(), isNull(), anyDouble());
    } finally {
      first.close();
      second.close();
    }
  }

  @Test
  void interfaceSelectionDisablesThisCacheWhenItsOperationIsOmitted() {
    var otherOperation = new GatewaySettings(new MockEnvironment()
        .withProperty("GATEWAY_REDIS_CACHE_OPERATIONS", "shopify.stores.list")
        .withProperty("WEWORK_MEMBER_SEARCH_REDIS_URL", "invalid-uri"));
    var disabled = new OperationRedisCache(otherOperation, credentials);
    assertNull(disabled.read(OPERATION, "local", "rd", "scope-a", Directory.class));
    assertNull(disabled.read(OPERATION, "local", "cs", "scope-a", Directory.class));
  }
}
