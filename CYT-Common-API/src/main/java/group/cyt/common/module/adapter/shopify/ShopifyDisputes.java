package group.cyt.common.module.adapter.shopify;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.util.*;
import java.util.function.BiFunction;

/** Reads the Payments register, or the chargebacks on orders visible to the installed app. */
final class ShopifyDisputes {
  private static final String SCOPES = """
      query CSDisputeScopes {
        shop { myshopifyDomain }
        currentAppInstallation { accessScopes { handle } }
      }
      """;
  private static final String PAYMENTS = """
      query CShopifyPaymentsDisputes($first: Int!, $after: String) {
        shop { myshopifyDomain }
        disputes(first: $first, after: $after, reverse: true) {
          pageInfo { hasNextPage endCursor }
          nodes {
            id legacyResourceId type status initiatedAt finalizedOn evidenceDueBy evidenceSentOn
            amount { amount currencyCode }
            reasonDetails { reason }
            order { id name disputes { id } }
          }
        }
      }
      """;
  private static final String ORDERS = """
      query CSOrderChargebacks($first: Int!, $after: String, $filter: String!, $timeline: String!) {
        shop { myshopifyDomain }
        orders(first: $first, after: $after, query: $filter, reverse: true) {
          pageInfo { hasNextPage endCursor }
          nodes {
            id name paymentGatewayNames
            disputes { id initiatedAs status }
            events(first: 20, query: $timeline) {
              pageInfo { hasNextPage }
              nodes { createdAt ... on BasicEvent { action } }
            }
          }
        }
      }
      """;
  private static final String ORDER_FILTER = """
      chargeback_status:accepted OR chargeback_status:charge_refunded OR chargeback_status:lost
      OR chargeback_status:needs_response OR chargeback_status:prevented
      OR chargeback_status:under_review OR chargeback_status:won
      """.replace('\n', ' ').strip();
  private static final Map<String, String> TERMINAL_EVENTS = Map.of(
      "ACCEPTED", "dispute_accepted", "LOST", "dispute_lost", "WON", "dispute_won",
      "PREVENTED", "dispute_prevented", "CHARGE_REFUNDED", "dispute_charge_refunded");
  private static final String TIMELINE_FILTER = "comments:false (action:dispute_created OR action:dispute_pending OR "
      + String.join(" OR ", new TreeSet<>(TERMINAL_EVENTS.values()).stream().map(s -> "action:" + s).toList())
      + ")";

  private final String store;
  private final BiFunction<String, Map<String, Object>, Map<String, Object>> request;

  ShopifyDisputes(String store, BiFunction<String, Map<String, Object>, Map<String, Object>> request) {
    this.store = store;
    this.request = request;
  }

  Map<String, Object> list(Map<String, Object> params) {
    String mode = JsonUtils.str(params, "mode");
    String after = JsonUtils.str(params, "after");
    int first = params.get("limit") instanceof Number number ? number.intValue() : 25;
    if (mode.isBlank()) mode = authorizedMode();
    boolean payments = mode.equals("payments");
    var variables = JsonUtils.obj("first", first, "after", after.isBlank() ? null : after);
    if (!payments) {
      variables.put("filter", ORDER_FILTER);
      variables.put("timeline", TIMELINE_FILTER);
    }
    var response = request.apply(payments ? PAYMENTS : ORDERS, variables);
    var data = checked(response, payments);
    String field = payments ? "disputes" : "orders";
    var connection = JsonUtils.map(data.get(field));
    if (!(connection.get("nodes") instanceof List<?> nodes)
        || !(JsonUtils.map(connection.get("pageInfo")).get("hasNextPage") instanceof Boolean more))
      throw malformed();
    String next = JsonUtils.str(JsonUtils.map(connection.get("pageInfo")), "endCursor");
    if (more && (nodes.isEmpty() || next.isBlank() || next.equals(after))) throw malformed();
    var items = new ArrayList<Map<String, Object>>();
    for (Object node : nodes) {
      if (payments) items.add(payment(JsonUtils.map(node)));
      else items.addAll(orderDisputes(JsonUtils.map(node)));
    }
    return JsonUtils.obj("store", store, "mode", mode, "items", items, "has_more", more,
        "after", more ? next : null);
  }

  private String authorizedMode() {
    var data = checked(request.apply(SCOPES, Map.of()), false);
    var installed = JsonUtils.map(data.get("currentAppInstallation"));
    if (!(installed.get("accessScopes") instanceof List<?> scopes)) throw malformed();
    var handles = scopes.stream().map(scope -> JsonUtils.str(JsonUtils.map(scope), "handle")).toList();
    if (handles.contains("read_shopify_payments_disputes")) return "payments";
    if (handles.contains("read_orders") || handles.contains("write_orders")) return "orders";
    throw GatewayException.forbidden("Shopify 应用缺少争议或订单读取权限");
  }

