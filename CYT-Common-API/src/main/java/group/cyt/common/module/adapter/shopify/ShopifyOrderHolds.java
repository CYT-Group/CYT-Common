package group.cyt.common.module.adapter.shopify;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/** Shopify holds belong to individual fulfillment orders, not to the parent order. */
record ShopifyOrderHolds(
    String store, BiFunction<String, Map<String, Object>, Map<String, Object>> graphql) {
  private static final Set<String> WRITE_SCOPES = Set.of(
      "write_merchant_managed_fulfillment_orders", "write_third_party_fulfillment_orders",
      "write_marketplace_fulfillment_orders");
  private static final String READ = """
      query OrderHolds($id: ID!) {
        shop { myshopifyDomain }
        currentAppInstallation { accessScopes { handle } }
        order(id: $id) {
          id updatedAt cancelledAt displayFulfillmentStatus
          fulfillmentOrders(first: 100) {
            pageInfo { hasNextPage }
            nodes {
              id status assignedLocation { name }
              fulfillmentHolds { id displayReason reasonNotes heldByApp { title } }
            }
          }
        }
      }
      """;
  // Never omit holdIds. Shopify would release every hold on this fulfillment order.
  private static final String RELEASE = """
      mutation ReleaseOrderHold($id: ID!, $holdIds: [ID!]!) {
        fulfillmentOrderReleaseHold(id: $id, holdIds: $holdIds) {
          fulfillmentOrder {
            id fulfillmentHolds { id }
            order { id updatedAt cancelledAt displayFulfillmentStatus }
          }
          userErrors { code }
        }
      }
      """;

  Map<String, Object> inspect(Map<String, Object> params) {
    var data = graphql.apply(READ, Map.of("id", params.get("order_id")));
    if (!store.equalsIgnoreCase(JsonUtils.str(JsonUtils.map(data.get("shop")), "myshopifyDomain")))
      throw GatewayException.forbidden("Shopify 实际授权店铺与目标店铺不一致");
    var installation = JsonUtils.map(data.get("currentAppInstallation"));
    boolean canRelease = WRITE_SCOPES.stream().anyMatch(scope -> ShopifyStoreAccess.hasScope(installation, scope));
    var order = JsonUtils.map(data.get("order"));
    var snapshot = snapshot(order, params.get("order_id"));
    var connection = JsonUtils.map(order.get("fulfillmentOrders"));
    if (!Boolean.FALSE.equals(JsonUtils.map(connection.get("pageInfo")).get("hasNextPage"))
        || !(connection.get("nodes") instanceof List<?> nodes)) throw incomplete();
    var holds = new ArrayList<Map<String, Object>>();
    for (var node : nodes) {
      var fulfillment = JsonUtils.map(node);
      if (!"ON_HOLD".equals(fulfillment.get("status"))) continue;
      if (!(fulfillment.get("fulfillmentHolds") instanceof List<?> entries)) throw incomplete();
      for (var entry : entries) {
        var hold = JsonUtils.map(entry);
        if (JsonUtils.str(hold, "id").isBlank() || JsonUtils.str(fulfillment, "id").isBlank()
            || JsonUtils.str(hold, "displayReason").isBlank()) throw incomplete();
        holds.add(JsonUtils.obj("fulfillment_order_id", fulfillment.get("id"), "hold_id", hold.get("id"),
            "location", JsonUtils.str(JsonUtils.map(fulfillment.get("assignedLocation")), "name"),
            "app", JsonUtils.str(JsonUtils.map(hold.get("heldByApp")), "title"),
            "reason", hold.get("displayReason"), "notes", JsonUtils.str(hold, "reasonNotes")));
      }
    }
    return JsonUtils.obj("store", store, "mock", false, "order", snapshot, "holds", holds,
        "can_release", canRelease);
  }

  Map<String, Object> release(Map<String, Object> params) {
    if (!Boolean.TRUE.equals(params.get("confirm"))) throw GatewayException.invalid("请先确认解除暂缓");
    var current = inspect(params);
    var order = JsonUtils.map(current.get("order"));
    String fulfillmentId = JsonUtils.str(params, "fulfillment_order_id");
    String holdId = JsonUtils.str(params, "hold_id");
    var result = JsonUtils.obj("store", store, "mock", false, "order", order,
        "fulfillment_order_id", fulfillmentId, "hold_id", holdId, "released", false);
    if (!Boolean.TRUE.equals(current.get("can_release")))
      throw GatewayException.forbidden("Shopify 应用缺少履约单写权限");
    if (order.get("cancelledAt") != null || !order.get("updatedAt").equals(params.get("updated_at"))
        || JsonUtils.list(current.get("holds")).stream().map(JsonUtils::map)
            .noneMatch(hold -> fulfillmentId.equals(hold.get("fulfillment_order_id"))
                && holdId.equals(hold.get("hold_id")))) {
      result.put("code", "changed");
      return result;
    }
    var data = graphql.apply(RELEASE, Map.of("id", fulfillmentId, "holdIds", List.of(holdId)));
    var receipt = JsonUtils.map(data.get("fulfillmentOrderReleaseHold"));
    if (!(receipt.get("userErrors") instanceof List<?> errors)) throw incomplete();
    if (!errors.isEmpty()) {
      result.put("code", "rejected");
      return result;
    }
    var fulfillment = JsonUtils.map(receipt.get("fulfillmentOrder"));
    if (!fulfillmentId.equals(fulfillment.get("id"))
        || !(fulfillment.get("fulfillmentHolds") instanceof List<?> remaining)
        || remaining.stream().map(JsonUtils::map).anyMatch(hold ->
            JsonUtils.str(hold, "id").isBlank() || holdId.equals(hold.get("id")))) throw incomplete();
    result.put("order", snapshot(JsonUtils.map(fulfillment.get("order")), params.get("order_id")));
    result.put("released", true);
    result.put("remaining_on_fulfillment", remaining.size());
    return result;
  }

  private static Map<String, Object> snapshot(Map<String, Object> order, Object expectedId) {
    if (!expectedId.equals(order.get("id")) || !order.containsKey("cancelledAt")
        || JsonUtils.str(order, "updatedAt").isBlank() || JsonUtils.str(order, "displayFulfillmentStatus").isBlank())
      throw incomplete();
    return JsonUtils.obj("id", expectedId, "updatedAt", order.get("updatedAt"),
        "cancelledAt", order.get("cancelledAt"), "displayFulfillmentStatus", order.get("displayFulfillmentStatus"));
  }

  private static GatewayException incomplete() {
    return new GatewayException(502, "upstream_error", "无法完整核对 Shopify 履约单与暂缓记录", false);
  }
}
