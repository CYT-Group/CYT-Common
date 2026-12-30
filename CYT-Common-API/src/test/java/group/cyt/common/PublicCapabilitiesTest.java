package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.util.*;
import org.junit.jupiter.api.Test;

/** The same checked-in snapshot is asserted by the independent Python runtime. */
class PublicCapabilitiesTest {
  @Test
  void executablePublicCatalogMatchesTheSharedSnapshot() throws Exception {
    var registry = new OperationRegistry(mock(GatewayStore.class));
    JsonNode expected;
    try (var input = getClass().getResourceAsStream("/public-capabilities.json")) {
      expected = JsonUtils.MAPPER.readTree(input);
    }
    Map<String, JsonNode> actual = new TreeMap<>();
    for (var row : registry.contract().path("operations")) {
      String key = row.path("key").asText();
      assertNull(actual.put(key, row), "duplicate operation");
    }
    removeJavaOnlyOperations(actual);
    assertEquals(expected.size(), actual.size());
    for (var item : expected) {
      String key = item.path("key").asText();
      var row = actual.remove(key);
      assertNotNull(row, key);
      for (String field :
          List.of(
              "key",
              "platform",
              "quota",
              "sensitive",
              "idempotent",
              "retry_max",
              "deprecated",
              "tags",
              "path")) assertEquals(item.path(field), row.path(field), key + ":" + field);
      assertEquals(item.path("timeout_s").asDouble(), row.path("timeout_s").asDouble(), key);
      var operationSchema = row.path("schema");
      if (key.equals("docusign.envelopes.create")) {
        operationSchema = operationSchema.deepCopy();
        for (String field : List.of("expected_environment","business_type","business_id","request_id","carbon_copies","reply_to_email","reply_to_name"))
          assertNotNull(((ObjectNode) operationSchema.path("properties")).remove(field));
        assertNotNull(((ObjectNode) operationSchema.at("/$defs/InlineDocument/properties")).remove("document_id"));
        for (String field : List.of("tabs","role_name","client_user_id"))
          assertNotNull(((ObjectNode) operationSchema.at("/$defs/Recipient/properties")).remove(field));
      }
      if (key.equals("shopify.orders.update")) {
        // These optional fields belong to the Java runtime outside the shared Python snapshot.
        operationSchema = operationSchema.deepCopy();
        var email = ((ObjectNode) operationSchema.path("properties")).remove("email");
        assertNotNull(email);
        for (String field : List.of("tags_add", "tags_remove")) {
          var delta = ((ObjectNode) operationSchema.path("properties")).remove(field);
          assertEquals("array", delta.path("type").asText());
          assertEquals(250, delta.path("maxItems").asInt());
          assertEquals(field.equals("tags_add") ? 55 : 255, delta.at("/items/maxLength").asInt());
        }
        assertEquals(
            JsonUtils.tree(Map.of("type", "string", "format", "email", "maxLength", 254)),
            normalize(email, email));
      }
      if (key.equals("wecom.directory.list")) {
        operationSchema = operationSchema.deepCopy();
        var properties = (ObjectNode) operationSchema.path("properties");
        assertNotNull(properties.remove("snapshot"));
        var leaderFlag = properties.remove("include_department_leaders");
        assertNotNull(leaderFlag);
        assertEquals("boolean", leaderFlag.path("type").asText());
      }
      if (key.equals("shopify.refunds.list")) {
        // The Java gateway also accepts batches of Shopify order IDs for CS reconciliation.
        operationSchema = operationSchema.deepCopy();
        var ids = ((ObjectNode) operationSchema.path("properties")).remove("order_ids");
        assertNotNull(ids);
        assertEquals(
            JsonUtils.tree(
                Map.of(
                    "type", "array",
                    "minItems", 1,
                    "maxItems", 25,
                    "uniqueItems", true,
                    "items", Map.of("type", "string", "pattern", "^gid://shopify/Order/[1-9][0-9]*$"))),
            normalize(ids, ids));
      }
      if (key.equals("shopify.orders.list")) {
        operationSchema = operationSchema.deepCopy();
        var only = ((ObjectNode) operationSchema.path("properties")).remove("confirmations_only");
        var last4 = ((ObjectNode) operationSchema.path("properties")).remove("card_last4");
        assertNotNull(last4);
        assertEquals(JsonUtils.tree(Map.of("type", "string", "enum", List.of("include", "only"))),
            normalize(last4, last4));
        assertNotNull(only);
        assertEquals(JsonUtils.tree(Map.of("type", "boolean", "default", false)), normalize(only, only));
      }
      if (key.equals("shopify.orders.get")) {
        operationSchema = operationSchema.deepCopy();
        var extra = (ObjectNode) operationSchema.path("properties");
        assertEquals("boolean", extra.remove("events_only").path("type").asText());
        assertEquals("boolean", extra.remove("include_notice").path("type").asText());
        var billing = extra.remove("include_billing_address");
        assertEquals("boolean", billing.path("type").asText());
        assertFalse(billing.has("default"));
        assertEquals(1024, extra.remove("events_after").path("maxLength").asInt());
        var origin = ((ObjectNode) operationSchema.path("properties")).remove("include_fulfillment_origin");
        var only = ((ObjectNode) operationSchema.path("properties")).remove("fulfillment_origin_only");
        assertEquals("boolean", only.path("type").asText());
        assertNotNull(origin);
        assertEquals("boolean", origin.path("type").asText());
        assertEquals(BooleanNode.FALSE, origin.path("default"));
      }
      String schema =
          JsonUtils.write(
              JsonUtils.sorted(
                  JsonUtils.MAPPER.convertValue(
                      normalize(operationSchema, operationSchema), Object.class)));
      assertEquals(item.path("schema_sha256").asText(), JsonUtils.sha(schema), key + " schema");
    }
    assertTrue(actual.isEmpty());
  }

