package group.cyt.common.module.adapter.shopify;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.math.BigDecimal;
import java.util.*;

/** Classify a CS refund only after matching the original payment allocations. */
final class ShopifyRefundReceipt {
  private ShopifyRefundReceipt() {}

  static String status(Map<String, Object> result, Map<String, Object> quote) {
    var refund = JsonUtils.map(result.get("refund"));
    String currency = JsonUtils.str(quote, "currency");
    if (currency.isBlank() || JsonUtils.str(quote, "order_id").isBlank()
        || !Objects.equals(JsonUtils.at(result, "order.id"), quote.get("order_id"))
        || !JsonUtils.str(refund, "id").matches("gid://shopify/Refund/[1-9][0-9]*"))
      throw unresolved("identity");
    try {
      var expected = new BigDecimal(JsonUtils.str(quote, "amount"));
      if (expected.signum() <= 0) throw unresolved("amount");
      boolean credit = "store_credit".equals(quote.get("target"));
      Map<List<String>, BigDecimal> plan = new HashMap<>();
      if (credit) {
        plan.put(List.of("", "shopify_store_credit"), expected);
      } else {
        for (Object row : JsonUtils.list(quote.get("allocations"))) {
          var item = JsonUtils.map(row);
          String parent = JsonUtils.str(item, "parent_id"), gateway = JsonUtils.str(item, "gateway");
          if (parent.isBlank() || gateway.isBlank() || gateway.equals("shopify_store_credit"))
            throw unresolved("allocation");
          plan.merge(List.of(parent, gateway), new BigDecimal(JsonUtils.str(item, "amount")), BigDecimal::add);
        }
      }
      var ids = new HashSet<String>();
      Map<List<String>, BigDecimal> actual = new HashMap<>();
      BigDecimal settled = BigDecimal.ZERO, requested = BigDecimal.ZERO;
      boolean pending = false;
      for (Object row : JsonUtils.list(JsonUtils.at(refund, "transactions.nodes"))) {
        var tx = JsonUtils.map(row);
        String id = JsonUtils.str(tx, "id");
        if (!"REFUND".equals(tx.get("kind")) || !id.matches("gid://shopify/OrderTransaction/[1-9][0-9]*")
            || !ids.add(id)) throw unresolved("transaction");
        var value = amount(tx.get("amountSet"), currency);
        if (value.signum() <= 0) throw unresolved("amount");
        switch (JsonUtils.str(tx, "status")) {
          case "SUCCESS" -> settled = settled.add(value);
          case "PENDING", "AWAITING_RESPONSE" -> pending = true;
          default -> throw unresolved("status");
        }
        requested = requested.add(value);
        String parent = credit ? "" : JsonUtils.str(JsonUtils.map(tx.get("parentTransaction")), "id");
        actual.merge(List.of(parent, JsonUtils.str(tx, "gateway")), value, BigDecimal::add);
      }
      if (requested.compareTo(expected) != 0 || !plan.keySet().equals(actual.keySet())
          || plan.entrySet().stream().anyMatch(p -> p.getValue().compareTo(actual.get(p.getKey())) != 0))
        throw unresolved("allocation");
      var total = amount(refund.get("totalRefundedSet"), currency);
      // Shopify can report only settled funds, or the full requested total while pending.
      if (total.compareTo(settled) != 0 && total.compareTo(expected) != 0)
        throw unresolved("total");
      return pending ? "PENDING" : "SUCCESS";
    } catch (NumberFormatException e) {
      throw unresolved("money");
    }
  }

  private static BigDecimal amount(Object bag, String currency) {
    var money = JsonUtils.map(JsonUtils.map(bag).get("presentmentMoney"));
    if (!currency.equals(money.get("currencyCode"))) throw unresolved("currency");
    var value = new BigDecimal(JsonUtils.str(money, "amount"));
    var shop = JsonUtils.map(JsonUtils.map(bag).get("shopMoney"));
    if (currency.equals(shop.get("currencyCode"))
        && value.compareTo(new BigDecimal(JsonUtils.str(shop, "amount"))) != 0)
      throw unresolved("shop_amount");
    return value;
  }

  private static GatewayException unresolved(String check) {
    return new GatewayException(502, "upstream_error", "Shopify 退款结果待核对 (" + check + ")", false);
  }
}
