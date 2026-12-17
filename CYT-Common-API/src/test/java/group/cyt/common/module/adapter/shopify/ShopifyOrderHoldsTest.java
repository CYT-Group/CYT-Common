package group.cyt.common.module.adapter.shopify;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ShopifyOrderHoldsTest {
  private static final String STORE = "fixture.myshopify.com";
  private static final String ORDER = "gid://shopify/Order/123";
  private static final String FULFILLMENT = "gid://shopify/FulfillmentOrder/456";
  private static final String HOLD = "gid://shopify/FulfillmentHold/789";
  private static final String OTHER = "gid://shopify/FulfillmentHold/790";
  private static final String VERSION = "2026-12-01T00:00:00Z";
  private final OperationRegistry registry = new OperationRegistry(null);
  private final Map<String, Object> params = JsonUtils.obj(
      "store", STORE, "order_id", ORDER, "updated_at", VERSION, "confirm", true,
      "fulfillment_order_id", FULFILLMENT, "hold_id", HOLD);
  private final Map<String, Object> order = JsonUtils.obj(
      "id", ORDER, "updatedAt", VERSION, "displayFulfillmentStatus", "ON_HOLD", "cancelledAt", null);

  private Map<String, Object> read() {
    var hold = Map.of("id", HOLD, "displayReason", "Other", "reasonNotes", "风险核查",
        "heldByApp", Map.of("title", "Flow"));
    var node = Map.of("id", FULFILLMENT, "status", "ON_HOLD", "fulfillmentHolds",
        List.of(hold, Map.of("id", OTHER, "displayReason", "Inventory")));
    order.put("fulfillmentOrders", Map.of("pageInfo", Map.of("hasNextPage", false), "nodes", List.of(node)));
    return JsonUtils.obj("shop", Map.of("myshopifyDomain", STORE), "order", order,
        "currentAppInstallation", Map.of("accessScopes", List.of(Map.of("handle", "write_merchant_managed_fulfillment_orders"))));
  }

  @Test
  void validatesTargetAndConfirmation() {
    var operation = registry.get("shopify.orders.release_hold");
    assertTrue(registry.get("shopify.orders.holds").readOnly());
    assertFalse(operation.readOnly());
    assertTrue(operation.idempotent());
    assertTrue(operation.tags().contains("idempotency_required"));
    assertEquals(0, operation.retryMax());
    assertEquals(HOLD, registry.validate(operation, params).get("hold_id"));
    for (String key : params.keySet()) {
      var missing = JsonUtils.obj();
      missing.putAll(params);
      missing.remove(key);
      assertThrows(GatewayException.class, () -> registry.validate(operation, missing));
    }
    params.put("hold_id", FULFILLMENT);
    assertThrows(GatewayException.class, () -> registry.validate(operation, params));
  }

  @Test
  void adapterRechecksShopAndOnlyReleasesTheSelectedFlowHold() {
    var credentials = mock(CredentialService.class);
    var http = mock(UpstreamHttp.class);
    when(credentials.resolve("SHOPIFY_STORE", "cs")).thenReturn(STORE);
    when(credentials.resolve("SHOPIFY_API_VERSION", "cs")).thenReturn("2026-07");
    when(credentials.required("SHOPIFY_STORE", "cs")).thenReturn(STORE);
    when(credentials.required("SHOPIFY_ACCESS_TOKEN", "cs")).thenReturn("fixture");
    when(http.object(eq("POST"), anyString(), anyMap(), anyMap())).thenAnswer(call -> {
      Map<String, Object> body = call.getArgument(3);
      if (body.get("query").toString().contains("query OrderHolds")) {
        assertEquals(Map.of("id", ORDER), body.get("variables"));
        return Map.of("data", read());
      }
      assertTrue(body.get("query").toString().contains("holdIds: $holdIds"));
      assertEquals(Map.of("id", FULFILLMENT, "holdIds", List.of(HOLD)), body.get("variables"));
      var receipt = Map.of("id", FULFILLMENT, "order", order, "fulfillmentHolds", List.of(Map.of("id", OTHER)));
      return Map.of("data", Map.of("fulfillmentOrderReleaseHold",
          Map.of("fulfillmentOrder", receipt, "userErrors", List.of())));
    });
    var adapter = new ShopifyAdapter(credentials, http, mock(TestWritePolicy.class));
    var preview = JsonUtils.map(adapter.invoke(registry.get("shopify.orders.holds"),
        Map.of("store", STORE, "order_id", ORDER), "cs"));
    assertEquals(2, JsonUtils.list(preview.get("holds")).size());
    assertEquals("风险核查", JsonUtils.map(JsonUtils.list(preview.get("holds")).getFirst()).get("notes"));
    var operation = registry.get("shopify.orders.release_hold");
    var receipt = JsonUtils.map(adapter.invokeCsOrderWriteback(operation, params, "cs"));
    assertEquals(true, receipt.get("released"));
    assertEquals(1, receipt.get("remaining_on_fulfillment"));
    assertEquals("ON_HOLD", JsonUtils.map(receipt.get("order")).get("displayFulfillmentStatus"));
    assertThrows(GatewayException.class, () -> adapter.invokeCsOrderWriteback(operation, params, "sales"));
    verify(http, times(3)).object(eq("POST"), anyString(), anyMap(), anyMap());
  }

  @Test
  void mismatchesAndMissingAccessNeverDispatch() {
    var data = read();
    var service = new ShopifyOrderHolds(STORE, (document, variables) -> {
      assertFalse(document.contains("mutation"));
      return data;
    });
    for (String field : List.of("updated_at", "hold_id", "fulfillment_order_id")) {
      Object value = params.put(field, "stale");
      assertEquals("changed", service.release(params).get("code"));
      params.put(field, value);
    }
    order.put("cancelledAt", VERSION);
    assertEquals("changed", service.release(params).get("code"));
    order.put("cancelledAt", null);
    data.put("currentAppInstallation", Map.of("accessScopes", List.of(Map.of("handle", "write_orders"))));
    assertThrows(GatewayException.class, () -> service.release(params));
    data.put("shop", Map.of("myshopifyDomain", "different.myshopify.com"));
    assertThrows(GatewayException.class, () -> service.inspect(params));
    params.put("confirm", false);
    assertThrows(GatewayException.class, () -> service.release(params));
  }

  @Test
  void userErrorsOrAnUnconfirmedReleaseCannotReportSuccess() {
    var receipt = JsonUtils.obj("userErrors", List.of(Map.of("code", "DENIED")));
    var service = new ShopifyOrderHolds(STORE, (document, variables) ->
        document.contains("mutation") ? Map.of("fulfillmentOrderReleaseHold", receipt) : read());
    assertEquals(false, service.release(params).get("released"));
    receipt.put("userErrors", List.of());
    assertThrows(GatewayException.class, () -> service.release(params));
    receipt.put("fulfillmentOrder", Map.of("id", FULFILLMENT, "order", order,
        "fulfillmentHolds", List.of(Map.of("id", HOLD))));
    assertThrows(GatewayException.class, () -> service.release(params));
  }
}