  private static void removeJavaOnlyOperations(Map<String, JsonNode> actual) {
    var csResources = actual.remove("aliexpresscs.resources.list");
    assertNotNull(csResources, "aliexpresscs.resources.list");
    assertEquals(JsonUtils.tree(List.of("read")), csResources.path("tags"));
    assertTrue(csResources.path("sensitive").asBoolean());
    assertEquals("60/min", csResources.path("quota").asText());
    assertEquals(0, csResources.path("retry_max").asInt(-1));

    // Winit quoting is Java-only. Keep the write contract distinct from both reads.
    for (String key : List.of("winit.products.measurements", "winit.returns.quote_rates")) {
      var read = actual.remove(key);
      assertNotNull(read, key);
      assertEquals(JsonUtils.tree(List.of("read")), read.path("tags"), key);
    }
    var draft = actual.remove("winit.returns.quote_draft");
    assertNotNull(draft, "winit.returns.quote_draft");
    assertEquals(JsonUtils.tree(List.of("write", "danger")), draft.path("tags"));
    assertTrue(draft.path("sensitive").asBoolean());
    assertTrue(draft.path("idempotent").asBoolean());
    assertEquals(0, draft.path("retry_max").asInt(-1));
    var required = JsonUtils.MAPPER.convertValue(draft.at("/schema/required"), List.class);
    assertTrue(required.contains("confirm"));

    for (String key : List.of(
        "judgeme.reviews.moderate",
        "docusign.envelopes.download",
        "docusign.envelopes.recipient_view",
        "wecom.journals.list",
        "wecom.journals.get",
        "wecom.meeting_rooms.list",
        "wecom.meeting_rooms.bookings",
        "wecom.meeting_rooms.book",
        "wecom.meeting_rooms.cancel",
        "wecom.agents.list",
        "wecom.js_sdk.signature",
        "wecom.group.send_text",
        "wecom.group.send_markdown",
        "wecom.group.send_image",
        "wecom.messages.send_textcard",
        "wecom.messages.send_news",
        "wecom.messages.send_image",
        "wecom.messages.send_template_card",
        "wecom.messages.send_mpnews",
        "wecom.media.upload_image",
        "wecom.portal_bot.rooms_list",
        "wecom.portal_bot.room_bookings",
        "wecom.portal_bot.room_book",
        "wecom.portal_bot.room_cancel",
        "tiktok.conversations.list",
        "tiktok.messages.list",
        "tiktok.messages.send",
        "tiktok.orders.list",
        "tiktok.orders.get",
        "tiktok.products.list",
        "tiktok.products.get",
        "tiktok.tracking.get",
        "tiktok.returns.list",
        "shopify.orders.cancel",
        "shopify.orders.holds",
        "shopify.orders.release_hold",
        "shopify.draft_orders.calculate",
        "shopify.draft_orders.shipping_rates",
        "shopify.draft_orders.lookup",
        "shopify.draft_orders.copy_source",
        "shopify.draft_orders.inspect",
        "shopify.draft_orders.create",
        "shopify.draft_orders.update_items",
        "shopify.draft_orders.invoice",
        "shopify.draft_orders.complete",
        "shopify.draft_orders.delete",
        "shopify.disputes.list",
        "shopify.orders.tags",
        "lingxing.product_reviews.list",
        "lingxing.orders.fulfillment_origin",
        "aliexpress.reviews.list",
        "stripe.disputes.closures",
        "stripe.disputes.closure_history",
        "stripe.disputes.order_reference",
        "paypal.disputes.closures",
        "paypal.disputes.document",
        "paypal.disputes.send_message",
        "paypal.disputes.submit_evidence",
        "paypal.disputes.closure_history",
        "nas.objects.upload",
        "nas.objects.thumbnails",
        "nas.folders.create_batch",
        "tencentdocs.oauth.configuration",
        "tencentdocs.oauth.app_token",
        "tencentdocs.oauth.exchange",
        "tencentdocs.oauth.refresh",
        "nas.shares.list",
        "nas.shares.thumbnails",
        "nas.shares.download",
        "wecom.directory.search_users",
        "wecom.checkin.get_day_data",
        "portal.directory.search_users",
        "oa.directory.list",
        "portal.directory.department_leaders",
        "wecom.wedrive.file_list",
        "wecom.wedoc.create_doc",
        "wecom.wedoc.read_content",
        "wecom.wedrive.file_download")) {
      assertNotNull(actual.remove(key), key);
    }
  }

