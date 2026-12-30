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

  /** 试算复用商品改价、原客户、新邮箱和运费，返回 Shopify 原始含税总额且不创建草稿。 */
  @Test
  void calculateUsesDraftInputsWithoutWriting() {
    var prices = JsonUtils.obj("totalTaxSet", "0.51", "totalPriceSet", "6.51");
    var service = new ShopifyDraftOrders(STORE, (document, variables) -> {
      assertTrue(document.contains("draftOrderCalculate(input: $input)"));
      assertTrue(document.contains("totalTaxSet { presentmentMoney"));
      assertFalse(document.contains("draftOrderCreate"));
      assertEquals("US", JsonUtils.at(variables, "input.shippingAddress.countryCode"));
      assertEquals("0", JsonUtils.at(variables, "input.shippingLine.priceWithCurrency.amount"));
      assertEquals(EMAIL, JsonUtils.at(variables, "input.email"));
      assertEquals("gid://shopify/Customer/7", JsonUtils.at(variables, "input.purchasingEntity.customerId"));
      var line = JsonUtils.list(JsonUtils.at(variables, "input.lineItems")).getFirst();
      assertEquals("6", JsonUtils.at(line, "priceOverride.amount"));
      return Map.of("draftOrderCalculate", Map.of("calculatedDraftOrder", prices, "userErrors", List.of()));
    });
    var params = JsonUtils.obj("currency", "USD", "email", EMAIL, "customer_id", "gid://shopify/Customer/7",
        "address", Map.of("countryCodeV2", "US"), "shipping_price", "0",
        "items", List.of(Map.of("variant_id", "gid://shopify/ProductVariant/3", "quantity", 1, "unit_price", "6")));
    assertEquals(prices, JsonUtils.at(service.calculate(params), "prices"));
    var rejected = new ShopifyDraftOrders(STORE, (document, variables) -> Map.of("draftOrderCalculate",
        Map.of("userErrors", List.of(Map.of("field", List.of("shippingAddress"))))));
    assertThrows(GatewayException.class, () -> rejected.calculate(params));
  }

  /** 整单免税不更改原商品的计税属性，重新启用时明确向 Shopify 提交 false。 */
  @Test
  void draftTaxChoiceAppliesToQuotesAndWrites() {
    var stored = receipt();
    stored.put("taxExempt", true);
    stored.put("presentmentCurrencyCode", "USD");
    stored.put("lineItems", Map.of("nodes", List.of(Map.of("variant", Map.of("id", "gid://shopify/ProductVariant/8"),
        "id", "gid://shopify/DraftOrderLineItem/15", "uuid", REFERENCE, "quantity", 1))));
    var inputs = new ArrayList<Map<String, Object>>();
    var service = new ShopifyDraftOrders(STORE, (document, variables) -> {
      if (!document.contains("draftOrderCalculate")) {
        assertTrue(document.contains("taxExempt"));
      }
      if (document.contains("query Draft")) {
        return Map.of("draftOrder", stored);
      }
      inputs.add(JsonUtils.map(variables.get("input")));
      if (document.contains("draftOrderCalculate")) {
        assertFalse(document.contains("taxExempt"));
        return Map.of("draftOrderCalculate", Map.of("calculatedDraftOrder", Map.of("taxesIncluded", false)));
      }
      String operation = document.contains("draftOrderCreate") ? "draftOrderCreate" : "draftOrderUpdate";
      return Map.of(operation, Map.of("draftOrder", stored, "userErrors", List.of()));
    });
    var params = JsonUtils.obj("currency", "USD", "reference", REFERENCE, "email", EMAIL, "tax_exempt", true,
        "items", List.of(Map.of("title", "Fee", "quantity", 1, "unit_price", "6", "taxable", true)));
    service.calculate(params);
    service.create(params);
    assertEquals(true, inputs.getFirst().get("taxExempt"));
    assertEquals(true, inputs.get(1).get("taxExempt"));
    assertEquals(true, JsonUtils.at(inputs.get(1), "lineItems.0.taxable"));
    var details = service.inspect(Map.of("reference", REFERENCE, "draft_id", DRAFT, "include_lines", true));
    assertEquals(true, JsonUtils.at(details, "draft.taxExempt"));
    var token = JsonUtils.at(details, "edit_token");
    var edit = JsonUtils.obj("draft_id", DRAFT, "reference", REFERENCE, "expected_edit_token", token,
        "changes", List.of(), "tax_exempt", false);
    service.calculate(edit);
    service.updateItems(edit);
    assertEquals(false, inputs.get(2).get("taxExempt"));
    assertEquals(Map.of("taxExempt", false), inputs.get(3));
    var invoice = JsonUtils.obj("reference", REFERENCE, "draft_id", DRAFT, "email", EMAIL,
        "expected_updated_at", VERSION, "expected_tax_exempt", false);
    assertThrows(GatewayException.class, () -> service.finalize("invoice", invoice));
    assertEquals(4, inputs.size());
  }

  /** 联系方式单独修改时，试算复用原商品和运费，保存只写同一草稿上的邮箱与地址。 */
  @Test
  void quoteAndUpdateContactsOnSameDraft() {
    var stored = receipt();
    stored.put("customer", Map.of("id", "gid://shopify/Customer/7", "email", EMAIL));
    stored.put("presentmentCurrencyCode", "USD");
    stored.put("shippingLine", Map.of("title", "Standard", "originalPriceSet",
        Map.of("presentmentMoney", Map.of("currencyCode", "USD", "amount", "3"))));
    stored.put("lineItems", Map.of("nodes", List.of(Map.of("variant", Map.of("id", "gid://shopify/ProductVariant/8"),
        "id", "gid://shopify/DraftOrderLineItem/15", "uuid", REFERENCE, "quantity", 2))));
    var service = new ShopifyDraftOrders(STORE, (document, variables) -> {
      if (document.contains("query Draft")) {
        return Map.of("draftOrder", stored);
      }
      assertEquals("other@example.invalid", JsonUtils.at(variables, "input.email"));
      assertEquals("US", JsonUtils.at(variables, "input.shippingAddress.countryCode"));
      assertTrue(document.contains("totalTaxSet"));
      if (document.contains("draftOrderCalculate")) {
        assertEquals("3", JsonUtils.at(variables, "input.shippingLine.priceWithCurrency.amount"));
        assertEquals("gid://shopify/Customer/7", JsonUtils.at(variables, "input.purchasingEntity.customerId"));
        assertEquals(2, JsonUtils.at(variables, "input.lineItems.0.quantity"));
        return Map.of("draftOrderCalculate", Map.of("calculatedDraftOrder", Map.of("taxesIncluded", true)));
      }
      assertEquals(DRAFT, variables.get("id"));
      assertEquals(Set.of("email", "shippingAddress"), JsonUtils.map(variables.get("input")).keySet());
      return Map.of("draftOrderUpdate", Map.of("draftOrder", stored, "userErrors", List.of()));
    });
    var args = JsonUtils.obj("reference", REFERENCE, "draft_id", DRAFT, "include_lines", true);
    Object token = JsonUtils.at(service.inspect(args), "edit_token");
    var params = JsonUtils.obj("draft_id", DRAFT, "reference", REFERENCE, "expected_edit_token", token,
        "changes", List.of(), "email", "other@example.invalid",
        "address", Map.of("countryCodeV2", "US", "address1", "Test", "city", "City"));
    assertEquals(true, JsonUtils.at(service.calculate(params), "prices.taxesIncluded"));
    assertEquals(DRAFT, JsonUtils.at(service.updateItems(params), "draft.id"));
    stored.put("invoiceSentAt", VERSION);
    assertThrows(GatewayException.class, () -> service.updateItems(params));
  }

  @Test
  void shippingRatesAreReadOnlyAndUseDestination() {
    var service = new ShopifyDraftOrders(STORE, (document, variables) -> {
      assertTrue(document.contains("draftOrderAvailableDeliveryOptions"));
      assertFalse(document.contains("mutation"));
      assertEquals("US", JsonUtils.at(variables, "input.shippingAddress.countryCode"));
      assertEquals("US", JsonUtils.at(variables, "input.marketRegionCountryCode"));
      assertFalse(JsonUtils.map(variables.get("input")).containsKey("tags"));
      return JsonUtils.obj("draftOrderAvailableDeliveryOptions", JsonUtils.obj("availableShippingRates",
          List.of(Map.of("title", "Standard", "price", Map.of("amount", "5.00", "currencyCode", "USD")))));
    });
    var result = service.shippingRates(JsonUtils.obj("currency", "USD", "address", Map.of("countryCodeV2","US"),
        "items", List.of(Map.of("variant_id", "gid://shopify/ProductVariant/3", "quantity", 1))));
    assertEquals(1, JsonUtils.list(JsonUtils.map(result).get("rates")).size());
  }

  private static Map<String, Object> receipt() {
    return JsonUtils.obj("id",DRAFT,"name","#D10","email",EMAIL,"updatedAt",VERSION,
        "status","OPEN","tags",List.of("cs-draft-"+REFERENCE));
  }

  @Test
  void draftTagsPreserveReferenceAndRejectOtherTrackingIds() {
    var service = new ShopifyDraftOrders(STORE, (document, variables) -> {
      assertEquals(List.of("cs-draft-" + REFERENCE, "VIP", "Support"),
          JsonUtils.map(variables.get("input")).get("tags"));
      return JsonUtils.obj("draftOrderCreate", JsonUtils.obj("draftOrder", receipt(), "userErrors", List.of()));
    });
    var input = JsonUtils.obj("reference", REFERENCE, "email", EMAIL, "currency", "EUR",
        "items", List.of(Map.of("variant_id", "gid://shopify/ProductVariant/3", "quantity", 1)),
        "tags", List.of("VIP", "Support"));
    service.create(input);
    for (String tag : List.of("CS-Draft-other", "a,b", "vip", " ")) {
      input.put("tags", List.of("VIP", tag));
      assertThrows(GatewayException.class, () -> service.create(input));
    }
  }

  @Test
  void draftDiscountAndNamedShippingUsePresentmentCurrency() {
    var request = JsonUtils.obj("reference", REFERENCE, "email", EMAIL, "currency", "EUR",
        "items", List.of(Map.of("variant_id", "gid://shopify/ProductVariant/3", "quantity", 1)),
        "shipping_title", "Express", "shipping_price", "0", "discount_type", "FIXED_AMOUNT", "discount_value", "1.25");
    var service = new ShopifyDraftOrders(STORE, (document, variables) -> {
      var input = variables.get("input");
      assertEquals("Express", JsonUtils.at(input, "shippingLine.title"));
      assertEquals("0", JsonUtils.at(input, "shippingLine.priceWithCurrency.amount"));
      assertEquals(request.get("discount_type"), JsonUtils.at(input, "appliedDiscount.valueType"));
      assertEquals("1.25", JsonUtils.at(input, "appliedDiscount.value").toString());
      if ("FIXED_AMOUNT".equals(request.get("discount_type")))
        assertEquals("EUR", JsonUtils.at(input, "appliedDiscount.amountWithCurrency.currencyCode"));
      else assertNull(JsonUtils.at(input, "appliedDiscount.amountWithCurrency"));
      return JsonUtils.obj("draftOrderCreate", JsonUtils.obj("draftOrder", receipt(), "userErrors", List.of()));
    });
    service.create(request);
    request.put("discount_type", "PERCENTAGE");
    service.create(request);
    for (String value : List.of("100.01", "-1", "", "0")) {
      request.put("discount_value", value);
      assertThrows(GatewayException.class, () -> service.create(request));
    }
    request.remove("shipping_price");
    request.remove("discount_type");
    request.remove("discount_value");
    assertThrows(GatewayException.class, () -> service.create(request));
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
  void createIdentifiesTheRejectedItemAndPreservesTheShopifyReason() {
    var service = new ShopifyDraftOrders(STORE, (document, variables) -> Map.of(
        "draftOrderCreate", Map.of("userErrors", List.of(Map.of(
            "field", List.of("input", "lineItems", "1", "quantity"), "message", "must be positive")))));
    var error = assertThrows(GatewayException.class, () -> service.create(Map.of("reference", REFERENCE)));
    assertEquals("invalid_params", error.type);
    assertEquals("第 2 行商品数量 · must be positive", error.getMessage());
  }

  @Test
  void lookupReturnsOnlyExactEmailAndSelectableExactSku() {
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
  void lookupFindsUnlistedServiceSkuButRejectsDraftArchivedAndPartialMatches() {
    var good = Map.of("sku", "After-Sale-Only", "product", Map.of("status", "UNLISTED"));
    var service = new ShopifyDraftOrders(STORE, (document, variables) -> {
      assertTrue(document.contains("query DraftLookup"));
      assertEquals(false, variables.get("customer"));
      assertEquals("sku:\"after-sale-only\"", variables.get("sku"));
      return Map.of("productVariants", Map.of("nodes", List.of(good,
          Map.of("sku", "After-Sale-Only-2", "product", Map.of("status", "UNLISTED")),
          Map.of("sku", "After-Sale-Only", "product", Map.of("status", "DRAFT")),
          Map.of("sku", "After-Sale-Only", "product", Map.of("status", "ARCHIVED")),
          Map.of("sku", "After-Sale-Only"))));
    });
    assertEquals(List.of(good), JsonUtils.at(service.lookup(Map.of("sku", "after-sale-only")), "variants"));
  }

  @Test
  void catalogFindsUnlistedServiceByNameAndOpensOnlyItsOwnVariants() {
    String id = "gid://shopify/Product/91";
    var serviceProduct = Map.of("id", id, "title", "After Sale Service", "status", "UNLISTED");
    var option = Map.of("sku", "After-Sale-Only", "product", serviceProduct);
    var service = new ShopifyDraftOrders(STORE, (document, variables) -> {
      String filter = variables.get("query").toString();
      if (document.contains("query DraftCatalogProducts")) {
        assertTrue(filter.startsWith("status:active,unlisted AND ("));
        assertTrue(filter.contains("title:after* AND title:sale*"));
        return Map.of("products", Map.of("nodes", List.of(serviceProduct, Map.of("status", "DRAFT"),
            Map.of("status", "ARCHIVED"), Map.of("status", "UNKNOWN"), Map.of())));
      }
      assertTrue(document.contains("query DraftCatalogVariants"));
      assertEquals("product_id:91", filter);
      return Map.of("productVariants", Map.of("nodes", List.of(option,
          Map.of("product", Map.of("status", "UNLISTED", "id", "gid://shopify/Product/92")),
          Map.of("product", Map.of("status", "DRAFT", "id", id)),
          Map.of("product", Map.of("status", "ARCHIVED", "id", id)))));
    });
    assertEquals(List.of(serviceProduct), JsonUtils.at(
        service.lookup(Map.of("catalog_term", "after sale")), "products"));
    assertEquals(List.of(option), JsonUtils.at(
        service.lookup(Map.of("catalog_term", "", "catalog_product", id)), "catalog_variants"));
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
      assertTrue(filter.startsWith("product_id:8 AND ("));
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
    var line = Map.of("id","line-1","name","Fixture keyboard","sku","KB-1","quantity",2,
        "variant", Map.of("id","gid://shopify/ProductVariant/3"));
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
      assertTrue(document.contains("lineItems(first: 25, after: $after)"));
      assertEquals(DRAFT, variables.get("id"));
      return Map.of("draftOrder",saved);
    });
    var result = service.inspect(Map.of("reference",REFERENCE,"include_lines",true));
    assertEquals("KB-1",JsonUtils.at(result,"draft.lineItems.nodes.0.sku"));
    assertEquals("",JsonUtils.at(result,"edit_block"));
    assertEquals("Fixture note",JsonUtils.at(result,"draft.note"));
  }

  @Test
  void updateAddsAndReplacesVariantsOnSameDraftAndPreservesUntouchedItems() {
    String existingId = "gid://shopify/DraftOrderLineItem/1";
    String sku = "gid://shopify/ProductVariant/";
    var old = JsonUtils.obj("id", existingId, "uuid", "existing", "variant", Map.of("id", sku + "3"),
        "quantity", 2, "priceOverride", Map.of("amount", "12.00", "currencyCode", "USD"));
    var unchanged = JsonUtils.obj("id", "gid://shopify/DraftOrderLineItem/2", "uuid", "unchanged",
        "variant", Map.of("id", sku + "8"), "quantity", 3,
        "priceOverride", Map.of("amount", "18.75", "currencyCode", "USD"),
        "customAttributes", List.of(Map.of("key", "packing", "value", "box")));
    var fee = JsonUtils.obj("id", "gid://shopify/DraftOrderLineItem/3", "uuid", "fee", "custom", true,
        "title", "Handling", "quantity", 1, "taxable", true, "requiresShipping", false,
        "originalUnitPriceWithCurrency", Map.of("amount", "3.00", "currencyCode", "USD"));
    var stored = receipt();
    stored.put("note", "keep this note");
    stored.put("lineItems", Map.of("nodes", List.of(old, unchanged, fee)));
    var mutations = new ArrayList<Map<String, Object>>();
    var service = new ShopifyDraftOrders(STORE,(document, variables) -> {
      if (document.contains("query DraftByReference")) return Map.of("draftOrders", Map.of("nodes", List.of(receipt())));
      if (document.contains("query DraftDetails")) return Map.of("draftOrder", stored);
      assertTrue(document.contains("draftOrderUpdate"));
      assertEquals(DRAFT, variables.get("id"));
      mutations.add(JsonUtils.map(variables.get("input")));
      return JsonUtils.obj("draftOrderUpdate", JsonUtils.obj("draftOrder", receipt(), "userErrors", List.of()));
    });
    Object token = JsonUtils.at(service.inspect(Map.of("reference", REFERENCE, "include_lines", true)), "edit_token");
    var args = JsonUtils.obj("draft_id", DRAFT, "reference", REFERENCE, "expected_edit_token", token,
        "changes", List.of(Map.of("variant_id", sku + "4", "line_id", existingId, "uuid", "replacement"),
            Map.of("variant_id", sku + "5", "uuid", "addition")));
    assertEquals(DRAFT, JsonUtils.at(service.updateItems(args), "draft.id"));
    assertEquals(Set.of("lineItems"), mutations.getFirst().keySet());
    var lines = JsonUtils.list(mutations.getFirst().get("lineItems"));
    assertEquals(Map.of("variantId", sku + "4", "quantity", 2, "uuid", "replacement"), lines.getFirst());
    assertEquals("18.75", JsonUtils.at(lines.get(1), "priceOverride.amount"));
    assertEquals("box", JsonUtils.at(lines.get(1), "customAttributes.0.value"));
    assertEquals("3.00", JsonUtils.at(lines.get(2), "originalUnitPriceWithCurrency.amount"));
    assertEquals(Map.of("variantId", sku + "5", "quantity", 1, "uuid", "addition"), lines.getLast());
    old.put("quantity", 9);
    assertThrows(GatewayException.class, () -> service.updateItems(args));
    assertEquals(1, mutations.size());
    stored.put("invoiceSentAt", VERSION);
    assertThrows(GatewayException.class, () -> service.updateItems(args));
    assertEquals(1, mutations.size());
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

  /** 即使更新时间不变，税费变化也不能继续发送账单。 */
  @Test
  void rejectChangedTaxBeforeInvoice() {
    var draft = receipt();
    draft.put("totalTaxSet", Map.of("presentmentMoney", Map.of("amount", "0.51", "currencyCode", "USD")));
    draft.put("totalPriceSet", Map.of("presentmentMoney", Map.of("amount", "6.51", "currencyCode", "USD")));
    var service = new ShopifyDraftOrders(STORE, (document, variables) -> {
      assertTrue(document.contains("query DraftBeforeAction"));
      return Map.of("draftOrder", draft);
    });
    var params = JsonUtils.obj("draft_id", DRAFT, "reference", REFERENCE, "email", EMAIL,
        "expected_updated_at", VERSION, "expected_currency", "USD", "expected_tax", "0", "expected_total", "6.51");
    assertThrows(GatewayException.class, () -> service.finalize("invoice", params));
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

  @Test
  void deleteChecksExactDraftAndReturnsShopifyDeletedId() {
    var saved = receipt();
    var mutations = new ArrayList<Map<String, Object>>();
    var service = new ShopifyDraftOrders(STORE, (document, variables) -> {
      if (document.contains("query DraftBeforeAction")) {
        assertEquals(DRAFT, variables.get("id"));
        return Map.of("draftOrder", saved);
      }
      assertTrue(document.contains("draftOrderDelete(input: $input)"));
      mutations.add(JsonUtils.map(variables.get("input")));
      return Map.of("draftOrderDelete", Map.of("deletedId", DRAFT, "userErrors", List.of()));
    });
    var args = JsonUtils.obj("draft_id", DRAFT, "reference", REFERENCE, "expected_updated_at", VERSION, "confirm", false);
    assertThrows(GatewayException.class, () -> service.delete(args));
    args.put("confirm", true);
    args.put("expected_updated_at", "stale");
    assertThrows(GatewayException.class, () -> service.delete(args));
    args.put("expected_updated_at", VERSION);
    saved.put("status", "COMPLETED");
    assertThrows(GatewayException.class, () -> service.delete(args));
    saved.put("status", "INVOICE_SENT");
    saved.put("tags", List.of());
    assertThrows(GatewayException.class, () -> service.delete(args));
    assertTrue(mutations.isEmpty());
    saved.put("tags", List.of("cs-draft-" + REFERENCE));
    assertEquals(DRAFT, JsonUtils.at(service.delete(args), "deleted_id"));
    assertEquals(List.of(Map.of("id", DRAFT)), mutations);
  }

  @Test
  void exactInspectionReportsAbsenceOnlyWhenShopifyReturnsNullForTheId() {
    var params = Map.<String, Object>of("draft_id", DRAFT, "reference", REFERENCE);
    var missing = new ShopifyDraftOrders(STORE, (document, variables) -> {
      assertTrue(document.contains("draftOrder(id: $id)"));
      assertEquals(DRAFT, variables.get("id"));
      return JsonUtils.obj("draftOrder", null);
    });
    assertEquals(DRAFT, JsonUtils.at(missing.inspect(params), "missing_draft_id"));
    var incompleteResponse = new ShopifyDraftOrders(STORE, (document, variables) -> Map.of());
    assertThrows(GatewayException.class, () -> incompleteResponse.inspect(params));
    var search = new ShopifyDraftOrders(STORE, (document, variables) ->
        Map.of("draftOrders", Map.of("nodes", List.of())));
    assertNull(JsonUtils.at(search.inspect(Map.of("reference", REFERENCE)), "missing_draft_id"));
  }
}
