package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayCache;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.AdapterDispatcher;
import group.cyt.common.module.adapter.docusign.DocusignDelivery;
import group.cyt.common.module.adapter.docusign.DocusignPublisher;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.gateway.service.CallLogService;
import group.cyt.common.module.gateway.service.GatewayExecutor;
import group.cyt.common.module.grant.service.AuthorizationService;
import group.cyt.common.module.grant.service.QuotaService;
import group.cyt.common.module.monitor.service.MonitoringService;
import group.cyt.common.module.registry.service.OperationRegistry;
import group.cyt.common.module.system.mapper.GatewaySystemMapper;
import group.cyt.common.module.system.model.GatewaySystem;
import group.cyt.common.module.system.service.SystemService;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 验证热路径缓存、防 N+1、调用日志批量写入、监控聚合 SQL 等价性及优雅停机优化。
 *
 * @author Antigravity
 * @date 2026-12-22 10:58:00
 */
class PerformanceOptimizationTest {

  @Test
  void apiKeyAuthThrottlesLastUsedUpdateAndCachesKeyLookup() {
    var store = mock(GatewayStore.class);
    var cache = GatewayCache.withTtlMillis(30_000L);
    var settings = new GatewaySettings(new MockEnvironment());
    String secret = "fixture-secret-value";
    when(store.one(contains("FROM gateway_system_apikey"), eq("abcd1234")))
        .thenReturn(
            JsonUtils.obj(
                "id",
                7L,
                "system",
                "marketing",
                "prefix",
                "abcd1234",
                "secret_hash",
                JsonUtils.sha(secret)));
    when(store.one(contains("FROM gateway_system WHERE key=?"), eq("marketing")))
        .thenReturn(JsonUtils.obj("enabled", true));

    var auth = new AuthenticationService(settings, store, cache);
    try {
      for (int i = 0; i < 10; i++) {
        var req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer cyt_abcd1234_" + secret);
        assertEquals("marketing", auth.system(req));
      }
    } finally {
      auth.close();
    }

    // 10 次并发/连续调用只查询 1 次 apikey、1 次 system，且最多异步更新 1 次 last_used_at。
    verify(store, times(1)).one(contains("FROM gateway_system_apikey"), eq("abcd1234"));
    verify(store, times(1)).one(contains("FROM gateway_system WHERE key=?"), eq("marketing"));
    verify(store, times(1))
        .update(eq("UPDATE gateway_system_apikey SET last_used_at=? WHERE id=?"), any(), eq(7L));
  }

  @Test
  void systemListAvoidsNPlusOneQueries() {
    var mapper = mock(GatewaySystemMapper.class);
    var store = mock(GatewayStore.class);
    var cache = GatewayCache.withTtlMillis(30_000L);
    var s1 = new GatewaySystem();
    s1.setId(1L);
    s1.setKey("portal");
    s1.setDisplayName("Portal");
    s1.setDescription("");
    s1.setEnabled(true);
    s1.setCreatedAt(OffsetDateTime.now(ZoneOffset.UTC));
    var s2 = new GatewaySystem();
    s2.setId(2L);
    s2.setKey("marketing");
    s2.setDisplayName("Marketing");
    s2.setDescription("");
    s2.setEnabled(true);
    s2.setCreatedAt(OffsetDateTime.now(ZoneOffset.UTC));

    when(mapper.selectList(any())).thenReturn(List.of(s1, s2));
    when(store.rows(contains("FROM gateway_system_apikey")))
        .thenReturn(List.of(JsonUtils.obj("system", "portal", "n", 2L, "last_used", "2026-12-21T00:00:00Z")));
    when(store.rows(contains("FROM gateway_grant")))
        .thenReturn(List.of(JsonUtils.obj("system", "portal", "n", 5L)));

    var service = new SystemService(mapper, store, cache);
    var items = service.list();
    assertEquals(2, items.size());
    assertEquals(5L, items.get(0).get("grant_count"));
    assertEquals(2L, items.get(0).get("apikey_count"));
    assertEquals(0L, items.get(1).get("grant_count"));
    assertEquals(0L, items.get(1).get("apikey_count"));
    assertNull(items.get(1).get("last_key_used_at"));
    verify(store, times(1)).rows(contains("FROM gateway_system_apikey"));
    verify(store, times(1)).rows(contains("FROM gateway_grant"));
    verify(store, never()).one(anyString(), any());
    verify(store, never()).count(anyString(), any());
  }

