package group.cyt.common.module.adapter.shopify;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.util.*;
import java.util.function.BiFunction;

/** Store-scoped Shopify drafts. Each mutation returns a Shopify receipt. */
final class ShopifyDraftOrders {
  private static final String ADDRESS =
      "firstName lastName company address1 address2 city provinceCode zip countryCodeV2 phone";
  private static final String RECEIPT = """
      id name status email invoiceSentAt updatedAt tags
      totalPriceSet { presentmentMoney { amount currencyCode } }
      order { id name displayFinancialStatus }
      """;

  private final String store;
  private final BiFunction<String, Map<String, Object>, Map<String, Object>> query;

  ShopifyDraftOrders(String store, BiFunction<String, Map<String, Object>, Map<String, Object>> query) {
    this.store = store;
    this.query = query;
  }

  Object lookup(Map<String, Object> p) {
    if (p.containsKey("catalog_term")) return catalog(p);
    String email = JsonUtils.str(p, "email"), sku = JsonUtils.str(p, "sku");
    var data = query.apply("""
        query DraftLookup($email: String!, $sku: String!, $customer: Boolean!, $variants: Boolean!) {
          shop { currencyCode }
          customers(first: 12, query: $email) @include(if: $customer) {
            nodes { id email displayName defaultAddress { %s } } pageInfo { hasNextPage }
          }
          productVariants(first: 20, query: $sku) @include(if: $variants) {
            nodes { id sku displayName price product { status } } pageInfo { hasNextPage }
          }
        }
        """.formatted(ADDRESS), JsonUtils.obj("email", search("email", email), "sku", search("sku", sku),
            "customer", !email.isBlank(), "variants", !sku.isBlank()));
    var customers = nodes(data, "customers").stream()
        .filter(row -> email.equalsIgnoreCase(JsonUtils.str(row, "email"))).toList();
    if (customers.size() > 1 || Boolean.TRUE.equals(JsonUtils.at(data, "customers.pageInfo.hasNextPage")))
      throw GatewayException.invalid("邮箱匹配到多个客户，请先在 Shopify 核对客户资料");
    var variants = nodes(data, "productVariants").stream()
        .filter(row -> sku.equalsIgnoreCase(JsonUtils.str(row, "sku"))
            && "ACTIVE".equals(JsonUtils.at(row, "product.status"))).toList();
    if (Boolean.TRUE.equals(JsonUtils.at(data, "productVariants.pageInfo.hasNextPage")))
      throw GatewayException.invalid("SKU 匹配结果过多，请先核对店铺商品");
    return result("customer", customers.isEmpty() ? null : customers.getFirst(),
        "variants", variants, "currency", JsonUtils.at(data, "shop.currencyCode"));
  }

  private Object catalog(Map<String, Object> p) {
    String term = JsonUtils.str(p, "catalog_term").trim();
    String product = JsonUtils.str(p, "catalog_product");
    String after = JsonUtils.str(p, "catalog_after");
    Object cursor = after.isBlank() ? null : after;
    if (product.isBlank()) {
      String filter = "status:active";
      if (!term.isBlank())
        filter += " AND (" + matches("title", term) + " OR " + matches("sku", term)
            + " OR " + matches("variant_title", term) + ")";
      var data = query.apply("""
          query DraftCatalogProducts($query: String!, $after: String) {
            products(first: 16, query: $query, after: $after) {
              nodes { id title status variantsCount { count } }
              pageInfo { hasNextPage endCursor }
            }
          }
          """, JsonUtils.obj("query", filter, "after", cursor));
      return result("products", nodes(data, "products").stream()
          .filter(row -> "ACTIVE".equals(row.get("status"))).toList(),
          "next_cursor", nextCursor(data, "products"));
    }
    if (!product.matches("gid://shopify/Product/[0-9]+"))
      throw GatewayException.invalid("商品编号无效");
    String filter = "product_status:active AND product_id:" + product.substring(product.lastIndexOf('/') + 1);
    if (!term.isBlank()) filter += " AND (" + matches("sku", term) + " OR " + matches("title", term) + ")";
    var data = query.apply("""
        query DraftCatalogVariants($query: String!, $after: String) {
          shop { currencyCode }
          productVariants(first: 24, query: $query, after: $after) {
            nodes { id title sku displayName price inventoryQuantity product { id status } }
            pageInfo { hasNextPage endCursor }
          }
        }
        """, JsonUtils.obj("query", filter, "after", cursor));
    return result("catalog_variants", nodes(data, "productVariants").stream()
        .filter(row -> product.equals(JsonUtils.at(row, "product.id"))
            && "ACTIVE".equals(JsonUtils.at(row, "product.status"))).toList(),
        "currency", JsonUtils.at(data, "shop.currencyCode"),
        "next_cursor", nextCursor(data, "productVariants"));
  }

