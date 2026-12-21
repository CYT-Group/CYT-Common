package group.cyt.common.module.adapter.shopify;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ShopifyLineDiscountTest {
  @Test
  void detailAndOverflowCarryCheckoutPricesAndDiscountsAlongsideShopMoney() {
    var shop = "shopMoney { amount currencyCode }";
    var checkout = "presentmentMoney { amount currencyCode }";
    for (var query : List.of(ShopifyQuery.ORDER, ShopifyQuery.ORDERS, ShopifyQuery.ORDER_LINES)) {
      var doc = query.document().replaceAll("\\s+", " ");
      var money = query == ShopifyQuery.ORDERS ? shop : shop + " " + checkout;
      assertTrue(doc.contains("originalUnitPriceSet { " + money + " }"), query.name());
      assertTrue(doc.contains("discountAllocations { allocatedAmountSet { " + money + " } }"), query.name());
    }
    assertTrue(ShopifyQuery.ORDER.document().contains("totalPriceSet { " + shop + " " + checkout + " }"));
  }
}