  @Test
  void authorizationCachesGrantsAndInvalidatesOnWrite() {
    var store = mock(GatewayStore.class);
    var cache = GatewayCache.withTtlMillis(30_000L);
    var registry = new OperationRegistry(store, cache);
    var authz = new AuthorizationService(store, registry, cache);
    var op = registry.get("gmail.profile.get");

    when(store.rows("SELECT * FROM gateway_grant WHERE system=?", "portal"))
        .thenReturn(
            List.of(
                JsonUtils.obj(
                    "id", 1L, "system", "portal", "operation_pattern", "gmail.*", "effect", "allow")));

    assertEquals("120/min", authz.check("portal", op));
    assertEquals("120/min", authz.check("portal", op));
    verify(store, times(1)).rows("SELECT * FROM gateway_grant WHERE system=?", "portal");

    // 写入新规则后立即失效缓存，下一次检查重新查库。
    when(store.one("SELECT id FROM gateway_system WHERE key=? FOR UPDATE", "portal"))
        .thenReturn(JsonUtils.obj("id", 1L));
    when(store.one(
            "SELECT id FROM gateway_grant WHERE system=? AND operation_pattern=?",
            "portal",
            "gmail.profile.get"))
        .thenReturn(null);
    when(store.insert(eq("gateway_grant"), any())).thenReturn(2L);
    authz.upsert(
        JsonUtils.obj("system", "portal", "operation_pattern", "gmail.profile.get", "effect", "deny"),
        "admin");

    when(store.rows("SELECT * FROM gateway_grant WHERE system=?", "portal"))
        .thenReturn(
            List.of(
                JsonUtils.obj(
                    "id",
                    2L,
                    "system",
                    "portal",
                    "operation_pattern",
                    "gmail.profile.get",
                    "effect",
                    "deny")));
    assertThrows(GatewayException.class, () -> authz.check("portal", op));
    verify(store, times(2)).rows("SELECT * FROM gateway_grant WHERE system=?", "portal");
  }

  @Test
  void credentialServiceCachesOnlyNonSensitiveConfigAndNeverCachesSecrets() {
    var store = mock(GatewayStore.class);
    var cache = GatewayCache.withTtlMillis(30_000L);
    var settings =
        new GatewaySettings(
            new MockEnvironment()
                .withProperty("ENV", "local")
                .withProperty("CREDENTIAL_MASTER_KEY", "fixture-master-key"));
    var registry = new OperationRegistry(store, cache);
    var creds = new CredentialService(store, settings, registry, cache);

    String corpCipher = creds.encrypt("ww-corp-id");
    String secretCipher = creds.encrypt("super-secret-value");
    when(store.one("SELECT ciphertext FROM gateway_secret WHERE env=? AND name=?", "local", "WEWORK_CORP_ID"))
        .thenReturn(JsonUtils.obj("ciphertext", corpCipher));
    when(store.one("SELECT ciphertext FROM gateway_secret WHERE env=? AND name=?", "local", "DOCUSIGN_PRIVATE_KEY"))
        .thenReturn(JsonUtils.obj("ciphertext", secretCipher));
    when(store.one("SELECT ciphertext FROM gateway_secret WHERE env=? AND name=?", "local", "CRED_SCOPE_WECOM"))
        .thenReturn(null);

    // 非敏感配置和缺失项命中缓存，避免重复查库与解密。
    assertEquals("ww-corp-id", creds.raw("WEWORK_CORP_ID"));
    assertEquals("ww-corp-id", creds.raw("WEWORK_CORP_ID"));
    verify(store, times(1))
        .one("SELECT ciphertext FROM gateway_secret WHERE env=? AND name=?", "local", "WEWORK_CORP_ID");

    assertEquals("", creds.raw("CRED_SCOPE_WECOM"));
    assertEquals("", creds.raw("CRED_SCOPE_WECOM"));
    verify(store, times(1))
        .one("SELECT ciphertext FROM gateway_secret WHERE env=? AND name=?", "local", "CRED_SCOPE_WECOM");

    // 敏感凭据原文严禁放进进程内存缓存，每次均实时查询。
    assertEquals("super-secret-value", creds.raw("DOCUSIGN_PRIVATE_KEY"));
    assertEquals("super-secret-value", creds.raw("DOCUSIGN_PRIVATE_KEY"));
    verify(store, times(2))
        .one("SELECT ciphertext FROM gateway_secret WHERE env=? AND name=?", "local", "DOCUSIGN_PRIVATE_KEY");

    // 显式失效后重新加载。
    creds.invalidateCache("local", "WEWORK_CORP_ID");
    assertEquals("ww-corp-id", creds.raw("WEWORK_CORP_ID"));
    verify(store, times(2))
        .one("SELECT ciphertext FROM gateway_secret WHERE env=? AND name=?", "local", "WEWORK_CORP_ID");
  }

