package group.cyt.common.module.adapter.shopify;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ShopifyLineDiscountTest {
  @Test
  void orderDetailListAndOverflowPagesCarryShopCurrencyAllocationsByLine() {
    for (var query : List.of(ShopifyQuery.ORDER, ShopifyQuery.ORDERS, ShopifyQuery.ORDER_LINES)) {
      var doc = query.document().replaceAll("\\s+", " ");
      assertTrue(doc.contains("originalUnitPriceSet { shopMoney { amount currencyCode } } "
          + "discountAllocations { allocatedAmountSet { shopMoney { amount currencyCode } } }"),
          query.name());
    }
  }
}
