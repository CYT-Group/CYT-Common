package group.cyt.common.module.adapter.shopify;

import static org.junit.jupiter.api.Assertions.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.util.*;
import org.junit.jupiter.api.Test;

class ShopifyDraftOrdersTest {
  private static final String STORE = "fixture.myshopify.com";
  private static final String REFERENCE = "20000000-0000-4000-8000-000000000001";
  private static final String EMAIL = "test@example.invalid";
  private static final String DRAFT = "gid://shopify/DraftOrder/10";
  private static final String VERSION = "2026-11-30T02:30:00Z";

  private static Map<String, Object> receipt() {
    return JsonUtils.obj("id",DRAFT,"name","#D10","email",EMAIL,"updatedAt",VERSION,
        "status","OPEN","tags",List.of("cs-draft-"+REFERENCE));
  }

  @Test
  void createSetsVariantPriceFeeShippingCustomerAndRecoveryTag() {
    var service = new ShopifyDraftOrders(STORE,(document, variables) -> {
      assertTrue(document.contains("draftOrderCreate"));
      var input = JsonUtils.map(variables.get("input"));
      assertEquals(List.of("cs-draft-"+REFERENCE),input.get("tags"));
      assertEquals("EUR",input.get("presentmentCurrencyCode"));
      assertEquals("gid://shopify/Customer/7",JsonUtils.at(input,"purchasingEntity.customerId"));
      assertEquals("DE",JsonUtils.at(input,"shippingAddress.countryCode"));
      assertEquals("4.50",JsonUtils.at(input,"shippingLine.priceWithCurrency.amount"));
      var lines=JsonUtils.list(input.get("lineItems"));
      assertEquals("19.95",JsonUtils.at(lines.getFirst(),"priceOverride.amount"));
      assertEquals("gid://shopify/ProductVariant/3",JsonUtils.at(lines.getFirst(),"variantId"));
      assertEquals("3.00",JsonUtils.at(lines.getLast(),"originalUnitPriceWithCurrency.amount"));
      assertEquals(false,JsonUtils.at(lines.getLast(),"requiresShipping"));
      return JsonUtils.obj("draftOrderCreate",JsonUtils.obj("draftOrder",receipt(),"userErrors",List.of()));
    });
    var result = service.create(JsonUtils.obj("reference",REFERENCE,"email",EMAIL,"currency","EUR",
        "address",Map.of("countryCodeV2","DE"),"shipping_price","4.50","customer_id","gid://shopify/Customer/7",
        "items",List.of(Map.of("variant_id","gid://shopify/ProductVariant/3","quantity",2,"unit_price","19.95"),
            Map.of("title","Handling","quantity",1,"unit_price","3.00","requires_shipping",false))));
    assertEquals(DRAFT,JsonUtils.at(result,"draft.id"));
    assertEquals(STORE,JsonUtils.at(result,"store"));
  }

  @Test
  void lookupReturnsOnlyExactEmailAndActiveExactSku() {
    var customer = Map.of("id","gid://shopify/Customer/7","email",EMAIL,"defaultAddress",Map.of("city","Fixture"));
    var good = Map.of("id","gid://shopify/ProductVariant/3","sku","KB-1","product",Map.of("status","ACTIVE"));
    var service = new ShopifyDraftOrders(STORE,(document,variables)-> {
      assertTrue(document.contains("defaultAddress"));
      assertEquals("email:\""+EMAIL+"\"",variables.get("email"));
      assertEquals("sku:\"KB-1\"",variables.get("sku"));
      return JsonUtils.obj("shop",Map.of("currencyCode","EUR"),
          "customers",Map.of("nodes",List.of(customer,Map.of("email","wrong@example.invalid"))),
          "productVariants",Map.of("nodes",List.of(good,
              Map.of("sku","KB-1","product",Map.of("status","ARCHIVED")),
              Map.of("sku","KB-10","product",Map.of("status","ACTIVE")))));
    });
    var result=service.lookup(Map.of("email",EMAIL,"sku","KB-1"));
    assertEquals(customer,JsonUtils.at(result,"customer"));
    assertEquals(List.of(good),JsonUtils.at(result,"variants"));
  }

