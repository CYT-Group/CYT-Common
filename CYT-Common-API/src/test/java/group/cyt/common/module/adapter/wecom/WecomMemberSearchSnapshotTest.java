package group.cyt.common.module.adapter.wecom;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.support.TokenCache;
import group.cyt.common.module.adapter.support.OperationRedisCache;
import group.cyt.common.module.adapter.wecom.WecomMemberSearchSnapshots.Directory;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.net.URI;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;

@EnabledIfEnvironmentVariable(named = "TEST_PG_URL", matches = ".+")
class WecomMemberSearchSnapshotTest {
  @Test
  void prewarmedSearchWorksAcrossInstancesAndRejectsAnOldScope() throws Exception {
    inDatabase((store, settings) -> {
      var credentials = mock(CredentialService.class);
      var http = mock(UpstreamHttp.class);
      var registry = new OperationRegistry(store);
      var visible = new AtomicReference<>(List.of(10, 20));
      when(credentials.resolve(anyString(), eq("rd"))).thenReturn("");
      when(credentials.resolve("WEWORK_APP_RD_SECRET", "rd")).thenReturn("test-secret");
      when(credentials.resolve("WEWORK_APP_RD_AGENT_ID", "rd")).thenReturn("10012");
      when(credentials.required("WEWORK_CORP_ID", "rd")).thenReturn("test-corp");
      when(http.object(eq("GET"), contains("/gettoken"), anyMap(), isNull()))
          .thenReturn(Map.of("access_token", "test-token"));
      when(http.json(eq("GET"), anyString(), anyMap(), isNull(), anyDouble())).thenAnswer(call -> {
        var uri = URI.create(call.getArgument(1));
        return switch (uri.getPath()) {
          case "/cgi-bin/agent/get" -> Map.of("allow_partys", Map.of("partyid", visible.get()));
          case "/cgi-bin/department/list" -> Map.of("department", List.of(
              Map.of("id", 10, "name", "研发一部"), Map.of("id", 20, "name", "研发二部")));
          case "/cgi-bin/user/simplelist" -> Map.of("userlist", List.of(
              Map.of("userid", uri.getQuery().startsWith("department_id=10&") ? "a" : "b",
                  "name", "张三", "department", List.of(10, 20), "mobile", "private-data")));
          default -> throw new AssertionError(uri.getPath());
        };
      });
      var cache = new OperationRedisCache(settings, credentials);
      var first = new WecomMemberSearchSnapshots(store, settings, cache);
      var second = new WecomMemberSearchSnapshots(store, settings, cache);
      var warmer = new WecomAdapter(credentials, http, new TokenCache(), registry, first);
      var reader = new WecomAdapter(credentials, http, new TokenCache(), registry, second);
      var operation = registry.get(WecomMemberSearchSnapshots.OPERATION);
      try {
        assertTrue(warmer.refreshMemberSearchSnapshot("rd"));
        String payload = JsonUtils.str(store.one(
            "SELECT payload FROM gateway_wecom_member_search_snapshot WHERE system='rd'"), "payload");
        assertFalse(payload.contains("private-data"));
        assertEquals(2, JsonUtils.map(reader.invoke(operation, Map.of("keyword", "张"), "rd")).get("total"));
        verify(http, times(2)).json(eq("GET"), contains("/user/simplelist"), anyMap(), isNull(), anyDouble());

        visible.set(List.of(10));
        var unavailable = assertThrows(GatewayException.class,
            () -> reader.invoke(operation, Map.of("keyword", "张"), "rd"));
        assertEquals("directory_warming", unavailable.type);
        assertEquals(5, unavailable.retryAfter);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!warmer.refreshMemberSearchSnapshot("rd")) {
          assertTrue(System.nanoTime() < deadline, "新授权范围的快照没有完成刷新");
          Thread.sleep(25);
        }
        var result = JsonUtils.map(reader.invoke(operation, Map.of("keyword", "张"), "rd"));
        assertEquals(1, result.get("total"));
        assertEquals(List.of(Map.of("userid", "a", "name", "张三",
            "departments", List.of(Map.of("id", 10, "name", "研发一部")))), result.get("users"));
      } finally {
        second.close();
        first.close();
        reader.close();
        warmer.close();
      }
    });
  }

  @Test
  void leasesFenceConcurrentWritersAndExpiryNeverReturnsAnOldScope() throws Exception {
    inDatabase((store, settings) -> {
      var disabled = new OperationRedisCache(settings, new CredentialService(store, settings, null));
      var first = new WecomMemberSearchSnapshots(store, settings, disabled);
      var second = new WecomMemberSearchSnapshots(store, settings, disabled);
      var directory = new Directory(List.of(), Map.of(), Map.of());
      var claimed = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
        var old = workers.submit(() -> first.refresh("rd", "old-scope", () -> {
          claimed.countDown();
          try {
            assertTrue(release.await(10, TimeUnit.SECONDS));
          } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
          }
          return directory;
        }));
        try {
          assertTrue(claimed.await(5, TimeUnit.SECONDS));
          assertFalse(second.refresh("rd", "new-scope", () -> fail("租约仍然有效")));
          store.update("UPDATE gateway_wecom_member_search_snapshot SET lease_until=CURRENT_TIMESTAMP");
          assertTrue(second.refresh("rd", "new-scope", () -> directory));
        } finally {
          release.countDown();
        }
        assertFalse(old.get(5, TimeUnit.SECONDS));
        assertNull(second.read("rd", "old-scope"));
        assertNull(second.read("oa", "new-scope"));
        assertEquals(directory, first.read("rd", "new-scope").directory());

        store.update("""
            UPDATE gateway_wecom_member_search_snapshot
            SET refreshed_at=CURRENT_TIMESTAMP - INTERVAL '1 minute'
            """);
        assertFalse(second.read("rd", "new-scope").fresh());
        assertThrows(IllegalStateException.class,
            () -> second.refresh("rd", "new-scope", () -> { throw new IllegalStateException("upstream"); }));
        assertEquals(directory, first.read("rd", "new-scope").directory());
        assertFalse(second.refresh("rd", "new-scope", () -> fail("刷新失败后应退避")));
        store.update("""
            UPDATE gateway_wecom_member_search_snapshot
            SET refreshed_at=CURRENT_TIMESTAMP - INTERVAL '5 minutes'
            """);
        assertNull(second.read("rd", "new-scope"));
      } finally {
        first.close();
        second.close();
      }
    });
  }

  private interface DatabaseTest {
    void run(GatewayStore store, GatewaySettings settings) throws Exception;
  }

  private static void inDatabase(DatabaseTest test) throws Exception {
    String base = System.getenv("TEST_PG_URL");
    if (!base.matches("jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost):[0-9]+/?"))
      throw new IllegalStateException("Expected an isolated loopback PostgreSQL server");
    if (!base.endsWith("/")) base += "/";
    String user = System.getenv().getOrDefault("TEST_PG_USERNAME", "postgres");
    String password = System.getenv().getOrDefault("TEST_PG_PASSWORD", "");
    String name = "cyt_common_wecom_" + UUID.randomUUID().toString().substring(0, 8);
    try (var connection = DriverManager.getConnection(base + "postgres", user, password);
         var command = connection.createStatement()) {
      command.execute("CREATE DATABASE " + name);
      try {
        var dataSource = new DriverManagerDataSource(base + name, user, password);
        Flyway.configure().dataSource(dataSource).load().migrate();
        var store = new GatewayStore(new JdbcTemplate(dataSource), new DataSourceTransactionManager(dataSource));
        var settings = new GatewaySettings(new MockEnvironment().withProperty(
            WecomMemberSearchSnapshots.SYSTEMS_SETTING, "rd"));
        test.run(store, settings);
      } finally {
        command.execute("DROP DATABASE " + name);
      }
    }
  }
}
