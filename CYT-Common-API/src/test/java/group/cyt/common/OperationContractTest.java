package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.registry.catalog.BuiltinCatalog;
import group.cyt.common.module.registry.controller.RegistryController;
import group.cyt.common.module.registry.service.DocumentationContracts;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class OperationContractTest {
  static Stream<Map<String, Object>> cases() throws Exception {
    List<Map<String, Object>> cases = new ArrayList<>();
    for (String resource :
        List.of("/operation-cases.json", "/business-cases.json", "/discord-cases.json"))
      try (var input = OperationContractTest.class.getResourceAsStream(resource)) {
        cases.addAll(
            JsonUtils.MAPPER.<List<Map<String, Object>>>readValue(
                input, new com.fasterxml.jackson.core.type.TypeReference<>() {}));
      }
    return cases.stream();
  }

  @ParameterizedTest(name = "{index}: Python parameter contract")
  @MethodSource("cases")
  void matchesOriginalPythonNormalization(Map<String, Object> item) throws Exception {
    var registry = new OperationRegistry(mock(GatewayStore.class));
    String key = JsonUtils.str(item, "operation");
    var op = registry.get(key);
    var params = JsonUtils.map(item.get("params"));
    var normalized = registry.validate(op, params);
    if (key.equals("shopify.orders.get") && !params.containsKey("include_fulfillment_origin"))
      assertEquals(false, normalized.remove("include_fulfillment_origin"));
    if (key.equals("shopify.orders.list") && !params.containsKey("confirmations_only"))
      assertEquals(false, normalized.remove("confirmations_only"));
    assertEquals(
        JsonUtils.write(JsonUtils.sorted(item.get("normalized"))),
        JsonUtils.write(JsonUtils.sorted(normalized)),
        key);
  }

  static Stream<String> builtinExampleKeys() {
    return BuiltinCatalog.standard().operationKeys().stream();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("builtinExampleKeys")
  void builtinRequestExamplesPassGatewayValidation(String key) {
    var registry = new OperationRegistry(null);
    var operation = registry.get(key);
    var examples = operation.schema().path("examples");
    assertTrue(examples.isArray() && !examples.isEmpty(), key);
    if (!operation.schema().path("properties").isEmpty())
      assertFalse(examples.get(0).isEmpty(), key);
    for (var example : examples) {
      assertTrue(example.isObject(), key);
      assertFalse(example.toString().toLowerCase(Locale.ROOT).contains("fixture"), key);
      try {
        registry.validate(operation, JsonUtils.map(JsonUtils.parse(example.toString())));
      } catch (GatewayException error) {
        fail(key + " " + error.getMessage() + " " + error.detail, error);
      }
    }
  }

  @Test
  void configuredCsRmaExampleIsUsedByTheRegistryAndOpenApi() {
    var store = mock(GatewayStore.class);
    var registry = new OperationRegistry(store);
    var contracts = new DocumentationContracts(store, registry);
    var params = List.of(
        Map.of("name", "from", "type", "string", "example", "2026-11-01T00:00:00+08:00"),
        Map.of("name", "to", "type", "string", "example", "2026-11-02T00:00:00+08:00"),
        Map.of("name", "platforms", "type", "array", "example", List.of("shopify", "tiktok")),
        Map.of("name", "cursor", "type", "int", "example", 12842),
        Map.of("name", "limit", "type", "int", "example", 50));
    var row = Map.<String, Object>of(
        "key", "cs.rma.list", "name", "查询 CS 售后单", "params_schema_json", JsonUtils.write(params));
    var operation = registry.custom(row);
    var schema = JsonUtils.tree(contracts.describe(operation)).path("schema");
    var example = schema.path("examples").path(0);
    var values = JsonUtils.map(JsonUtils.parse(example.toString()));
    assertEquals(Set.of("from", "to", "platforms", "cursor", "limit"), values.keySet());
    assertEquals(values, registry.validate(operation, values));

    var controller = new RegistryController(registry, store, contracts);
    var spec = JsonUtils.tree(controller.openapiFor(List.of(operation)));
    assertEquals(example, spec.at("/components/schemas/cs_rma_list/examples/0"));
  }

  @Test
  void wecomMessageExamplesCoverEveryDocumentedParameter() {
    var store = mock(GatewayStore.class);
    var registry = new OperationRegistry(store);
    var controller = new RegistryController(registry, store, new DocumentationContracts(store, registry));
    var operations = JsonUtils.list(JsonUtils.map(controller.registry()).get("operations"));

    for (String key : List.of("wecom.messages.send_text", "wecom.messages.send_markdown")) {
      var operation =
          operations.stream()
              .map(JsonUtils::map)
              .filter(item -> key.equals(item.get("key")))
              .findFirst()
              .orElseThrow();
      var schema = JsonUtils.map(operation.get("schema"));
      var examples = JsonUtils.list(schema.get("examples"));
      assertFalse(examples.isEmpty(), key);
      var example = JsonUtils.map(examples.getFirst());
      assertEquals(JsonUtils.map(schema.get("properties")).keySet(), example.keySet(), key);
      assertFalse(JsonUtils.list(example.get("to_users")).isEmpty(), key);
      assertEquals(example, registry.validate(registry.get(key), example), key);
    }
  }

  @Test
  void capabilityReviewCoversBuiltinsAndOnlyRecommendsRegisteredOperations() throws Exception {
    var registry = new OperationRegistry(mock(GatewayStore.class));
    {
      var review = JsonUtils.tree(new RegistryController(registry, null, null).capabilityReview());
      Set<String> keys = new HashSet<>();
      Set<String> depths = Set.of("deep", "enhanced", "basic", "supporting", "test_only");
      Map<String, Integer> counts = new HashMap<>();
      Map<String, String> byKey = new HashMap<>();
      for (var item : review.path("items")) {
        assertTrue(keys.add(item.path("key").asText()), "duplicate review");
        registry.get(item.path("key").asText());
        assertFalse(item.path("current").asText().isBlank());
        assertFalse(item.path("proposal").asText().isBlank());
        String depth = item.path("depth").asText();
        assertTrue(depths.contains(depth), item.path("key").asText());
        counts.merge(depth, 1, Integer::sum);
        byKey.put(item.path("key").asText(), depth);
        assertFalse(item.path("depth_reason").asText().isBlank());
        assertFalse(item.path("remaining_gap").asText().isBlank());
        assertFalse(item.path("evidence").isEmpty());
        for (var source : item.path("evidence")) {
          assertTrue(source.path("path").asText().startsWith("src/main/java/"));
          assertTrue(source.path("line").asInt() > 0);
          assertFalse(source.path("anchor").asText().isBlank());
        }
        for (var recommended : item.path("recommended_operations"))
          registry.get(recommended.asText());
      }
      assertEquals(registry.contract().path("operations").size(), keys.size());
      var summary = review.path("depth_summary");
      assertEquals(keys.size(), summary.path("total").asInt());
      for (String depth : depths)
        assertEquals(
            counts.getOrDefault(depth, 0).intValue(), summary.path("counts").path(depth).asInt());
      assertFalse(summary.path("all_deep").asBoolean(true));
      // A business tag, a recommended replacement, and auto-pagination are different from depth.
      assertEquals("deep", byKey.get("wecom.approvals.submit"));
      assertEquals("basic", byKey.get("wecom.approval_templates.list"));
      assertEquals("enhanced", byKey.get("shopify.orders.collect"));
      assertEquals("enhanced", byKey.get("nas.objects.read_head"));
      assertEquals("supporting", byKey.get("wecom.auth.access_token"));
      assertEquals(4, summary.path("auxiliary_interfaces").size());
    }
  }

  @Test
  void contractAndParameterFixturesComeFromTheSameExport() throws Exception {
    var registry = new OperationRegistry(mock(GatewayStore.class));
    int operations = registry.contract().path("operations").size();
    Set<String> platforms = new HashSet<>();
    registry
        .contract()
        .path("operations")
        .forEach(node -> platforms.add(node.path("platform").asText()));
    Set<String> declared = new HashSet<>();
    registry
        .contract()
        .path("platforms")
        .forEach(node -> declared.add(node.path("platform").asText()));

    assertTrue(operations > 0, "Java 内置目录里没有操作");
    long newNativeOperations = registry.builtinOperations().stream()
        .filter(operation -> operation.platform().equals("tiktok")
            || operation.platform().equals("tencentdocs")
            || operation.key().equals("shopify.disputes.list")
            || operation.key().equals("shopify.orders.tags")
            || operation.key().equals("shopify.orders.holds")
            || operation.key().equals("shopify.orders.release_hold")
            || operation.key().equals("lingxing.product_reviews.list")
            || operation.key().equals("lingxing.orders.fulfillment_origin")
            || operation.key().equals("aliexpress.reviews.list")
            || operation.key().equals("aliexpresscs.resources.list")
            || operation.key().equals("judgeme.reviews.moderate")
            || operation.key().equals("shopify.draft_orders.calculate")
            || operation.key().equals("shopify.draft_orders.shipping_rates")
            || operation.key().startsWith("nas.shares.")
            || operation.key().equals("wecom.directory.search_users")
            || operation.key().startsWith("wecom.portal_bot.")
            || operation.tags().contains("bot")
            || operation.key().equals("wecom.media.upload_image")
            || operation.key().startsWith("wecom.messages.") && operation.tags().contains("idempotency_required")
            || operation.key().equals("wecom.checkin.get_day_data")
            || operation.key().equals("oa.directory.list")
            || operation.platform().equals("portal"))
        .count();
    assertEquals(operations, cases().count() + newNativeOperations, "操作目录与参数夹具条数不一致");
    assertEquals(platforms, declared, "操作引用的平台未在平台清单中声明");
  }
}