  @Test
  void catalogSearchesProductsAndPaginatesVariantsInTheSelectedProduct() {
    String product = "gid://shopify/Product/8";
    var active = Map.of("id",product,"title","Fixture keyboard","status","ACTIVE");
    var matching = Map.of("id","gid://shopify/ProductVariant/81","sku","KB-1",
        "displayName","Fixture keyboard - Blue","product",Map.of("id",product,"status","ACTIVE"));
    var unrelated = Map.of("id","gid://shopify/ProductVariant/99","product",
        Map.of("id","gid://shopify/Product/9","status","ACTIVE"));
    var service = new ShopifyDraftOrders(STORE,(document,variables)-> {
      String filter = variables.get("query").toString();
      if (document.contains("DraftCatalogProducts")) {
        assertTrue(filter.contains("title:Fixture*"));
        assertTrue(filter.contains("sku:\"Fixture key\""));
        assertTrue(filter.contains("variant_title:key*"));
        return Map.of("products",Map.of("nodes",List.of(active,Map.of("status","ARCHIVED")),
            "pageInfo",Map.of("hasNextPage",true,"endCursor","next-product")));
      }
      assertTrue(filter.startsWith("product_status:active AND product_id:8"));
      assertTrue(filter.contains("sku:KB-1*"));
      assertEquals("cursor",variables.get("after"));
      return Map.of("shop",Map.of("currencyCode","USD"),
          "productVariants",Map.of("nodes",List.of(matching,unrelated)));
    });
    var products = service.lookup(Map.of("catalog_term","Fixture key"));
    assertEquals(List.of(active),JsonUtils.at(products,"products"));
    assertEquals("next-product",JsonUtils.at(products,"next_cursor"));
    var variants = service.lookup(Map.of("catalog_term","KB-1","catalog_product",product,"catalog_after","cursor"));
    assertEquals(List.of(matching),JsonUtils.at(variants,"catalog_variants"));
    assertEquals("USD",JsonUtils.at(variants,"currency"));
  }

  @Test
  void inspectCanReturnSavedProductLinesWithoutAMutation() {
    var line = Map.of("id","line-1","name","Fixture keyboard","sku","KB-1","quantity",2);
    var saved = receipt();
    saved.put("note","Fixture note");
    saved.put("lineItems",Map.of("nodes",List.of(line)));
    var service = new ShopifyDraftOrders(STORE,(document,variables)-> {
      if (document.contains("query DraftByReference")) {
        assertFalse(document.contains("lineItems"));
        return Map.of("draftOrders",Map.of("nodes",List.of(receipt())));
      }
      assertTrue(document.contains("query DraftDetails"));
      assertTrue(document.contains("note: note2"));
      assertTrue(document.contains("lineItems(first: 100)"));
      assertEquals(DRAFT, variables.get("id"));
      return Map.of("draftOrder",saved);
    });
    var result = service.inspect(Map.of("reference",REFERENCE,"include_lines",true));
    assertEquals(List.of(line),JsonUtils.at(result,"draft.lineItems.nodes"));
    assertEquals("Fixture note",JsonUtils.at(result,"draft.note"));
  }

  @Test
  void copyReadsOriginalCurrencyContactAndCurrentProductQuantity() {
    String original = "gid://shopify/Order/44";
    var data = JsonUtils.obj("id",original,"email",EMAIL,"presentmentCurrencyCode","EUR",
        "shippingAddress",Map.of("city","Berlin"),"lineItems",Map.of("nodes",List.of(
            Map.of("sku","KB-1","currentQuantity",2))));
    var service = new ShopifyDraftOrders(STORE,(document, variables) -> {
      assertTrue(document.contains("query DraftSource"));
      assertTrue(document.contains("currentShippingPriceSet"));
      assertTrue(document.contains("discountedUnitPriceAfterAllDiscountsSet"));
      return Map.of("order",data);
    });
    var result = service.source(Map.of("order_id",original));
    assertEquals("EUR",JsonUtils.at(result,"source.presentmentCurrencyCode"));
    assertEquals("Berlin",JsonUtils.at(result,"source.shippingAddress.city"));
    assertThrows(GatewayException.class,()->service.source(Map.of("order_id","gid://shopify/Order/45")));
  }

  @Test
  void invoiceUsesConfirmedAddressAndPaidUsesCompletedDraftReceipt() {
    var service = new ShopifyDraftOrders(STORE,(document,variables)-> {
      if (document.contains("query DraftBeforeAction")) return Map.of("draftOrder",receipt());
      if (document.contains("draftOrderInvoiceSend")) {
        assertEquals(EMAIL,JsonUtils.at(variables,"email.to"));
        var sent=receipt();sent.put("invoiceSentAt",VERSION);
        return Map.of("draftOrderInvoiceSend",Map.of("draftOrder",sent,"userErrors",List.of()));
      }
      assertTrue(document.contains("paymentPending: false"));
      var paid=receipt();paid.put("order",Map.of("id","gid://shopify/Order/11","displayFinancialStatus","PAID"));
      return Map.of("draftOrderComplete",Map.of("draftOrder",paid,"userErrors",List.of()));
    });
    var args = JsonUtils.obj("draft_id",DRAFT,"reference",REFERENCE,"email",EMAIL,"expected_updated_at",VERSION);
    assertEquals(VERSION,JsonUtils.at(service.finalize("invoice",args),"draft.invoiceSentAt"));
    assertEquals("PAID",JsonUtils.at(service.finalize("complete",args),"draft.order.displayFinancialStatus"));
    args.put("email","another@example.invalid");
    assertThrows(GatewayException.class,()->service.finalize("invoice",args));
    args.put("expected_updated_at","stale");
    assertThrows(GatewayException.class,()->service.finalize("complete",args));
  }
}