  @Test
  void callLogServiceBatchesInsertsAndFallsBackOnBatchError() {
    var store = mock(GatewayStore.class);
    when(store.supportsBatch()).thenReturn(true);
    var logs = new CallLogService(store);
    try {
      logs.record("t1", "portal", "gmail.profile.get", "gmail", 12, Map.of("token", "secret"), Map.of("ok", true), false, null, null);
      logs.record("t2", "portal", "gmail.profile.get", "gmail", 25, Map.of("q", "hello"), Map.of("ok", true), false, null, null);
      logs.flush();
      verify(store, atLeastOnce()).batchInsert(eq("gateway_call_log"), anyList(), anyList());

      // 批量写入失败时逐行兜底，不丢失可落库记录。
      doThrow(new RuntimeException("batch failure"))
          .when(store)
          .batchInsert(eq("gateway_call_log"), anyList(), anyList());
      logs.record("t3", "portal", "gmail.profile.get", "gmail", 30, Map.of(), Map.of(), false, null, null);
      logs.flush();
      verify(store, times(1)).insert(eq("gateway_call_log"), argThat(m -> "t3".equals(m.get("trace_id"))));
    } finally {
      logs.close();
    }
  }

  @Test
  void monitoringOverviewComputesExactPercentilesOnEmptySingleAndMultiRowData() {
    var ds =
        new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
    var store = new GatewayStore(new JdbcTemplate(ds), new DataSourceTransactionManager(ds));
    store.update(
        """
        CREATE TABLE gateway_call_log (
          id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
          trace_id VARCHAR(40) NOT NULL,
          system VARCHAR(32) NOT NULL,
          operation VARCHAR(128) NOT NULL,
          platform VARCHAR(32) NOT NULL,
          status VARCHAR(16) NOT NULL DEFAULT 'ok',
          http_status INT NOT NULL DEFAULT 200,
          error_type VARCHAR(32),
          error_message TEXT,
          latency_ms INT NOT NULL DEFAULT 0,
          cost_usd DOUBLE PRECISION NOT NULL DEFAULT 0.0,
          source VARCHAR(16) NOT NULL DEFAULT 'live',
          called_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
        )
        """);
    store.update(
        """
        CREATE TABLE gateway_call_log_hourly (
          bucket_start TIMESTAMP WITH TIME ZONE NOT NULL
        )
        """);
    var monitoring = new MonitoringService(store);

    // 空表边界（使用 hours=72 走 YYYY-MM-DD 格式以兼容 H2 TO_CHAR）
    var empty = JsonUtils.map(JsonUtils.map(monitoring.overview(72)).get("overview"));
    assertEquals(0L, ((Number) empty.get("total_calls")).longValue());
    assertEquals(0, JsonUtils.integer(empty.get("p50_latency_ms"), -1));
    assertEquals(0, JsonUtils.integer(empty.get("p95_latency_ms"), -1));

    // 多行延迟：10, 20, 30, 40, 100 -> count=5, p50 idx=round(0.5*4)=2 -> 30, p95 idx=round(0.95*4)=4 -> 100
    Timestamp now = Timestamp.from(Instant.now());
    int[] latencies = {100, 20, 10, 40, 30};
    for (int i = 0; i < latencies.length; i++) {
      store.update(
          "INSERT INTO gateway_call_log (trace_id, system, operation, platform, status, http_status, latency_ms, cost_usd, source, called_at) VALUES (?, 'portal', 'gmail.profile.get', 'gmail', ?, ?, ?, 0.0, ?, ?)",
          "tr-" + i,
          i == 0 ? "error" : "ok",
          i == 0 ? 502 : 200,
          latencies[i],
          i == 4 ? "seed" : "live",
          now);
    }
    var filled = JsonUtils.map(JsonUtils.map(monitoring.overview(72)).get("overview"));
    assertEquals(5L, ((Number) filled.get("total_calls")).longValue());
    assertEquals(1L, ((Number) filled.get("error_count")).longValue());
    assertEquals(1L, ((Number) filled.get("seed_calls")).longValue());
    assertEquals(30, JsonUtils.integer(filled.get("p50_latency_ms"), -1));
    assertEquals(100, JsonUtils.integer(filled.get("p95_latency_ms"), -1));
  }