  private static String matches(String field, String term) {
    String exact = search(field, term);
    if (!term.matches("[\\p{L}\\p{N}_.-]+(\\s+[\\p{L}\\p{N}_.-]+)*")) return exact;
    String prefix = String.join(" AND ", Arrays.stream(term.split("\\s+"))
        .map(token -> field + ":" + token + "*").toList());
    return "(" + exact + " OR (" + prefix + "))";
  }

  private static Object nextCursor(Map<String, Object> data, String field) {
    return Boolean.TRUE.equals(JsonUtils.at(data, field + ".pageInfo.hasNextPage"))
        ? JsonUtils.at(data, field + ".pageInfo.endCursor") : null;
  }

  Object source(Map<String, Object> p) {
    String id = JsonUtils.str(p, "order_id");
    var data = query.apply("""
        query DraftSource($id: ID!) {
          order(id: $id) {
            id name email note presentmentCurrencyCode
            customer { id email displayName }
            shippingAddress { %s }
            currentShippingPriceSet { presentmentMoney { amount currencyCode } }
            lineItems(first: 100) {
              nodes {
                sku title currentQuantity requiresShipping taxable variant { id displayName }
                discountedUnitPriceAfterAllDiscountsSet { presentmentMoney { amount currencyCode } }
              }
              pageInfo { hasNextPage }
            }
          }
        }
        """.formatted(ADDRESS), Map.of("id", id));
    var order = JsonUtils.map(data.get("order"));
    if (!id.equals(order.get("id"))) throw GatewayException.invalid("目标店铺中找不到原订单");
    if (Boolean.TRUE.equals(JsonUtils.at(order, "lineItems.pageInfo.hasNextPage")))
      throw GatewayException.invalid("原订单超过 100 个商品行，请分批新建草稿");
    return result("source", order);
  }

  Object inspect(Map<String, Object> p) {
    String reference = JsonUtils.str(p, "reference");
    var data = query.apply("""
        query DraftByReference($search: String!) {
          draftOrders(first: 3, query: $search) { nodes { %s } }
        }
        """.formatted(RECEIPT), Map.of("search", search("tag", tag(reference))));
    var drafts = nodes(data, "draftOrders").stream()
        .filter(row -> JsonUtils.list(row.get("tags")).contains(tag(reference))).toList();
    if (drafts.size() > 1) throw GatewayException.invalid("检测到重复草稿，请在 Shopify 核对");
    if (drafts.isEmpty()) return result("draft", null);
    var draft = drafts.getFirst();
    if (!Boolean.TRUE.equals(p.get("include_lines"))) return result("draft", draft);
    return detail(reference, JsonUtils.str(draft, "id"));
  }

  private Object detail(String reference, String id) {
    // Fetch lines for the matched draft only so nested connection costs are
    // not multiplied by the number of top-level draft search results.
    var data = query.apply("""
        query DraftDetails($id: ID!) {
          draftOrder(id: $id) {
            %s
            note: note2
            lineItems(first: 100) {
              nodes { id name sku quantity discountedTotalSet { presentmentMoney { amount currencyCode } } }
              pageInfo { hasNextPage }
            }
          }
        }
        """.formatted(RECEIPT), Map.of("id", id));
    var draft = JsonUtils.map(data.get("draftOrder"));
    if (!id.equals(draft.get("id")) || !JsonUtils.list(draft.get("tags")).contains(tag(reference)))
      throw GatewayException.invalid("无法确认目标草稿属于当前 CS 请求");
    return result("draft", draft);
  }