  static JsonNode normalize(JsonNode node, JsonNode root) {
    if (node.isArray()) {
      var result = JsonUtils.MAPPER.createArrayNode();
      node.forEach(item -> result.add(normalize(item, root)));
      return result;
    }
    if (!node.isObject()) return node;
    if (node.has("$ref")) return normalize(root.at(node.path("$ref").asText().substring(1)), root);
    ObjectNode result = JsonUtils.MAPPER.createObjectNode();
    node.fields()
        .forEachRemaining(
            e -> {
              if (!Set.of("title", "description", "examples", "$defs").contains(e.getKey())
                  && !(e.getKey().equals("default") && e.getValue().isNull())) {
                if (Set.of("properties", "patternProperties").contains(e.getKey())) {
                  var properties = JsonUtils.MAPPER.createObjectNode();
                  e.getValue()
                      .fields()
                      .forEachRemaining(
                          p -> properties.set(p.getKey(), normalize(p.getValue(), root)));
                  result.set(e.getKey(), properties);
                } else result.set(e.getKey(), normalize(e.getValue(), root));
              }
            });
    if (result.path("type").isArray()) {
      var types = result.remove("type");
      var branches = JsonUtils.MAPPER.createArrayNode();
      for (var kind : types) {
        ObjectNode branch =
            kind.asText().equals("null") ? JsonUtils.MAPPER.createObjectNode() : result.deepCopy();
        branch.remove("default");
        branch.put("type", kind.asText());
        branches.add(branch);
      }
      var defaultValue = result.get("default");
      result.removeAll();
      result.set("anyOf", branches);
      if (defaultValue != null) result.set("default", defaultValue);
    }
    if (result.path("type").asText().equals("integer")) {
      if (result.has("exclusiveMinimum"))
        result.put("minimum", (long) Math.floor(result.remove("exclusiveMinimum").asDouble()) + 1);
      if (result.has("exclusiveMaximum"))
        result.put("maximum", (long) Math.ceil(result.remove("exclusiveMaximum").asDouble()) - 1);
    }
    if (result.has("required")) {
      List<String> names = new ArrayList<>();
      result.path("required").forEach(n -> names.add(n.asText()));
      Collections.sort(names);
      if (names.isEmpty()) result.remove("required");
      else result.set("required", JsonUtils.tree(names));
    }
    if (result.path("anyOf").isArray()) {
      List<JsonNode> branches = new ArrayList<>();
      result.path("anyOf").forEach(branches::add);
      branches.sort(
          Comparator.comparing(
              n ->
                  JsonUtils.write(
                      JsonUtils.sorted(JsonUtils.MAPPER.convertValue(n, Object.class)))));
      result.set("anyOf", JsonUtils.tree(branches));
    }
    return result;
  }
}