  @Test
  void docusignScheduledDispatchBacksOffWhenIdleAndWakesOnReceive() {
    var store = mock(GatewayStore.class);
    var creds = mock(CredentialService.class);
    var publisher = mock(DocusignPublisher.class);
    when(publisher.enabled()).thenReturn(true);
    when(creds.resolve("DOCUSIGN_ENV", "")).thenReturn("demo");
    when(creds.required("DOCUSIGN_ACCOUNT_ID", "")).thenReturn("acct-1");
    when(store.rows(anyString(), eq("demo"), eq("acct-1"))).thenReturn(List.of());

    var delivery = new DocusignDelivery(store, creds, publisher);
    delivery.scheduledDispatch();
    delivery.scheduledDispatch();
    delivery.scheduledDispatch();
    // 连续空闲轮询进入退避，仅查询一次数据库。
    verify(store, times(1)).rows(anyString(), eq("demo"), eq("acct-1"));

    // 新事件到达后立即清除退避，下一轮马上查询。
    delivery.receive(
        JsonUtils.obj(
            "event",
            "envelope-completed",
            "data",
            JsonUtils.obj("accountId", "acct-1", "envelopeId", "env-99")),
        "trace-1");
    delivery.scheduledDispatch();
    verify(store, times(2)).rows(anyString(), eq("demo"), eq("acct-1"));
  }

  @Test
  void gatewayExecutorGracefulCloseAllowsInFlightCallToFinishAndSkipsDuplicateSystemQuery()
      throws Exception {
    var store = mock(GatewayStore.class);
    var cache = GatewayCache.withTtlMillis(30_000L);
    var registry = new OperationRegistry(store, cache);
    var authz = mock(AuthorizationService.class);
    var quota = QuotaService.inMemory();
    var adapters = mock(AdapterDispatcher.class);
    var logs = mock(CallLogService.class);
    var writePolicy = mock(TestWritePolicy.class);

    when(authz.check(eq("portal"), any())).thenReturn("60/min");
    CountDownLatch entered = new CountDownLatch(1);
    when(adapters.invoke(any(), any(), eq("portal")))
        .thenAnswer(
            inv -> {
              entered.countDown();
              Thread.sleep(150L);
              return Map.of("emailAddress", "ok@example.com");
            });

    var executor =
        new GatewayExecutor(registry, authz, quota, adapters, store, logs, writePolicy, cache);
    var req = new MockHttpServletRequest();
    req.setAttribute(AuthenticationService.class.getName() + ".verifiedSystem", "portal");

    var resultFuture =
        CompletableFuture.supplyAsync(
            () -> {
              RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
              try {
                return executor.execute(
                    "portal", "gmail.profile.get", Map.of(), null, "trace-graceful");
              } finally {
                RequestContextHolder.resetRequestAttributes();
              }
            });

    assertTrue(entered.await(2, TimeUnit.SECONDS));
    executor.close();
    var response = resultFuture.get(3, TimeUnit.SECONDS);
    assertEquals(true, response.get("ok"));
    // 认证阶段已标记 verifiedSystem，不再重复查询 gateway_system。
    verify(store, never()).one(eq("SELECT enabled FROM gateway_system WHERE key=?"), any());
  }
}
