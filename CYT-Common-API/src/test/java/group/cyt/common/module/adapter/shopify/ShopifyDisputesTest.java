package group.cyt.common.module.adapter.shopify;

import static org.junit.jupiter.api.Assertions.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.util.*;
import org.junit.jupiter.api.Test;

class ShopifyDisputesTest {
  private static final String STORE = "fixture.myshopify.com";

  @Test
  void productionRegistryRoutesTheReadOnlyOperation() {
    var registry = new OperationRegistry(null);
    var operation = registry.get("shopify.disputes.list");
    assertTrue(operation.readOnly());
    assertEquals(25, registry.validate(operation, Map.of("store", STORE)).get("limit"));
    assertThrows(
        GatewayException.class,
        () -> registry.validate(operation, Map.of("store", "untrusted.example")));
  }

  private Map<String, Object> data(String field, Object value) {
    return JsonUtils.obj("data", JsonUtils.obj("shop", Map.of("myshopifyDomain", STORE), field, value));
  }

  private Map<String, Object> connection(List<?> nodes) {
    return JsonUtils.obj("nodes", nodes, "pageInfo", Map.of("hasNextPage", false));
  }

  @Test
  void orderScopeReadsExactEventTimesWithoutAssigningAnAmbiguousTimeline() {
    var one = order(List.of(summary(1)));
    var ambiguous = order(List.of(summary(2), summary(3)));
    var adapter = new ShopifyDisputes(STORE, (query, vars) -> {
      if (query.contains("currentAppInstallation"))
        return data("currentAppInstallation", Map.of("accessScopes", List.of(Map.of("handle", "read_orders"))));
      assertTrue(vars.get("filter").toString().contains("chargeback_status:lost"));
      return data("orders", connection(List.of(one, ambiguous)));
    });
    var result = adapter.list(Map.of("limit", 25));
    assertEquals("orders", result.get("mode"));
    var items = JsonUtils.list(result.get("items"));
    assertEquals(3, items.size());
    assertEquals("2026-11-05T04:21:43Z", JsonUtils.map(items.getFirst()).get("initiatedAt"));
    assertEquals("2026-11-20T05:08:00Z", JsonUtils.map(items.getFirst()).get("finalizedOn"));
    assertNull(JsonUtils.map(items.get(1)).get("initiatedAt"));
    assertNull(JsonUtils.map(items.get(2)).get("finalizedOn"));
  }

  @Test
  void nativeModePreservesHistoricalDisputeWhenTheLinkedOrderIsUnavailable() {
    var dispute = JsonUtils.obj("id", "gid://shopify/ShopifyPaymentsDispute/42",
        "initiatedAt", "2025-11-12T04:21:43Z", "order", null);
    var adapter = new ShopifyDisputes(STORE, (query, vars) -> {
      assertEquals("older", vars.get("after"));
      var payload = data("disputes", connection(List.of(dispute)));
      payload.put("errors", List.of(JsonUtils.obj("path", List.of("disputes", "nodes", 0, "order"),
          "extensions", Map.of("code", "ACCESS_DENIED"))));
      return payload;
    });
    var result = adapter.list(Map.of("mode", "payments", "after", "older"));
    assertEquals("payments", result.get("mode"));
    assertNull(JsonUtils.map(JsonUtils.list(result.get("items")).getFirst()).get("order"));
  }

  @Test
  void refusedPaymentsReadDoesNotLookLikeAnEmptyPage() {
    var adapter = new ShopifyDisputes(STORE, (query, vars) -> Map.of("errors",
        List.of(JsonUtils.obj("path", List.of("disputes"), "extensions", Map.of("code", "ACCESS_DENIED")))));
    var error = assertThrows(GatewayException.class, () -> adapter.list(Map.of("mode", "payments")));
    assertEquals(403, error.status);
  }

  private Map<String, Object> order(List<?> disputes) {
    return JsonUtils.obj("id", "gid://shopify/Order/3", "name", "#TEST",
        "paymentGatewayNames", List.of("shopify_payments"), "disputes", disputes,
        "events", connection(List.of(
            Map.of("action", "dispute_created", "createdAt", "2026-11-05T04:21:43Z"),
            Map.of("action", "dispute_lost", "createdAt", "2026-11-20T05:08:00Z"))));
  }

  private Map<String, Object> summary(int id) {
    return Map.of("id", "gid://shopify/OrderDisputeSummary/" + id, "initiatedAs", "CHARGEBACK", "status", "LOST");
  }
}
