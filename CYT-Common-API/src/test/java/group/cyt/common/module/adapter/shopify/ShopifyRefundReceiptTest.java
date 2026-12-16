package group.cyt.common.module.adapter.shopify;

import static org.junit.jupiter.api.Assertions.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.util.*;
import org.junit.jupiter.api.Test;

class ShopifyRefundReceiptTest {
  private static Map<String, Object> money(String amount) {
    var m = Map.of("amount", amount, "currencyCode", "USD");
    return Map.of("shopMoney", m, "presentmentMoney", m);
  }
  private final String order = "gid://shopify/Order/3", parent = "gid://shopify/OrderTransaction/1";
  private final Map<String, Object> quote = JsonUtils.obj("order_id", order, "target", "original",
      "currency", "USD", "amount", "20.00", "allocations",
      List.of(Map.of("gateway", "paypal", "parent_id", parent, "amount", "20.00")));
  private Map<String, Object> tx(String id, String state, String amount) {
    return JsonUtils.obj("id", "gid://shopify/OrderTransaction/" + id, "kind", "REFUND",
        "parentTransaction", Map.of("id", parent), "status", state, "gateway", "paypal", "amountSet", money(amount));
  }
  private Map<String, Object> result(String total, List<?> txs) {
    return JsonUtils.obj("order", Map.of("id", order), "refund",
        JsonUtils.obj("id", "gid://shopify/Refund/4", "totalRefundedSet", money(total),
            "transactions", Map.of("nodes", txs)));
  }
  @Test void zeroSettledOrSplitPaymentsStayPending() {
    assertEquals("PENDING", ShopifyRefundReceipt.status(result("0", List.of(tx("2","PENDING","20"))), quote));
    assertEquals("PENDING", ShopifyRefundReceipt.status(result("9", List.of(
        tx("2","SUCCESS","9"), tx("3","AWAITING_RESPONSE","11"))), quote));
  }
  @Test void mismatchesNeverBecomeAccepted() {
    var wrong = tx("2","PENDING","20");
    wrong.put("parentTransaction", Map.of("id", "other"));
    for (var input : List.of(result("0",List.of(wrong)),result("0",List.of(tx("2","PENDING","19"))),
        result("0",List.of(tx("2","PENDING","10"),tx("2","PENDING","10"))),
        result("0",List.of(tx("2","SUCCESS","20"))),result("0",List.of()))) {
      var error = assertThrows(GatewayException.class, () -> ShopifyRefundReceipt.status(input, quote));
      assertEquals(502, error.status);
      assertFalse(error.retryable);
    }
  }
}