  Object create(Map<String, Object> p) {
    String currency = JsonUtils.str(p, "currency");
    var lineItems = new ArrayList<Map<String, Object>>();
    for (var entry : JsonUtils.list(p.get("items"))) {
      var row = JsonUtils.map(entry);
      var item = JsonUtils.obj("quantity", row.get("quantity"));
      String variant = JsonUtils.str(row, "variant_id");
      Object price = row.get("unit_price");
      if (variant.isBlank()) {
        if (JsonUtils.str(row, "title").isBlank() || price == null)
          throw GatewayException.invalid("自定义商品或费用需要名称及单价");
        item.put("title", row.get("title"));
        item.put("originalUnitPriceWithCurrency", money(price, currency));
        item.put("requiresShipping", Boolean.TRUE.equals(row.get("requires_shipping")));
        item.put("taxable", Boolean.TRUE.equals(row.get("taxable")));
      } else {
        item.put("variantId", variant);
        if (price != null) item.put("priceOverride", money(price, currency));
      }
      lineItems.add(item);
    }
    var input = JsonUtils.obj("email", p.get("email"), "presentmentCurrencyCode", currency,
        "lineItems", lineItems, "note", p.get("note"), "tags", List.of(tag(JsonUtils.str(p, "reference"))));
    if (p.get("address") instanceof Map<?, ?> address && !address.isEmpty()) {
      var shipping = new LinkedHashMap<>(JsonUtils.map(address));
      if (shipping.containsKey("countryCodeV2")) shipping.put("countryCode", shipping.remove("countryCodeV2"));
      input.put("shippingAddress", shipping);
    }
    if (!JsonUtils.str(p, "customer_id").isBlank())
      input.put("purchasingEntity", Map.of("customerId", p.get("customer_id")));
    if (p.get("shipping_price") != null)
      input.put("shippingLine", JsonUtils.obj("title", "Shipping",
          "priceWithCurrency", money(p.get("shipping_price"), currency)));
    return mutation("draftOrderCreate", """
        mutation CsDraftCreate($input: DraftOrderInput!) {
          draftOrderCreate(input: $input) { draftOrder { %s } userErrors { message field } }
        }
        """.formatted(RECEIPT), Map.of("input", input));
  }

  Object finalize(String action, Map<String, Object> p) {
    String id = JsonUtils.str(p, "draft_id");
    var data = query.apply("""
        query DraftBeforeAction($id: ID!) { draftOrder(id: $id) { %s } }
        """.formatted(RECEIPT), Map.of("id", id));
    var draft = JsonUtils.map(data.get("draftOrder"));
    if (!id.equals(draft.get("id")) || !JsonUtils.list(draft.get("tags")).contains(tag(JsonUtils.str(p, "reference"))))
      throw GatewayException.invalid("无法确认目标草稿属于当前 CS 请求");
    if ("COMPLETED".equals(draft.get("status"))) return result("draft", draft);
    if (!Objects.equals(p.get("expected_updated_at"), draft.get("updatedAt")))
      throw GatewayException.invalid("草稿已变化，请刷新并核对后再执行");
    if (action.equals("invoice")) {
      if (!JsonUtils.str(p, "email").equalsIgnoreCase(JsonUtils.str(draft, "email")))
        throw GatewayException.invalid("草稿收件邮箱已变化，请重新核对");
      if (draft.get("invoiceSentAt") != null) return result("draft", draft);
      return mutation("draftOrderInvoiceSend", """
          mutation CsDraftInvoice($id: ID!, $email: EmailInput!) {
            draftOrderInvoiceSend(id: $id, email: $email) { draftOrder { %s } userErrors { message field } }
          }
          """.formatted(RECEIPT), Map.of("id", id, "email", Map.of("to", p.get("email"))));
    }
    return mutation("draftOrderComplete", """
        mutation CsDraftPaid($id: ID!) {
          draftOrderComplete(id: $id, paymentPending: false) {
            draftOrder { %s } userErrors { message field }
          }
        }
        """.formatted(RECEIPT), Map.of("id", id));
  }

  private Map<String, Object> mutation(String field, String document, Map<String, Object> variables) {
    var payload = JsonUtils.map(query.apply(document, variables).get(field));
    var errors = JsonUtils.list(payload.get("userErrors"));
    if (!errors.isEmpty())
      throw GatewayException.invalid(JsonUtils.str(JsonUtils.map(errors.getFirst()), "message"));
    var draft = JsonUtils.map(payload.get("draftOrder"));
    if (JsonUtils.str(draft, "id").isBlank())
      throw new GatewayException(502, "upstream_error", "Shopify 未返回草稿回执", false);
    return result("draft", draft);
  }

  private Map<String, Object> result(Object... fields) {
    var response = JsonUtils.obj(fields);
    response.put("store", store);
    response.put("mock", false);
    return response;
  }

  private static List<Map<String, Object>> nodes(Map<String, Object> data, String field) {
    return JsonUtils.list(JsonUtils.map(data.get(field)).get("nodes")).stream().map(JsonUtils::map).toList();
  }

  private static String search(String field, String value) {
    return field + ":\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }

  private static String tag(String reference) {
    return "cs-draft-" + reference;
  }

  private static Map<String, Object> money(Object price, String currency) {
    return JsonUtils.obj("amount", price, "currencyCode", currency);
  }
}
