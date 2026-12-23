package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;

import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.gateway.service.CallLogService;
import group.cyt.common.module.grant.service.AuthorizationService;
import group.cyt.common.module.registry.controller.RegistryController;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.sql.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "TEST_PG_URL", matches = ".+")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GatewayIntegrationTest {
  private static final String DATABASE =
      "cyt_common_check_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  private static final String BASE = System.getenv("TEST_PG_URL");
  private static String jdbcUrl;

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry p) throws Exception {
    if (!BASE.matches("jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost):[0-9]+/?"))
      throw new IllegalStateException(
          "Tests require an explicit loopback PostgreSQL server URL without database");
    try (Connection c =
            DriverManager.getConnection(
                BASE + (BASE.endsWith("/") ? "" : "/") + "postgres",
                System.getenv().getOrDefault("TEST_PG_USERNAME", "postgres"),
                System.getenv().getOrDefault("TEST_PG_PASSWORD", ""));
        Statement s = c.createStatement()) {
      s.execute("CREATE DATABASE " + DATABASE + " ENCODING 'UTF8' TEMPLATE template0");
    }
    jdbcUrl = BASE + (BASE.endsWith("/") ? "" : "/") + DATABASE;
    p.add("spring.datasource.url", () -> jdbcUrl);
    p.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    p.add(
        "spring.datasource.username",
        () -> System.getenv().getOrDefault("TEST_PG_USERNAME", "postgres"));
    p.add("spring.datasource.password", () -> System.getenv().getOrDefault("TEST_PG_PASSWORD", ""));
    p.add("ENV", () -> "local");
    p.add("MOCK_ALL", () -> "true");
    p.add("GATEWAY_DEV_MODE", () -> "false");
    p.add("ADMIN_JWT_SECRET", () -> "fixture-admin-jwt-secret-with-at-least-32-characters");
    p.add("ADMIN_AUTH_MODES", () -> "admin_jwt");
    p.add("ADMIN_USERNAME", () -> "fixture-admin");
    p.add("ADMIN_PASSWORD", () -> "fixture-password");
    p.add("CREDENTIAL_MASTER_KEY", () -> "fixture-master-key");
    p.add("CUSTOM_API_ALLOW_LOOPBACK", () -> "true");
    p.add("WECOM_EVENT_INITIAL_DELAY_MS", () -> "3600000");
    p.add("GATEWAY_CALL_RETENTION_ENABLED", () -> "false");
    p.add("GATEWAY_CALL_RETENTION_BATCH_SIZE", () -> "2");
    p.add("GATEWAY_CALL_RETENTION_MAX_BATCHES", () -> "2");
  }

  @Autowired TestRestTemplate http;
  @Autowired GatewayStore store;
  @Autowired AuthenticationService authentication;
  @Autowired CallLogService logs;
  @Autowired OperationRegistry registry;
  @Autowired RegistryController documents;
  @Autowired group.cyt.common.module.credential.service.CredentialService credentials;
  @Autowired group.cyt.common.core.config.GatewaySettings settings;
  @Autowired group.cyt.common.module.adapter.wecom.approval.WecomApprovalClient approvalClient;
  @LocalServerPort int port;

  private String admin() {
    return JsonUtils.str(authentication.session("fixture-admin"), "token");
  }

  private ResponseEntity<Map> request(HttpMethod method, String path, Object body, String token) {
    HttpHeaders h = new HttpHeaders();
    h.setContentType(MediaType.APPLICATION_JSON);
    if (token != null) h.setBearerAuth(token);
    return http.exchange(path, method, new HttpEntity<>(body, h), Map.class);
  }

  @Test
  @Order(19)
  void onlyRevokedCallerKeysCanBeDeletedAndDeletionIsAudited() {
    String system = "test_key_deletion";
    createSystem(system, false);
    String token = admin();
    String collection = "/admin/api/systems/" + system + "/apikeys";
    var created = request(HttpMethod.POST, collection, Map.of("name", "cleanup fixture"), token);
    assertEquals(200, created.getStatusCode().value());
    var key = Objects.requireNonNull(created.getBody());
    long id = ((Number) key.get("id")).longValue();
    String path = collection + "/" + id;

    assertEquals(401, request(HttpMethod.DELETE, path, null, null).getStatusCode().value());
    var active = request(HttpMethod.DELETE, path, null, token);
    assertEquals(409, active.getStatusCode().value());
    assertEquals(
        "key_must_be_revoked",
        JsonUtils.map(Objects.requireNonNull(active.getBody()).get("error")).get("type"));

    assertEquals(
        200,
        request(HttpMethod.DELETE, "/admin/api/apikeys/" + id, null, token)
            .getStatusCode()
            .value());
    assertEquals(
        404,
        request(HttpMethod.DELETE, "/admin/api/systems/portal/apikeys/" + id, null, token)
            .getStatusCode()
            .value());
    assertEquals(200, request(HttpMethod.DELETE, path, null, token).getStatusCode().value());
    assertEquals(404, request(HttpMethod.DELETE, path, null, token).getStatusCode().value());
    var listed = request(HttpMethod.GET, collection, null, token);
    var remaining = JsonUtils.list(Objects.requireNonNull(listed.getBody()).get("items"));
    assertEquals(1, remaining.size());
    assertTrue(
        remaining.stream()
            .map(JsonUtils::map)
            .noneMatch(item -> ((Number) item.get("id")).longValue() == id));

    var audit =
        store.one(
            "SELECT actor,detail FROM gateway_admin_audit WHERE action='apikey_delete' AND target=?",
            system);
    assertNotNull(audit);
    assertEquals("fixture-admin", audit.get("actor"));
    var detail = JsonUtils.read((String) audit.get("detail"));
    assertEquals(id, ((Number) detail.get("id")).longValue());
    assertEquals(key.get("prefix"), detail.get("prefix"));
  }

  @Test
  @Order(20)
  void selectedBatchPreviewsEffectiveConflictsPreservesMetadataAndRejectsStaleChanges() {
    String system = "test_bulk_grants";
    createSystem(system, false);
    String token = admin();
    var metadata =
        JsonUtils.obj(
            "system",
            system,
            "operation_pattern",
            "gmail.profile.get",
            "effect",
            "deny",
            "quota",
            "31/min",
            "expires_at",
            "2099-01-01T00:00:00Z",
            "note",
            "保留配额与有效期");
    assertEquals(
        200,
        request(HttpMethod.POST, "/admin/api/grants", metadata, token).getStatusCode().value());
    assertEquals(
        200,
        request(
                HttpMethod.POST,
                "/admin/api/grants",
                JsonUtils.obj("system", system, "operation_pattern", "gdrive.*", "effect", "deny"),
                token)
            .getStatusCode()
            .value());
    var body =
        JsonUtils.obj(
            "system",
            system,
            "effect",
            "allow",
            "operations",
            List.of("gmail.profile.get", "gdrive.files.list", "wecom.approvals.submit"));
    var response = request(HttpMethod.POST, "/admin/api/grants/batch/preview", body, token);
    assertEquals(200, response.getStatusCode().value());
    var plan = response.getBody();
    assertEquals(2, ((Number) plan.get("changed")).intValue());
    assertEquals(1, ((Number) plan.get("blocked_count")).intValue());
    assertEquals(1, ((Number) plan.get("sensitive_count")).intValue());
    var conflict =
        JsonUtils.list(plan.get("items")).stream()
            .map(JsonUtils::map)
            .filter(i -> JsonUtils.bool(i.get("blocked")))
            .findFirst()
            .orElseThrow();
    assertEquals(1, JsonUtils.list(conflict.get("blocking_rules")).size());
    assertNotNull(
        JsonUtils.map(JsonUtils.list(conflict.get("blocking_rules")).getFirst()).get("id"));
    assertEquals(2, store.count("SELECT COUNT(*) FROM gateway_grant WHERE system=?", system));
    body.put("revision", plan.get("revision"));
    assertEquals(
        422,
        request(HttpMethod.POST, "/admin/api/grants/batch", body, token).getStatusCode().value());
    body.put("skip_blocked", true);
    assertEquals(
        422,
        request(HttpMethod.POST, "/admin/api/grants/batch", body, token).getStatusCode().value());
    body.put("confirm_sensitive", true);
    assertEquals(
        200,
        request(HttpMethod.POST, "/admin/api/grants/batch", body, token).getStatusCode().value());
    var saved =
        store.one(
            "SELECT * FROM gateway_grant WHERE system=? AND operation_pattern='gmail.profile.get'",
            system);
    assertEquals("allow", saved.get("effect"));
    assertEquals("31/min", saved.get("quota"));
    assertEquals("保留配额与有效期", saved.get("note"));
    assertTrue(saved.get("expires_at").toString().startsWith("2099-01-01"));
    assertEquals(
        0,
        store.count(
            "SELECT COUNT(*) FROM gateway_grant WHERE system=? AND operation_pattern='gdrive.files.list'",
            system));
    assertEquals(
        409,
        request(HttpMethod.POST, "/admin/api/grants/batch", body, token).getStatusCode().value());
    var expired =
        JsonUtils.obj(
            "system",
            system,
            "operation_pattern",
            "gmail.messages.get",
            "effect",
            "allow",
            "expires_at",
            "2001-01-01T00:00:00Z");
    request(HttpMethod.POST, "/admin/api/grants", expired, token);
    var blocked =
        request(
                HttpMethod.POST,
                "/admin/api/grants/batch/preview",
                JsonUtils.obj(
                    "system",
                    system,
                    "effect",
                    "allow",
                    "operations",
                    List.of("gmail.messages.get")),
                token)
            .getBody();
    assertEquals(1, ((Number) blocked.get("blocked_count")).intValue());
    var effective =
        request(HttpMethod.GET, "/admin/api/effective/" + system, null, token).getBody();
    assertTrue(
        JsonUtils.list(effective.get("operations")).stream()
            .map(JsonUtils::map)
            .anyMatch(
                r ->
                    "gdrive.files.list".equals(r.get("operation"))
                        && JsonUtils.str(r, "reason").contains("gdrive.*")));
  }

  @Test
  @Order(21)
  void batchRollsBackAllRulesAndAuditsIfALaterWriteFails() {
    String system = "test_bulk_rollback";
    createSystem(system, false);
    store.insert(
        "gateway_grant",
        JsonUtils.obj(
            "system",
            system,
            "operation_pattern",
            "gmail.profile.get",
            "effect",
            "deny",
            "quota",
            "malformed_legacy_quota"));
    String token = admin();
    var body =
        JsonUtils.obj(
            "system",
            system,
            "effect",
            "allow",
            "operations",
            List.of("gdrive.files.list", "gmail.profile.get"));
    var plan = request(HttpMethod.POST, "/admin/api/grants/batch/preview", body, token).getBody();
    body.put("revision", plan.get("revision"));
    assertEquals(
        422,
        request(HttpMethod.POST, "/admin/api/grants/batch", body, token).getStatusCode().value());
    assertEquals(1, store.count("SELECT COUNT(*) FROM gateway_grant WHERE system=?", system));
    assertEquals(0, store.count("SELECT COUNT(*) FROM gateway_grant_audit WHERE system=?", system));
  }

  @Test
  @Order(22)
  void callerDocumentContainsOnlyCurrentlyAllowedOperationsAndReferencedSchemas() throws Exception {
    String system = "test_consumer_docs";
    String callerKey = createSystem(system, true);
    store.insert(
        "gateway_grant",
        JsonUtils.obj("system", system, "operation_pattern", "gmail.*", "effect", "deny"));
    String token = admin();
    var response = request(HttpMethod.GET, "/admin/api/consumer-openapi/" + system, null, token);
    assertEquals(200, response.getStatusCode().value());
    var spec = response.getBody();
    var paths = JsonUtils.map(spec.get("paths"));
    assertTrue(paths.containsKey("/integrations/gdrive/files/list"));
    assertFalse(paths.keySet().stream().anyMatch(p -> p.contains("/gmail/")));
    assertFalse(paths.containsKey("/integrations/wecom/approvals/submit"));
    var schemas = JsonUtils.map(JsonUtils.map(spec.get("components")).get("schemas"));
    assertFalse(schemas.containsKey("gmail_messages_get"));
    assertFalse(schemas.containsKey("wecom_approvals_submit"));
    assertEquals(system, spec.get("x-cyt-consumer"));
    assertEquals(
        "gdrive.files.list",
        JsonUtils.map(JsonUtils.map(paths.get("/integrations/gdrive/files/list")).get("post"))
            .get("x-cyt-operation"));
    var headers = new HttpHeaders();
    headers.setBearerAuth(token);
    var bundle =
        http.exchange(
            "/admin/api/consumer-package/" + system,
            HttpMethod.GET,
            new HttpEntity<>(null, headers),
            byte[].class);
    assertEquals(200, bundle.getStatusCode().value());
    var names = new HashSet<String>();
    try (var zip =
        new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(bundle.getBody()))) {
      java.util.zip.ZipEntry entry;
      while ((entry = zip.getNextEntry()) != null) {
        names.add(entry.getName());
        String content = new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(content.contains(callerKey));
        if (entry.getName().equals("START_HERE.html")) {
          assertTrue(content.contains("gdrive.files.list"));
          assertFalse(content.contains("/integrations/gmail/"));
          assertFalse(content.contains("wecom.approvals.submit"));
          assertFalse(content.contains("__CYT_OPENAPI__"));
        }
      }
    }
    assertEquals(
        Set.of(
            "START_HERE.html",
            "README.md",
            "openapi.json",
            "sdk/python/cyt_gateway.py",
            "sdk/typescript/index.ts"),
        names);
    request(HttpMethod.POST, "/admin/api/systems/" + system + "/toggle", Map.of(), token);
    assertEquals(
        403,
        request(HttpMethod.GET, "/admin/api/consumer-openapi/" + system, null, token)
            .getStatusCode()
            .value());
  }

  @Test
  @Order(23)
  void ownServicesRetainTheirSourceKindAndRejectUnknownKinds() {
    String token = admin();
    var body =
        JsonUtils.obj(
            "key",
            "internal_fixture",
            "name",
            "内部订单服务",
            "service_kind",
            "internal",
            "base_url",
            "http://127.0.0.1:19099",
            "auth_type",
            "none",
            "enabled",
            false);
    var saved = request(HttpMethod.POST, "/admin/api/modules", body, token);
    assertEquals(200, saved.getStatusCode().value());
    assertEquals(
        "internal",
        store
            .one("SELECT service_kind FROM gateway_module WHERE key='internal_fixture'")
            .get("service_kind"));
    var api =
        request(
            HttpMethod.POST,
            "/admin/api/custom-apis",
            JsonUtils.obj(
                "key",
                "internal_fixture.orders.get",
                "module_key",
                "internal_fixture",
                "name",
                "内部订单查询",
                "method",
                "GET",
                "path",
                "/orders",
                "auth_type",
                "inherit",
                "enabled",
                false),
            token);
    assertEquals(200, api.getStatusCode().value());
    var inherited =
        store.one(
            "SELECT base_url,headers_json,pagination_json FROM gateway_custom_api WHERE key='internal_fixture.orders.get'");
    assertEquals("", inherited.get("base_url"));
    assertEquals("{}", inherited.get("headers_json"));
    body.put("key", "invalid_kind_fixture");
    body.put("service_kind", "anything");
    assertEquals(
        422, request(HttpMethod.POST, "/admin/api/modules", body, token).getStatusCode().value());
    assertEquals(
        0, store.count("SELECT COUNT(*) FROM gateway_module WHERE key='invalid_kind_fixture'"));
  }

  @Test
  void buyerRmaPushIsRegisteredDisabledAndRequiresAnExactGrant() {
    var row = store.one("SELECT * FROM gateway_custom_api WHERE key='cs.buyer.push'");
    assertNotNull(row);
    assertEquals("cs", row.get("module_key"));
    assertEquals(false, row.get("enabled"));
    assertEquals("/api/cs/rma/external/buyer/push", row.get("path"));
    assertEquals("CUSTOM_CS_RMA_BUYER_PUSH_TOKEN", row.get("secret_ref"));
    var provider = store.one("SELECT name,service_kind,enabled FROM gateway_module WHERE key='cs'");
    assertNotNull(provider);
    assertEquals("CS", provider.get("name"));
    assertEquals("internal", provider.get("service_kind"));
    assertEquals(false, provider.get("enabled"));
    assertNull(store.one("SELECT id FROM gateway_module WHERE key='cs_rma'"));
    assertNull(store.one("SELECT id FROM gateway_custom_api WHERE key='cs_rma.buyer.push'"));

    var operation = registry.custom(row);
    var authorization = new AuthorizationService(store, registry);
    assertEquals("/integrations/cs/buyer/push", operation.path());
    assertTrue(operation.sensitive());
    assertEquals("array", operation.schema().path("properties").path("platforms").path("type").asText());
    assertFalse(JsonUtils.bool(authorization.decision(operation,
        List.of(JsonUtils.obj("id", 1, "operation_pattern", "cs.*", "effect", "allow"))).get("allowed")));
    assertTrue(JsonUtils.bool(authorization.decision(operation,
        List.of(JsonUtils.obj("id", 2, "operation_pattern", operation.key(), "effect", "allow"))).get("allowed")));
  }

  @Test
  void internalApiPublicationChecksDraftGrantsAndCredentialsWithoutDispatching() {
    String token = admin();
    String system = "test_internal_publication";
    String callerKey = createSystem(system, true);
    String operation = "publication_fixture.orders.push";
    String reference = "CUSTOM_PUBLICATION_FIXTURE_TOKEN";
    String value = "fixture-secret-for-publication-check";
    var provider = request(HttpMethod.POST, "/admin/api/modules", Map.of(
        "key", "publication_fixture", "name", "发布验证服务", "service_kind", "internal",
        "base_url", "http://127.0.0.1:1", "enabled", false), token);
    assertEquals(200, provider.getStatusCode().value());
    var api = request(HttpMethod.POST, "/admin/api/custom-apis", Map.of(
        "key", operation, "module_key", "publication_fixture", "method", "POST", "path", "/orders",
        "auth_type", "bearer", "secret_ref", reference, "sensitive", true, "enabled", false), token);
    assertEquals(200, api.getStatusCode().value());
    String path = "/admin/api/custom-apis/" + api.getBody().get("id");
    assertEquals(401, request(HttpMethod.GET, path + "/preflight", null, null).getStatusCode().value());

    var before = request(HttpMethod.GET, path + "/preflight", null, token).getBody();
    assertEquals(false, before.get("enabled"));
    assertEquals(false, before.get("can_publish"));
    assertEquals(0, before.get("authorized_count"));
    assertEquals("missing_value", before.get("credential_status"));
    assertEquals(422, request(HttpMethod.POST, path + "/publication", Map.of("enabled", true), token).getStatusCode().value());

    var grant = new LinkedHashMap<String, Object>(Map.of("system", system, "operation", operation, "enabled", true));
    assertEquals(422, request(HttpMethod.POST, "/admin/api/grants/toggle", grant, token).getStatusCode().value());
    grant.put("confirm_sensitive", true);
    assertEquals(200, request(HttpMethod.POST, "/admin/api/grants/toggle", grant, token).getStatusCode().value());
    assertEquals(1, request(HttpMethod.GET, path + "/preflight", null, token).getBody().get("authorized_count"));
    assertEquals(404, request(HttpMethod.POST, "/integrations/publication-fixture/orders/push", Map.of(), callerKey).getStatusCode().value());

    String providerPath = "/admin/api/modules/" + provider.getBody().get("id");
    assertEquals(200, request(HttpMethod.PUT, providerPath, Map.of("enabled", true), token).getStatusCode().value());
    credentials.save("local", Map.of(reference, value), "fixture-admin");
    var ready = request(HttpMethod.GET, path + "/preflight", null, token).getBody();
    assertEquals(true, ready.get("can_publish"));
    assertEquals("configured", ready.get("credential_status"));
    assertFalse(JsonUtils.write(ready).contains(value));
    assertEquals(true, request(HttpMethod.POST, path + "/publication", Map.of("enabled", true), token).getBody().get("enabled"));
    assertEquals(operation, registry.get(operation).key());

    assertEquals(200, request(HttpMethod.PUT, providerPath, Map.of("enabled", false), token).getStatusCode().value());
    assertEquals(false, request(HttpMethod.POST, path + "/publication", Map.of("enabled", false), token).getBody().get("enabled"));
  }

  @Test
  @Order(24)
  void documentationDirectionsStaySeparateAndResponseContractsPersist() {
    String token = admin(), system = "doc_direction_fixture";
    createSystem(system, true);
    request(
        HttpMethod.POST,
        "/admin/api/modules",
        JsonUtils.obj(
            "key",
            "doc_oa_fixture",
            "name",
            "OA 契约演练",
            "service_kind",
            "internal",
            "base_url",
            "http://127.0.0.1:19099",
            "auth_type",
            "none",
            "enabled",
            true),
        token);
    var schema =
        JsonUtils.obj(
            "type",
            "object",
            "properties",
            JsonUtils.obj(
                "employee_id", JsonUtils.obj("type", "string", "description", "OA 成员唯一标识")));
    var body =
        JsonUtils.obj(
            "key",
            "doc_oa_fixture.organization.roster",
            "module_key",
            "doc_oa_fixture",
            "name",
            "花名册契约",
            "method",
            "GET",
            "path",
            "/roster",
            "auth_type",
            "inherit",
            "enabled",
            true,
            "response_schema_json",
            JsonUtils.write(schema));
    assertEquals(
        200,
        request(HttpMethod.POST, "/admin/api/custom-apis", body, token).getStatusCode().value());
    var internal =
        request(
                HttpMethod.GET,
                "/admin/api/consumer-openapi/" + system + "?direction=internal",
                null,
                token)
            .getBody();
    var paths = JsonUtils.map(internal.get("paths"));
    assertEquals(Set.of("/integrations/doc-oa-fixture/organization/roster"), paths.keySet());
    assertTrue(JsonUtils.write(internal).contains("OA 成员唯一标识"));
    assertEquals("internal", internal.get("x-cyt-direction"));
    var third =
        request(
                HttpMethod.GET,
                "/admin/api/consumer-openapi/" + system + "?direction=third_party",
                null,
                token)
            .getBody();
    assertFalse(
        JsonUtils.map(third.get("paths"))
            .containsKey("/integrations/doc-oa-fixture/organization/roster"));
    assertTrue(JsonUtils.map(third.get("paths")).containsKey("/integrations/gdrive/files/list"));
    assertEquals(
        422,
        request(
                HttpMethod.GET,
                "/admin/api/consumer-openapi/" + system + "?direction=unknown",
                null,
                token)
            .getStatusCode()
            .value());
    body.put("key", "doc_oa_fixture.organization.invalid");
    body.put("response_schema_json", "{\"$ref\":\"https://untrusted.example/schema\"}");
    assertEquals(
        422,
        request(HttpMethod.POST, "/admin/api/custom-apis", body, token).getStatusCode().value());
  }

  private void saveGrant(Map<String, Object> grant) {
    var response = request(HttpMethod.POST, "/admin/api/grants", grant, admin());
    assertEquals(200, response.getStatusCode().value(), () -> String.valueOf(response.getBody()));
  }

  private String createSystem(String system, boolean grantAll) {
    store.insert(
        "gateway_system",
        JsonUtils.obj("key", system, "display_name", system, "description", "test"));
    if (grantAll)
      store.insert(
          "gateway_grant",
          JsonUtils.obj(
              "system",
              system,
              "operation_pattern",
              "*",
              "effect",
              "allow",
              "quota",
              "100000/min"));
    String secret = JsonUtils.random(24), prefix = UUID.randomUUID().toString().substring(0, 8);
    store.insert(
        "gateway_system_apikey",
        JsonUtils.obj("system", system, "prefix", prefix, "secret_hash", JsonUtils.sha(secret)));
    return "cyt_" + prefix + "_" + secret;
  }

  @Test
  @Order(1)
  void flywayCreatesRequiredGatewayTablesAndIndexes() {
    var missingTables =
        new TreeSet<>(
            List.of(
                "gateway_admin_audit",
                "gateway_call_log",
                "gateway_callback",
                "gateway_custom_api",
                "gateway_discord_event",
                "gateway_discord_session",
                "gateway_environment",
                "gateway_grant",
                "gateway_grant_audit",
                "gateway_idempotency",
                "gateway_module",
                "gateway_op_category",
                "gateway_op_order",
                "gateway_payment_dispute_closure",
                "gateway_secret",
                "gateway_system",
                "gateway_system_apikey",
                "gateway_wecom_event",
                "gateway_wecom_form",
                "gateway_wecom_submission"));
    for (var row :
        store.rows(
            """
            SELECT table_name
            FROM information_schema.tables
            WHERE table_schema = current_schema() AND table_type = 'BASE TABLE'
            """)) {
      missingTables.remove(JsonUtils.str(row, "table_name"));
    }
    assertTrue(missingTables.isEmpty(), () -> "Missing gateway tables: " + missingTables);

    String countIndex =
        """
        SELECT COUNT(*) FROM pg_indexes
        WHERE schemaname = current_schema() AND tablename = ? AND indexname = ?
        """;
    assertEquals(
        1,
        store.count(countIndex, "gateway_call_log", "ix_calls_system_time"),
        "Missing call log index");
    assertEquals(
        1,
        store.count(
            countIndex, "gateway_payment_dispute_closure", "ix_gateway_payment_dispute_closure_feed"),
        "Missing payment dispute closure feed index");
  }

  @Test
  void requiresAdminSessionAndCallerCredentials() {
    assertEquals(
        401, request(HttpMethod.GET, "/admin/api/systems", null, null).getStatusCode().value());
    assertEquals(
        401,
        request(HttpMethod.POST, "/integrations/gmail/profile/get", Map.of(), null)
            .getStatusCode()
            .value());
    assertEquals(
        401, request(HttpMethod.GET, "/admin/api/meta", null, "bad-jwt").getStatusCode().value());
    assertEquals(
        200,
        request(
                HttpMethod.POST,
                "/admin/api/auth/login",
                JsonUtils.obj("username", "fixture-admin", "password", "fixture-password"),
                null)
            .getStatusCode()
            .value());
  }

  @Test
  void apiKeysDefaultDenyAndRevocation() {
    String key = createSystem("test_deny", false);
    assertEquals(
        403,
        request(HttpMethod.POST, "/integrations/gmail/profile/get", Map.of(), key)
            .getStatusCode()
            .value());
    saveGrant(JsonUtils.obj("system", "test_deny", "operation_pattern", "gmail.profile.get"));
    assertEquals(
        200,
        request(HttpMethod.POST, "/integrations/gmail/profile/get", Map.of(), key)
            .getStatusCode()
            .value());
    var keyRow = store.one("SELECT id FROM gateway_system_apikey WHERE system=?", "test_deny");
    assertEquals(
        200,
        request(HttpMethod.DELETE, "/admin/api/apikeys/" + keyRow.get("id"), null, admin())
            .getStatusCode()
            .value());
    assertEquals(
        401,
        request(HttpMethod.POST, "/integrations/gmail/profile/get", Map.of(), key)
            .getStatusCode()
            .value());
  }

  @Test
  void denyOverridesWildcardAndSensitiveRequiresExactGrant() {
    String key = createSystem("test_grants", true);
    assertEquals(
        403,
        request(
                HttpMethod.POST,
                "/integrations/gcs/objects/delete",
                JsonUtils.obj("path", "fixture.txt"),
                key)
            .getStatusCode()
            .value());
    saveGrant(
        JsonUtils.obj(
            "system", "test_grants", "operation_pattern", "gcs.objects.delete",
            "effect", "allow", "confirm_sensitive", true));
    assertEquals(
        200,
        request(
                HttpMethod.POST,
                "/integrations/gcs/objects/delete",
                JsonUtils.obj("path", "fixture.txt"),
                key)
            .getStatusCode()
            .value());
    saveGrant(
        JsonUtils.obj("system", "test_grants", "operation_pattern", "gmail.*", "effect", "deny"));
    assertEquals(
        403,
        request(HttpMethod.POST, "/integrations/gmail/profile/get", Map.of(), key)
            .getStatusCode()
            .value());
  }

  @Test
  void expiredGrantsAndDisabledSystemsNeverCallUpstream() {
    String key = createSystem("test_expiry", false);
    store.insert(
        "gateway_grant",
        JsonUtils.obj(
            "system",
            "test_expiry",
            "operation_pattern",
            "gmail.*",
            "expires_at",
            Timestamp.from(java.time.Instant.now().minusSeconds(60))));
    assertEquals(
        403,
        request(HttpMethod.POST, "/integrations/gmail/profile/get", Map.of(), key)
            .getStatusCode()
            .value());
    store.update("UPDATE gateway_system SET enabled=false WHERE key='test_expiry'");
    assertEquals(
        403,
        request(HttpMethod.POST, "/integrations/gmail/profile/get", Map.of(), key)
            .getStatusCode()
            .value());
  }

  @Test
  void unknownOperationsAndExtraParametersAreRejected() {
    String key = createSystem("test_params", true);
    assertEquals(
        404,
        request(HttpMethod.POST, "/integrations/arbitrary/path/call", Map.of(), key)
            .getStatusCode()
            .value());
    assertEquals(
        422,
        request(
                HttpMethod.POST,
                "/integrations/gmail/profile/get",
                JsonUtils.obj("unexpected", "value"),
                key)
            .getStatusCode()
            .value());
  }

  @Test
  void shopifyOrderUpdateValidatesContactEmailAtGateway() {
    String key = createSystem("test_shopify_email", true);
    String path = "/integrations/shopify/orders/update";
    var params =
        JsonUtils.obj("order_id", "gid://shopify/Order/1", "email", "buyer+orders@example.com");
    var accepted = request(HttpMethod.POST, path, params, key);
    assertEquals(200, accepted.getStatusCode().value());
    assertEquals(true, JsonUtils.at(accepted.getBody(), "meta.mock"));

    for (String invalid : List.of("", "invalid-email")) {
      params.put("email", invalid);
      var rejected = request(HttpMethod.POST, path, params, key);
      assertEquals(422, rejected.getStatusCode().value());
      assertEquals("invalid_params", JsonUtils.at(rejected.getBody(), "error.type"));
    }

    params.remove("email");
    params.put("note", "fixture");
    assertEquals(200, request(HttpMethod.POST, path, params, key).getStatusCode().value());
  }

  @Test
  void wecomGroupWebhookIsEncryptedAndMaskedInTheCredentialInventory() {
    String name = "WEWORK_GROUP_WEBHOOKS_JSON";
    String path = "/admin/api/environments/local/secrets";
    String token = admin();
    String endpoint = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=" + "fixture-only";
    String mapping = JsonUtils.write(Map.of("cs", Map.of("alerts", endpoint)));
    var save = request(HttpMethod.PUT, path, Map.of("values", Map.of(name, mapping)), token);
    assertEquals(200, save.getStatusCode().value());
    assertEquals(mapping, credentials.raw(name));
    var stored = store.one("SELECT ciphertext FROM gateway_secret WHERE env=? AND name=?", "local", name);
    assertFalse(JsonUtils.str(stored, "ciphertext").contains(endpoint));
    var inventory = request(HttpMethod.GET, path + "?usage=third-party", null, token);
    assertEquals(200, inventory.getStatusCode().value());
    String response = JsonUtils.write(inventory.getBody());
    assertTrue(response.contains(name));
    assertFalse(response.contains("fixture-only"));
    assertFalse(response.contains("webhook/send?key="));
  }

  @Test
  void wecomGroupRequiresAnExactGrantReplaysOnlyMatchingRequestsAndHidesContent() {
    String system = "test_group_bot";
    String key = createSystem(system, true);
    String path = "/integrations/wecom/group/send-text";
    var body = JsonUtils.obj("group", "alerts", "content", "private message",
        "request_id", "group-test-001", "mentioned_list", List.of("Member1"));
    assertEquals(401, request(HttpMethod.POST, path, body, null).getStatusCode().value());
    assertEquals(403, request(HttpMethod.POST, path, body, key).getStatusCode().value());
    saveGrant(JsonUtils.obj(
        "system", system, "operation_pattern", "wecom.group.send_text",
        "effect", "allow", "confirm_sensitive", true));
    var invalid = new LinkedHashMap<>(body);
    invalid.put("content", "群".repeat(700));
    assertEquals(422, request(HttpMethod.POST, path, invalid, key).getStatusCode().value());
    var first = request(HttpMethod.POST, path, body, key);
    assertEquals(200, first.getStatusCode().value());
    assertEquals(true, JsonUtils.at(first.getBody(), "meta.mock"));
    assertEquals("alerts", JsonUtils.at(first.getBody(), "data.group"));
    assertEquals(true, JsonUtils.at(first.getBody(), "data._mock"));
    var replay = request(HttpMethod.POST, path, body, key);
    assertEquals(true, JsonUtils.at(replay.getBody(), "meta.idempotent_replay"));
    body.put("group", "other");
    assertEquals(409, request(HttpMethod.POST, path, body, key).getStatusCode().value());
    logs.flush();
    var records = store.rows(
        "SELECT request_summary, response_summary FROM gateway_call_log WHERE system=? AND operation=?",
        system, "wecom.group.send_text");
    assertFalse(records.isEmpty());
    for (var record : records) {
      assertEquals("", record.get("request_summary"));
      assertEquals("", record.get("response_summary"));
    }
  }

  @Test
  void idempotencyReplaysAndRejectsChangedPayload() {
    String key = createSystem("test_idem", true);
    Map<String, Object> body =
        JsonUtils.obj(
            "template_id",
            "fixture-template",
            "template_roles",
            List.of(
                JsonUtils.obj(
                    "role_name", "Signer", "name", "Fixture", "email", "fixture@example.invalid")));
    HttpHeaders headers = new HttpHeaders();
    headers.setBearerAuth(key);
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.set("Idempotency-Key", "fixture-key");
    var first =
        http.exchange(
            "/integrations/docusign/envelopes/create",
            HttpMethod.POST,
            new HttpEntity<>(body, headers),
            Map.class);
    var second =
        http.exchange(
            "/integrations/docusign/envelopes/create",
            HttpMethod.POST,
            new HttpEntity<>(body, headers),
            Map.class);
    assertEquals(200, first.getStatusCode().value());
    assertEquals(first.getBody().get("data"), second.getBody().get("data"));
    assertEquals(true, JsonUtils.map(second.getBody().get("meta")).get("idempotent_replay"));
    body.put("email_subject", "changed");
    assertEquals(
        409,
        http.exchange(
                "/integrations/docusign/envelopes/create",
                HttpMethod.POST,
                new HttpEntity<>(body, headers),
                Map.class)
            .getStatusCode()
            .value());
  }

  @Test
  void concurrentIdempotencyCreatesOnlyOneClaim() throws Exception {
    String key = createSystem("test_concurrency", true);
    var body =
        JsonUtils.obj(
            "template_id",
            "fixture-template",
            "template_roles",
            List.of(
                JsonUtils.obj(
                    "role_name", "Signer", "name", "Fixture", "email", "fixture@example.invalid")));
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<Integer>> responses = new ArrayList<>();
      for (int i = 0; i < 8; i++)
        responses.add(
            executor.submit(
                () -> {
                  HttpHeaders h = new HttpHeaders();
                  h.setBearerAuth(key);
                  h.setContentType(MediaType.APPLICATION_JSON);
                  h.set("Idempotency-Key", "same-concurrent-key");
                  return http.exchange(
                          "/integrations/docusign/envelopes/create",
                          HttpMethod.POST,
                          new HttpEntity<>(body, h),
                          Map.class)
                      .getStatusCode()
                      .value();
                }));
      for (var r : responses) assertTrue(Set.of(200, 409).contains(r.get()));
    }
    assertEquals(
        1, store.count("SELECT COUNT(*) FROM gateway_idempotency WHERE system='test_concurrency'"));
  }

  @Test
  void publicRoutesRespectExplicitMockAndReadOnlyPolicies() throws Exception {
    String system = "test_contract", key = createSystem(system, true);
    for (var op : registry.operations())
      if (op.sensitive())
        store.insert(
            "gateway_grant",
            JsonUtils.obj("system", system, "operation_pattern", op.key(), "quota", "100000/min"));
    List<Map<String, Object>> cases;
    try (var input = getClass().getResourceAsStream("/operation-cases.json")) {
      cases =
          JsonUtils.MAPPER.readValue(
              input, new com.fasterxml.jackson.core.type.TypeReference<>() {});
    }
    String envelope = null;
    for (var item : cases) {
      String operation = JsonUtils.str(item, "operation");
      var p = new LinkedHashMap<>(JsonUtils.map(item.get("params")));
      if (p.containsKey("envelope_id")) p.put("envelope_id", envelope);
      var response = request(HttpMethod.POST, OperationRegistry.path(operation), p, key);
      if (Set.of("lingxing.refund.create", "lingxing.workorder.add", "lingxing.workorder.audit")
          .contains(operation)) {
        assertEquals(403, response.getStatusCode().value(), operation + ": " + response.getBody());
        assertEquals("forbidden", JsonUtils.map(response.getBody().get("error")).get("type"));
        continue;
      }
      assertEquals(200, response.getStatusCode().value(), operation + ": " + response.getBody());
      assertEquals(true, JsonUtils.map(response.getBody().get("meta")).get("mock"), operation);
      if (operation.equals("docusign.envelopes.create"))
        envelope = JsonUtils.str(JsonUtils.map(response.getBody().get("data")), "envelope_id");
    }
  }

  @Test
  void secretsAreEncryptedAndNeverReturned() {
    String token = admin();
    var response =
        request(
            HttpMethod.PUT,
            "/admin/api/environments/local/secrets",
            JsonUtils.obj(
                "values", JsonUtils.obj("CUSTOM_FIXTURE_TOKEN", "fixture-private-secret")),
            token);
    assertEquals(200, response.getStatusCode().value());
    String ciphertext =
        JsonUtils.str(
            store.one("SELECT ciphertext FROM gateway_secret WHERE name='CUSTOM_FIXTURE_TOKEN'"),
            "ciphertext");
    assertFalse(ciphertext.contains("fixture-private-secret"));
    assertTrue(ciphertext.startsWith("gAAAA"));
    var listed = request(HttpMethod.GET, "/admin/api/environments/local/secrets", null, token);
    assertFalse(JsonUtils.write(listed.getBody()).contains("fixture-private-secret"));
  }

  @Test
  void simulateUsesTheSameAuthorizationPipeline() {
    createSystem("test_simulate", false);
    assertEquals(
        403,
        request(
                HttpMethod.POST,
                "/admin/api/simulate",
                JsonUtils.obj(
                    "system",
                    "test_simulate",
                    "operation",
                    "gmail.profile.get",
                    "params",
                    Map.of()),
                admin())
            .getStatusCode()
            .value());
  }

  @Test
  void monitorAndRegistryEndpointsReturnFrontendContracts() {
    for (String path :
        List.of(
            "meta",
            "platforms",
            "overview",
            "calls",
            "audit",
            "registry",
            "systems",
            "grants",
            "environments",
            "modules",
            "custom-apis",
            "callbacks",
            "credentials",
            "facets",
            "docs",
            "openapi.json")) {
      var response = request(HttpMethod.GET, "/admin/api/" + path, null, admin());
      assertEquals(200, response.getStatusCode().value(), path + ": " + response.getBody());
    }
  }

  @Test
  void customHttpUsesTypedTemplatesAndLocalOnlyAllowlist() {
    String token = admin();
    var module =
        request(
            HttpMethod.POST,
            "/admin/api/modules",
            JsonUtils.obj(
                "key",
                "fixturehttp",
                "name",
                "Fixture HTTP",
                "base_url",
                "http://127.0.0.1:" + port,
                "auth_type",
                "none"),
            token);
    assertEquals(200, module.getStatusCode().value(), JsonUtils.write(module.getBody()));
    var custom =
        request(
            HttpMethod.POST,
            "/admin/api/custom-apis",
            JsonUtils.obj(
                "key",
                "fixturehttp.echo.create",
                "module_key",
                "fixturehttp",
                "base_url",
                "",
                "method",
                "POST",
                "path",
                "/internal/echo",
                "auth_type",
                "inherit",
                "params_schema_json",
                "[{\"name\":\"count\",\"type\":\"integer\",\"required\":true}]",
                "body_template",
                "{\"count\":\"{{params.count}}\"}"),
            token);
    assertEquals(200, custom.getStatusCode().value(), JsonUtils.write(custom.getBody()));
    createSystem("test_custom_denied", false);
    String testPath = "/admin/api/custom-apis/" + custom.getBody().get("id") + "/test";
    assertEquals(
        403,
        request(
                HttpMethod.POST,
                testPath,
                JsonUtils.obj("system", "test_custom_denied", "params", JsonUtils.obj("count", 7)),
                token)
            .getStatusCode()
            .value());
    String key = createSystem("test_custom", true);
    assertEquals(
        200,
        request(
                HttpMethod.POST,
                testPath,
                JsonUtils.obj("system", "test_custom", "params", JsonUtils.obj("count", 7)),
                token)
            .getStatusCode()
            .value());
    var result =
        request(
            HttpMethod.POST,
            "/integrations/fixturehttp/echo/create",
            JsonUtils.obj("count", 7),
            key);
    assertEquals(200, result.getStatusCode().value(), JsonUtils.write(result.getBody()));
    assertEquals(7, JsonUtils.at(result.getBody(), "data.data.body.count"));
  }

  @Test
  void openApiReferencesResolveIntoComponents() {
    var spec = JsonUtils.map(documents.openapi());
    String encoded = JsonUtils.write(spec);
    assertFalse(encoded.contains("#/$defs/"));
    assertTrue(JsonUtils.map(spec.get("paths")).size() >= 82);
  }

  @Test
  void customPagePaginationUsesExistingPythonConfigurationKeys() throws Exception {
    var server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/items",
        exchange -> {
          Map<String, String> query = new HashMap<>();
          for (String pair : exchange.getRequestURI().getRawQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            query.put(parts[0], parts.length > 1 ? parts[1] : "");
          }
          int page = Integer.parseInt(query.getOrDefault("page", "1")),
              size = Integer.parseInt(query.getOrDefault("page_size", "2"));
          List<Object> items = new ArrayList<>();
          for (int i = (page - 1) * size; i < Math.min(page * size, 5); i++)
            items.add(Map.of("id", i));
          byte[] bytes =
              JsonUtils.write(JsonUtils.obj("data", JsonUtils.obj("items", items)))
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
    try {
      String token = admin();
      assertEquals(
          200,
          request(
                  HttpMethod.POST,
                  "/admin/api/modules",
                  JsonUtils.obj(
                      "key",
                      "fixturepage",
                      "base_url",
                      "http://127.0.0.1:" + server.getAddress().getPort(),
                      "auth_type",
                      "none"),
                  token)
              .getStatusCode()
              .value());
      assertEquals(
          200,
          request(
                  HttpMethod.POST,
                  "/admin/api/custom-apis",
                  JsonUtils.obj(
                      "key",
                      "fixturepage.items.list",
                      "module_key",
                      "fixturepage",
                      "base_url",
                      "",
                      "method",
                      "GET",
                      "path",
                      "/items",
                      "auth_type",
                      "inherit",
                      "pagination_json",
                      "{\"mode\":\"page\",\"param\":\"page\",\"size_param\":\"page_size\",\"size\":2,\"start\":1,\"max_pages\":5,\"items_path\":\"data.items\"}"),
                  token)
              .getStatusCode()
              .value());
      String key = createSystem("test_pagination", true);
      var result = request(HttpMethod.POST, "/integrations/fixturepage/items/list", Map.of(), key);
      assertEquals(200, result.getStatusCode().value(), JsonUtils.write(result.getBody()));
      assertEquals(5, JsonUtils.at(result.getBody(), "data.data.count"));
      assertEquals(3, JsonUtils.at(result.getBody(), "data.data.pages"));
      assertEquals(false, JsonUtils.at(result.getBody(), "data.data.truncated"));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void webhookVerifiesRawBytesAndSignsOneForwardingAttempt() throws Exception {
    var delivered = new java.util.concurrent.atomic.AtomicInteger();
    var server =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/callback",
        exchange -> {
          byte[] raw = exchange.getRequestBody().readAllBytes();
          String expected =
              HexFormat.of()
                  .formatHex(
                      JsonUtils.hmac(
                          "fixture-forward-key".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                          raw));
          if (expected.equals(exchange.getRequestHeaders().getFirst("X-Cyt-Signature")))
            delivered.incrementAndGet();
          exchange.sendResponseHeaders(204, -1);
          exchange.close();
        });
    server.start();
    try {
      String token = admin();
      createSystem("test_webhook", false);
      assertEquals(
          200,
          request(
                  HttpMethod.PUT,
                  "/admin/api/environments/local/secrets",
                  JsonUtils.obj(
                      "values",
                      JsonUtils.obj(
                          "DOCUSIGN_HMAC_KEY",
                          "fixture-webhook-key",
                          "CUSTOM_FORWARD_KEY",
                          "fixture-forward-key")),
                  token)
              .getStatusCode()
              .value());
      assertEquals(
          200,
          request(
                  HttpMethod.POST,
                  "/admin/api/callbacks",
                  JsonUtils.obj(
                      "system",
                      "test_webhook",
                      "platform",
                      "docusign",
                      "url",
                      "http://127.0.0.1:" + server.getAddress().getPort() + "/callback",
                      "secret_ref",
                      "CUSTOM_FORWARD_KEY"),
                  token)
              .getStatusCode()
              .value());
      byte[] raw =
          "{ \"event\":\"envelope-completed\", \"data\":{\"envelopeId\":\"fixture-envelope\",\"status\":\"completed\"} }"
              .getBytes(java.nio.charset.StandardCharsets.UTF_8);
      HttpHeaders headers = new HttpHeaders();
      headers.setContentType(MediaType.APPLICATION_JSON);
      headers.set("X-DocuSign-Signature-1", "invalid-signature");
      String path = "/integrations/docusign/webhooks/test_webhook/events";
      assertEquals(
          401,
          http.exchange(path, HttpMethod.POST, new HttpEntity<>(raw, headers), Map.class)
              .getStatusCode()
              .value());
      assertEquals(0, delivered.get());
      headers.set(
          "X-DocuSign-Signature-1",
          Base64.getEncoder()
              .encodeToString(
                  JsonUtils.hmac(
                      "fixture-webhook-key".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                      raw)));
      var response =
          http.exchange(path, HttpMethod.POST, new HttpEntity<>(raw, headers), Map.class);
      assertEquals(200, response.getStatusCode().value(), JsonUtils.write(response.getBody()));
      assertEquals(true, JsonUtils.at(response.getBody(), "forward.delivered"));
      assertEquals(1, delivered.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void logTimestampsUseUtcAndHttpErrorsKeepTheirStatus() {
    String key = createSystem("test_utc", true);
    assertEquals(
        200,
        request(HttpMethod.POST, "/integrations/gmail/profile/get", Map.of(), key)
            .getStatusCode()
            .value());
    logs.flush();
    var row =
        store.one(
            "SELECT called_at FROM gateway_call_log WHERE system='test_utc' ORDER BY id DESC LIMIT 1");
    assertTrue(
        Math.abs(
                java.time.Duration.between(
                        java.time.Instant.parse(row.get("called_at").toString()),
                        java.time.Instant.now())
                    .getSeconds())
            < 30);
    assertEquals(
        404,
        request(HttpMethod.GET, "/admin/api/not-a-real-endpoint", null, admin())
            .getStatusCode()
            .value());
    assertEquals(
        422,
        request(HttpMethod.GET, "/admin/api/calls?page=invalid", null, admin())
            .getStatusCode()
            .value());
  }

  @Test
  void approvalFacadeUsesAliasesExactAuthorizationAndDurableIdempotency() {
    String system = "test_approval", key = createSystem(system, true);
    var bound =
        request(
            HttpMethod.POST,
            "/integrations/wecom/approval-templates/bind",
            JsonUtils.obj(
                "template_id",
                "demo-expense",
                "alias",
                "expense",
                "field_aliases",
                JsonUtils.obj("reason", "Text-01", "amount", "Money-02")),
            key);
    assertEquals(200, bound.getStatusCode().value(), bound.getBody().toString());
    var invalid =
        request(
            HttpMethod.POST,
            "/integrations/wecom/approvals/prepare",
            JsonUtils.obj(
                "template",
                "expense",
                "applicant",
                "fixture-user",
                "fields",
                Map.of("reason", "采购")),
            key);
    assertEquals(false, JsonUtils.map(invalid.getBody().get("data")).get("valid"));
    assertEquals(
        0, store.count("SELECT COUNT(*) FROM gateway_wecom_submission WHERE system=?", system));
    var body =
        JsonUtils.obj(
            "template",
            "expense",
            "applicant",
            "fixture-user",
            "fields",
            JsonUtils.obj("reason", "采购", "amount", "12.30"),
            "request_id",
            "approval-request-001");
    assertEquals(
        403,
        request(HttpMethod.POST, "/integrations/wecom/approvals/submit", body, key)
            .getStatusCode()
            .value());
    saveGrant(
        JsonUtils.obj(
            "system",
            system,
            "operation_pattern",
            "wecom.approvals.submit",
            "confirm_sensitive",
            true,
            "effect",
            "allow",
            "quota",
            "100000/min"));
    var first = request(HttpMethod.POST, "/integrations/wecom/approvals/submit", body, key);
    assertEquals(200, first.getStatusCode().value(), first.getBody().toString());
    String no = JsonUtils.str(JsonUtils.map(first.getBody().get("data")), "approval_no");
    assertTrue(no.startsWith("MOCK-"));
    var replay = request(HttpMethod.POST, "/integrations/wecom/approvals/submit", body, key);
    assertEquals(200, replay.getStatusCode().value());
    assertEquals(true, JsonUtils.map(replay.getBody().get("meta")).get("idempotent_replay"));
    assertEquals(
        1, store.count("SELECT COUNT(*) FROM gateway_wecom_submission WHERE system=?", system));
    var different = new LinkedHashMap<>(body);
    different.put("fields", JsonUtils.obj("reason", "不同的申请", "amount", "50"));
    assertEquals(
        409,
        request(HttpMethod.POST, "/integrations/wecom/approvals/submit", different, key)
            .getStatusCode()
            .value());
    var detail =
        request(
            HttpMethod.POST, "/integrations/wecom/approvals/get", Map.of("approval_no", no), key);
    assertEquals("pending", JsonUtils.map(detail.getBody().get("data")).get("status"));
    var collected =
        request(
            HttpMethod.POST,
            "/integrations/wecom/approvals/collect",
            Map.of("include_details", false),
            key);
    assertEquals(List.of(no), JsonUtils.map(collected.getBody().get("data")).get("approval_nos"));
    String other = createSystem("test_approval_other", true);
    assertEquals(
        404,
        request(
                HttpMethod.POST,
                "/integrations/wecom/approval-templates/get",
                Map.of("template", "expense"),
                other)
            .getStatusCode()
            .value());
    logs.flush();
    var logged =
        store.one(
            "SELECT request_summary FROM gateway_call_log WHERE system=? AND operation='wecom.approvals.submit' AND status='ok' ORDER BY id LIMIT 1",
            system);
    assertFalse(logged.get("request_summary").toString().contains("采购"));
  }

  @Test
  void approvalCallbacksAreVerifiedEncryptedDeduplicatedAndRoutedToTheOwner() throws Exception {
    String source = "test_cb_source", owner = "test_cb_owner", other = "test_cb_unrelated";
    createSystem(source, true);
    createSystem(owner, true);
    createSystem(other, true);
    String aes = Base64.getEncoder().withoutPadding().encodeToString(new byte[32]);
    credentials.save(
        "local",
        Map.of(
            "WEWORK_TEST_CB_SOURCE_CORP_ID",
            "fixture-corp",
            "WEWORK_TEST_CB_SOURCE_APPROVAL_SECRET",
            "fixture-approval-secret",
            "WEWORK_TEST_CB_SOURCE_CALLBACK_TOKEN",
            "fixture-callback-token",
            "WEWORK_TEST_CB_SOURCE_CALLBACK_AES_KEY",
            aes),
        "fixture");
    store.insert(
        "gateway_wecom_submission",
        JsonUtils.obj(
            "env",
            "local",
            "runtime",
            "live",
            "system",
            owner,
            "profile",
            approvalClient.profile(source),
            "approval_no",
            "202611050001",
            "template_id",
            "fixture-template",
            "request_id",
            "callback-owned-001"));
    String plain =
        "<xml><CreateTime>1793836800</CreateTime><Event><![CDATA[sys_approval_change]]></Event><ApprovalInfo><SpNoStr>202611050001</SpNoStr><SpNo>1</SpNo><SpStatus>2</SpStatus><TemplateId>fixture-template</TemplateId></ApprovalInfo></xml>";
    byte[] message = plain.getBytes(java.nio.charset.StandardCharsets.UTF_8),
        receiver = "fixture-corp".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    var content =
        java.nio.ByteBuffer.allocate(20 + message.length + receiver.length)
            .put(new byte[16])
            .putInt(message.length)
            .put(message)
            .put(receiver)
            .array();
    int pad = 32 - content.length % 32;
    byte[] padded = Arrays.copyOf(content, content.length + pad);
    Arrays.fill(padded, content.length, padded.length, (byte) pad);
    var cipher = javax.crypto.Cipher.getInstance("AES/CBC/NoPadding");
    cipher.init(
        javax.crypto.Cipher.ENCRYPT_MODE,
        new javax.crypto.spec.SecretKeySpec(new byte[32], "AES"),
        new javax.crypto.spec.IvParameterSpec(new byte[16]));
    String encrypted = Base64.getEncoder().encodeToString(cipher.doFinal(padded));
    var parts =
        new ArrayList<>(
            List.of("fixture-callback-token", "1793836800", "fixture-nonce", encrypted));
    Collections.sort(parts);
    String signature =
        HexFormat.of()
            .formatHex(
                JsonUtils.digest(
                    "SHA-1",
                    String.join("", parts).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    String path =
        group.cyt.common.core.http.UpstreamHttp.query(
            "http://127.0.0.1:" + port + "/integrations/wecom/webhooks/" + source + "/events",
            JsonUtils.obj(
                "msg_signature", signature, "timestamp", "1793836800", "nonce", "fixture-nonce"));
    var headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_XML);
    var envelope =
        new HttpEntity<>("<xml><Encrypt><![CDATA[" + encrypted + "]]></Encrypt></xml>", headers);
    assertEquals(
        401,
        http.exchange(
                path.replace(signature, "0".repeat(40)), HttpMethod.POST, envelope, String.class)
            .getStatusCode()
            .value());
    for (int i = 0; i < 2; i++) {
      var response = http.exchange(path, HttpMethod.POST, envelope, String.class);
      assertEquals(200, response.getStatusCode().value(), response.getBody());
      assertEquals("success", response.getBody());
    }
    assertEquals(1, store.count("SELECT COUNT(*) FROM gateway_wecom_event WHERE system=?", owner));
    assertEquals(
        0,
        store.count(
            "SELECT COUNT(*) FROM gateway_wecom_event WHERE system IN (?,?)", source, other));
    var row = store.one("SELECT * FROM gateway_wecom_event WHERE system=?", owner);
    assertEquals("202611050001", row.get("approval_no"));
    assertFalse(row.get("payload_ciphertext").toString().contains("202611050001"));
    var decoded = JsonUtils.read(credentials.decrypt(row.get("payload_ciphertext").toString()));
    assertEquals("approved", decoded.get("status"));
    var fakeCallbacks =
        org.mockito.Mockito.mock(group.cyt.common.module.callback.service.CallbackService.class);
    org.mockito.Mockito.when(
            fakeCallbacks.deliver(
                org.mockito.ArgumentMatchers.eq(owner),
                org.mockito.ArgumentMatchers.eq("wecom"),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString()))
        .thenReturn(JsonUtils.obj("delivered", false, "reason", "deliver_failed"));
    var events =
        new group.cyt.common.module.adapter.wecom.approval.WecomApprovalEvents(
            store, approvalClient, credentials, settings, fakeCallbacks);
    store.update(
        "UPDATE gateway_wecom_event SET next_attempt_at=CURRENT_TIMESTAMP,delivery_state='pending' WHERE id=?",
        row.get("id"));
    events.deliverPending();
    var failed = store.one("SELECT * FROM gateway_wecom_event WHERE id=?", row.get("id"));
    assertEquals("pending", failed.get("delivery_state"));
    assertTrue(((Number) failed.get("attempts")).intValue() > 0);
    org.mockito.Mockito.when(
            fakeCallbacks.deliver(
                org.mockito.ArgumentMatchers.eq(owner),
                org.mockito.ArgumentMatchers.eq("wecom"),
                org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString()))
        .thenReturn(JsonUtils.obj("delivered", true));
    store.update(
        "UPDATE gateway_wecom_event SET next_attempt_at=CURRENT_TIMESTAMP WHERE id=?",
        row.get("id"));
    events.deliverPending();
    assertEquals(
        "delivered",
        store
            .one("SELECT delivery_state FROM gateway_wecom_event WHERE id=?", row.get("id"))
            .get("delivery_state"));
    var echo = http.getForEntity(path + "&echostr={echo}", String.class, encrypted);
    assertEquals(plain, echo.getBody());
  }

  @Test
  @Order(99)
  void credentialDisclosureRequiresAdminAndNeverLeaksValuesIntoInventoryOrAudit() {
    String token = admin(), name = "CUSTOM_DISCLOSURE_FIXTURE";
    String value = "fixture-sensitive-value\nsecond-line";
    credentials.save("local", Map.of(name, value), "fixture-admin");
    String path = "/admin/api/environments/local/secrets/" + name + "/reveal";
    assertEquals(
        401,
        request(HttpMethod.POST, path, JsonUtils.obj("action", "view"), null)
            .getStatusCode()
            .value());
    assertEquals(
        401,
        request(HttpMethod.POST, path, JsonUtils.obj("action", "view"), "cyt_invalid_key")
            .getStatusCode()
            .value());
    var viewed = request(HttpMethod.POST, path, JsonUtils.obj("action", "view"), token);
    assertEquals(200, viewed.getStatusCode().value());
    assertEquals(value, viewed.getBody().get("value"));
    assertEquals("no-store", viewed.getHeaders().getCacheControl());
    assertEquals(
        value,
        request(HttpMethod.POST, path, JsonUtils.obj("action", "copy"), token)
            .getBody()
            .get("value"));
    var inventory = request(HttpMethod.GET, "/admin/api/environments/local/secrets", null, token);
    assertFalse(JsonUtils.write(inventory.getBody()).contains("fixture-sensitive-value"));
    var audit =
        store.rows(
            "SELECT action,target,detail FROM gateway_admin_audit WHERE target=? ORDER BY id",
            "local:" + name);
    assertEquals(
        List.of("secrets_view", "secrets_copy"), audit.stream().map(r -> r.get("action")).toList());
    assertFalse(JsonUtils.write(audit).contains("fixture-sensitive-value"));
    assertEquals(
        403,
        request(
                HttpMethod.POST,
                "/admin/api/environments/local/secrets/ADMIN_JWT_SECRET/reveal",
                JsonUtils.obj("action", "view"),
                token)
            .getStatusCode()
            .value());
    store.insert(
        "gateway_environment",
        JsonUtils.obj("key", "disclosure_fixture", "label", "Disclosure fixture"));
    assertEquals(
        404,
        request(
                HttpMethod.POST,
                "/admin/api/environments/disclosure_fixture/secrets/" + name + "/reveal",
                JsonUtils.obj("action", "view"),
                token)
            .getStatusCode()
            .value());
  }

  @Test
  void discordLeaseCheckpointAndInboxDeduplicationUseRealPostgresTransactions() {
    var events = new group.cyt.common.module.adapter.discord.DiscordEvents(store, settings);
    String bot = "987654321098765432", owner = "postgres-fixture";
    assertTrue(events.claim(bot, owner));
    assertFalse(events.claim(bot, "other-owner"));
    events.checkpoint(
        bot, owner, "fixture-session", 1, "wss://gateway.discord.gg", "MESSAGE_CREATE", Map.of());
    events.checkpoint(
        bot, owner, "fixture-session", 1, "wss://gateway.discord.gg", "MESSAGE_CREATE", Map.of());
    assertEquals(1, JsonUtils.list(events.poll(bot, 0, 100, Map.of()).get("items")).size());
    assertThrows(
        IllegalStateException.class,
        () ->
            events.checkpoint(
                bot,
                "other-owner",
                "fixture-session",
                2,
                "wss://gateway.discord.gg",
                "READY",
                Map.of()));
    assertEquals(1L, ((Number) events.session(bot).get("sequence_no")).longValue());
    events.release(bot, owner);
    assertTrue(events.claim(bot, "next-owner"));
  }

  @Test
  @Order(Integer.MAX_VALUE)
  void callLogRetentionPreservesOverviewAcrossBatchesAndExpiresOldDetails() {
    logs.flush();
    String token = admin();
    String purge = "/admin/api/maintenance/purge";
    String overview = "/admin/api/overview?hours=";
    String calls = "/admin/api/calls/";
    String system = "retention_fixture";
    Instant now = Instant.now().truncatedTo(ChronoUnit.HOURS);
    store.update(
        """
        INSERT INTO gateway_call_log
          (trace_id, system, platform, operation, called_at, status, error_type, latency_ms, cost_usd, source)
        VALUES
          ('retention-live', ?, 'retention', 'retention.check', ?, 'ok', NULL, 124, 1.25, 'live'),
          ('retention-keep-error', ?, 'retention', 'retention.check', ?, 'error', 'upstream', 425, 0.5, 'live'),
          ('retention-move-ok-1', ?, 'retention', 'retention.check', ?, 'ok', NULL, 401, 0.25, 'live'),
          ('retention-move-ok-2', ?, 'retention', 'retention.check', ?, 'ok', NULL, 420, 0.25, 'live'),
          ('retention-move-seed', ?, 'retention', 'retention.check', ?, 'ok', NULL, 1451, 0.25, 'seed'),
          ('retention-move-error', ?, 'retention', 'retention.check', ?, 'error', 'upstream', 602, 0.5, 'live'),
          ('retention-drop', ?, 'retention', 'retention.check', ?, 'ok', NULL, 10, 0, 'live')
        """,
        system, Timestamp.from(now.minusSeconds(60)),
        system, Timestamp.from(now.minus(10, ChronoUnit.DAYS)),
        system, Timestamp.from(now.minus(10, ChronoUnit.DAYS)),
        system, Timestamp.from(now.minus(10, ChronoUnit.DAYS)),
        system, Timestamp.from(now.minus(15, ChronoUnit.DAYS)),
        system, Timestamp.from(now.minus(40, ChronoUnit.DAYS)),
        system, Timestamp.from(now.minus(100, ChronoUnit.DAYS)));
    store.update(
        """
        INSERT INTO gateway_call_log_hourly VALUES
        (?, ?, 'retention', 'retention.check', 'live', '', 25, 1, 0, 10, 0)
        """,
        Timestamp.from(now.minus(91, ChronoUnit.DAYS)), system);

    var recentBefore = request(HttpMethod.GET, overview + "24", null, token).getBody().get("overview");
    var monthBefore = request(HttpMethod.GET, overview + "720", null, token).getBody();
    var quarterBefore = request(HttpMethod.GET, overview + "2160", null, token).getBody();
    assertEquals(401, request(HttpMethod.POST, purge, Map.of("dry_run", true), null).getStatusCode().value());
    assertEquals(422, request(HttpMethod.POST, purge, Map.of(), token).getStatusCode().value());
    var preview = request(HttpMethod.POST, purge, Map.of("dry_run", true), token).getBody();
    assertEquals(4, preview.get("expired_success"));
    assertEquals(1, preview.get("expired_failure"));
    assertEquals(1, preview.get("expired_rollups"));
    assertEquals(7, store.count("SELECT COUNT(*) FROM gateway_call_log WHERE system=?", system));
    assertEquals(0, store.count("SELECT COUNT(*) FROM gateway_admin_audit WHERE action='logs_purge'"));

    store.update("""
        ALTER TABLE gateway_call_log_hourly ADD CONSTRAINT reject_retention_fixture
        CHECK (system <> 'retention_fixture') NOT VALID
        """);
    try {
      assertEquals(409, request(HttpMethod.POST, purge, Map.of("confirm", true), token)
          .getStatusCode().value());
      assertEquals(7, store.count("SELECT COUNT(*) FROM gateway_call_log WHERE system=?", system));
      assertEquals(1, store.count("SELECT COUNT(*) FROM gateway_call_log_hourly WHERE system=?", system));
    } finally {
      store.update("ALTER TABLE gateway_call_log_hourly DROP CONSTRAINT reject_retention_fixture");
    }

    var first = request(HttpMethod.POST, purge, Map.of("confirm", true), token).getBody();
    assertEquals(4, first.get("deleted"));
    assertEquals(3, first.get("archived"));
    assertEquals(1, first.get("deleted_rollups"));
    assertEquals(true, first.get("more_pending"));
    var second = request(HttpMethod.POST, purge, Map.of("confirm", true), token).getBody();
    assertEquals(1, second.get("deleted"));
    assertEquals(1, second.get("archived"));
    assertEquals(false, second.get("more_pending"));
    var retry = request(HttpMethod.POST, purge, Map.of("confirm", true), token).getBody();
    assertEquals(0, retry.get("deleted"));
    assertEquals(4, store.count("SELECT SUM(calls) FROM gateway_call_log_hourly WHERE system=?", system));
    assertEquals(2, store.count(
        "SELECT calls FROM gateway_call_log_hourly WHERE system=? AND latency_bucket_ms=425", system));
    assertEquals(4, store.count("SELECT COUNT(*) FROM gateway_admin_audit WHERE action='logs_purge'"));
    assertEquals(1, JsonUtils.list(request(HttpMethod.GET, calls + "retention-keep-error", null, token)
        .getBody().get("items")).size());
    assertEquals(List.of(), request(HttpMethod.GET, calls + "retention-move-ok-1", null, token)
        .getBody().get("items"));

    var recent = request(HttpMethod.GET, overview + "24", null, token).getBody();
    assertEquals(recentBefore, recent.get("overview"));
    assertEquals(false, recent.get("latency_estimated"));
    for (var entry : List.of(Map.entry("720", monthBefore), Map.entry("2160", quarterBefore))) {
      var before = entry.getValue();
      var after = request(HttpMethod.GET, overview + entry.getKey(), null, token).getBody();
      assertEquals(true, after.get("latency_estimated"));
      assertEquals(Instant.parse(after.get("window_start").toString()).truncatedTo(ChronoUnit.HOURS).toString(),
          after.get("window_start"));
      var oldTotals = JsonUtils.map(before.get("overview"));
      var newTotals = JsonUtils.map(after.get("overview"));
      for (String field : List.of("total_calls", "error_count", "seed_calls"))
        assertEquals(oldTotals.get(field), newTotals.get(field), field);
      assertRetentionMetric(oldTotals, newTotals, "success_rate");
      assertRetentionMetric(oldTotals, newTotals, "cost_usd");
      for (String dimension : List.of("system", "platform", "operation")) {
        String key = "by_" + dimension;
        var oldGroup = retentionGroup(before.get(key), dimension);
        var newGroup = retentionGroup(after.get(key), dimension);
        for (String field : List.of("calls", "errors", "avg_latency_ms", "success_rate", "cost_usd"))
          assertRetentionMetric(oldGroup, newGroup, field);
      }
      assertEquals(before.get("series"), after.get("series"));
      assertEquals(
          new HashSet<>(JsonUtils.list(before.get("error_types"))),
          new HashSet<>(JsonUtils.list(after.get("error_types"))));
      assertTrue(JsonUtils.integer(newTotals.get("p95_latency_ms"), -1)
          >= JsonUtils.integer(oldTotals.get("p95_latency_ms"), 0));
    }
  }

  private static Map<String, Object> retentionGroup(Object groups, String dimension) {
    return JsonUtils.list(groups).stream()
        .map(JsonUtils::map)
        .filter(group -> JsonUtils.str(group, dimension).startsWith("retention"))
        .findFirst()
        .orElseThrow();
  }

  private static void assertRetentionMetric(
      Map<String, Object> before, Map<String, Object> after, String field) {
    assertEquals(
        ((Number) before.get(field)).doubleValue(), ((Number) after.get(field)).doubleValue(),
        0.000001, field);
  }

  @AfterAll
  static void cleanup(@Autowired CallLogService logs) throws Exception {
    logs.flush();
    if (jdbcUrl == null) return;
    try (Connection c =
            DriverManager.getConnection(
                BASE + (BASE.endsWith("/") ? "" : "/") + "postgres",
                System.getenv().getOrDefault("TEST_PG_USERNAME", "postgres"),
                System.getenv().getOrDefault("TEST_PG_PASSWORD", ""));
        Statement s = c.createStatement()) {
      if (!DATABASE.matches("cyt_common_check_[a-f0-9]{12}"))
        throw new IllegalStateException("Unexpected test database");
      s.execute("DROP DATABASE " + DATABASE + " WITH (FORCE)");
    }
  }
}