  private Map<String, Object> checked(Map<String, Object> response, boolean payments) {
    for (Object entry : JsonUtils.list(response.get("errors"))) {
      var error = JsonUtils.map(entry);
      String code = JsonUtils.str(JsonUtils.map(error.get("extensions")), "code");
      var path = JsonUtils.list(error.get("path"));
      if (payments && code.equals("ACCESS_DENIED") && path.size() >= 4
          && path.get(0).equals("disputes") && path.get(1).equals("nodes")
          && path.get(3).equals("order")) continue; // Older linked orders may require read_all_orders.
      if (code.equals("ACCESS_DENIED")) throw GatewayException.forbidden("Shopify 拒绝读取争议或订单");
      if (code.equals("THROTTLED"))
        throw new GatewayException(429, "rate_limited", "Shopify 争议读取达到限流", true);
      throw malformed();
    }
    var data = JsonUtils.map(response.get("data"));
    if (!store.equalsIgnoreCase(JsonUtils.str(JsonUtils.map(data.get("shop")), "myshopifyDomain")))
      throw malformed();
    return data;
  }

  private static Map<String, Object> payment(Map<String, Object> dispute) {
    String id = JsonUtils.str(dispute, "id");
    var order = JsonUtils.map(dispute.get("order"));
    var summaries = JsonUtils.list(order.get("disputes")).stream()
        .map(value -> JsonUtils.str(JsonUtils.map(value), "id")).toList();
    String legacyId = JsonUtils.str(dispute, "legacyResourceId");
    String alias = summaries.stream()
        .filter(summary -> summary.equals("gid://shopify/OrderDisputeSummary/" + legacyId))
        .findFirst().orElse(summaries.size() == 1 ? summaries.getFirst() : "");
    var item = new LinkedHashMap<>(dispute);
    item.put("order", order.isEmpty() ? null : JsonUtils.obj("id", order.get("id"), "name", order.get("name")));
    if (!id.matches("gid://shopify/ShopifyPaymentsDispute/[0-9]+")
        || JsonUtils.str(dispute, "initiatedAt").isBlank()) throw malformed();
    if (!alias.isBlank()) item.put("summaryId", alias);
    return item;
  }

  private static List<Map<String, Object>> orderDisputes(Map<String, Object> order) {
    var gateways = JsonUtils.list(order.get("paymentGatewayNames"));
    if (gateways.size() != 1 || !String.valueOf(gateways.getFirst()).equalsIgnoreCase("shopify_payments"))
      return List.of();
    if (!(order.get("disputes") instanceof List<?> disputes)) throw malformed();
    var events = JsonUtils.map(order.get("events"));
    if (!(events.get("nodes") instanceof List<?> timeline)
        || !(JsonUtils.map(events.get("pageInfo")).get("hasNextPage") instanceof Boolean more))
      throw malformed();
    // A timeline event does not identify the dispute. Bind it only when there is one
    // dispute on the entire order and a single matching event.
    boolean attributable = disputes.size() == 1 && !more;
    var items = new ArrayList<Map<String, Object>>();
    for (Object value : disputes) {
      var dispute = JsonUtils.map(value);
      String status = JsonUtils.str(dispute, "status");
      String id = JsonUtils.str(dispute, "id");
      if (!id.startsWith("gid://shopify/OrderDisputeSummary/")) throw malformed();
      items.add(JsonUtils.obj("id", id, "status", status, "type", dispute.get("initiatedAs"),
          "order", JsonUtils.obj("id", order.get("id"), "name", order.get("name")),
          "initiatedAt", attributable ? eventTime(timeline, "dispute_created") : null,
          "evidenceSentOn", attributable ? eventTime(timeline, "dispute_pending") : null,
          "finalizedOn", attributable ? eventTime(timeline, TERMINAL_EVENTS.get(status)) : null));
    }
    return items;
  }

  private static Object eventTime(List<?> timeline, String action) {
    if (action == null) return null;
    var matches = timeline.stream().map(JsonUtils::map)
        .filter(event -> action.equals(event.get("action"))).toList();
    return matches.size() == 1 ? matches.getFirst().get("createdAt") : null;
  }

  private static GatewayException malformed() {
    return new GatewayException(502, "upstream_error", "Shopify 争议列表或分页响应不完整", false);
  }
}
