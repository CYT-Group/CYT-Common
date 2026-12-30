package group.cyt.common.module.registry.catalog.platform;

import static group.cyt.common.module.registry.catalog.BuiltinOperation.operation;
import static group.cyt.common.module.registry.catalog.ContractNodes.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import group.cyt.common.module.registry.catalog.*;
import java.util.List;

final class ShopifyDraftCatalog {
  private static final String PREFIX = "shopify.draft_orders.";
  private static final String ADAPTER =
      "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyDraftOrders.java";
  private static final String EXAMPLE_STORE = "example-shop.myshopify.com";
  private static final String EXAMPLE_REFERENCE = "123e4567-e89b-42d3-a456-426614174000";
  private static final String EXAMPLE_EMAIL = "buyer@example.invalid";

  private ShopifyDraftCatalog() {}

  static void register(CatalogBuilder catalog) {
    var store = pattern("^[a-z0-9][a-z0-9-]*\\.myshopify\\.com$");
    var reference = pattern("^[0-9a-f-]{36}$");
    var email = pattern("^[^\\s@<>]+@[^\\s@<>]+\\.[^\\s@<>]+$").put("maxLength", 254);
    var price = pattern("^[0-9]{1,10}(\\.[0-9]{1,4})?$");
    var address = object("type", "object", "additionalProperties", false, "properties", object(
        "firstName", string(120), "lastName", string(120), "company", string(120),
        "address1", string(255), "address2", string(255), "city", string(120),
        "provinceCode", string(24), "zip", string(32), "countryCodeV2", pattern("^[A-Z]{2}$"),
        "phone", string(50)));
    var item = object("type", "object", "additionalProperties", false, "required", array("quantity"),
        "properties", object("variant_id", gid("ProductVariant"), "title", string(255), "unit_price", price,
            "quantity", object("type", "integer", "minimum", 1, "maximum", 10000),
            "requires_shipping", object("type", "boolean"), "taxable", object("type", "boolean")));
    catalog.operation(read("shipping_rates", "按地址和商品查询可用运费", "draftOrderAvailableDeliveryOptions",
        schema(array("store", "currency", "address", "items"), "store", store, "currency", pattern("^[A-Z]{3}$"),
            "address", address, "customer_id", gid("Customer"), "discount_type", pattern("^(PERCENTAGE|FIXED_AMOUNT)$"),
            "discount_value", price, "items", object("type","array","minItems",1,"maxItems",100,"items",item)),
        object("store", EXAMPLE_STORE, "currency", "USD", "address", object("countryCodeV2","US","city","Seattle",
            "address1","1 Example St","zip","98101"),
            "items",array(object("variant_id","gid://shopify/ProductVariant/1000000003","quantity",1)))));
    catalog.operation(read("lookup", "按邮箱匹配客户或按 SKU 查找商品", "客户匹配查询",
        schema(array("store"), "store", store, "email", email, "sku", string(200),
            "catalog_term", string(120), "catalog_product", gid("Product"), "catalog_after", string(512)),
        object("store", EXAMPLE_STORE, "email", EXAMPLE_EMAIL, "sku", "KB-104-BLACK")));
    catalog.operation(read("copy_source", "读取原订单的复制内容", "原订单读取",
        schema(array("store","order_id"), "store", store, "order_id", gid("Order")),
        object("store", EXAMPLE_STORE, "order_id", "gid://shopify/Order/1000000001")));
    catalog.operation(read("inspect", "按 CS 请求编号核对 Shopify 草稿", "草稿状态查询",
        schema(array("store","reference"), "store", store, "reference", reference,
            "include_lines", object("type","boolean"), "draft_id", gid("DraftOrder")),
        object("store", EXAMPLE_STORE, "reference", EXAMPLE_REFERENCE)));
    catalog.operation(write("create", "创建 Shopify 草稿订单", "draftOrderCreate",
        schema(array("store","reference","confirm","email","currency","items"),
            "store", store, "reference", reference, "confirm", object("const", true),
            "email", email, "currency", pattern("^[A-Z]{3}$"), "customer_id", gid("Customer"),
            "address", address, "note", string(5000), "shipping_price", price, "tax_exempt", object("type", "boolean"),
            "shipping_title", string(255), "discount_type", pattern("^(PERCENTAGE|FIXED_AMOUNT)$"),
            "discount_value", price,
            "tags", object("type", "array", "maxItems", 249, "items", string(55)),
            "items", object("type","array","minItems",1,"maxItems",100,"items",item)),
        object(
            "store", EXAMPLE_STORE,
            "reference", EXAMPLE_REFERENCE,
            "confirm", true,
            "email", EXAMPLE_EMAIL,
            "currency", "USD",
            "items", array(object("variant_id", "gid://shopify/ProductVariant/1000000003", "quantity", 1)),
            "note", "客服报价订单",
            "shipping_price", "5.00")));
    var skuChange = schema(array("variant_id", "uuid"), "variant_id", gid("ProductVariant"),
        "uuid", reference, "line_id", gid("DraftOrderLineItem"));
    var changes = object("type", "array", "maxItems", 100, "items", skuChange);
    catalog.operation(read("calculate", "试算 Shopify 草稿税费和含税总额", "draftOrderCalculate",
        schema(array("store"), "store", store, "email", email, "currency", pattern("^[A-Z]{3}$"),
            "customer_id", gid("Customer"), "address", address, "shipping_price", price,
            "tax_exempt", object("type", "boolean"),
            "shipping_title", string(255), "discount_type", pattern("^(PERCENTAGE|FIXED_AMOUNT)$"),
            "discount_value", price, "items", object("type","array","minItems",1,"maxItems",100,"items",item),
            "reference", reference, "draft_id", gid("DraftOrder"),
            "expected_edit_token", pattern("^[0-9a-f]{64}$"), "changes", changes),
        object("store", EXAMPLE_STORE, "currency", "USD", "email", EXAMPLE_EMAIL,
            "items", array(object("variant_id", "gid://shopify/ProductVariant/1000000003", "quantity", 1)))));
    catalog.operation(write("update_items", "更新 Shopify 草稿商品、邮箱和收货地址", "draftOrderUpdate",
        schema(array("store", "reference", "draft_id", "confirm", "expected_edit_token", "changes"),
            "store", store, "reference", reference, "draft_id", gid("DraftOrder"), "confirm", object("const", true),
            "expected_edit_token", pattern("^[0-9a-f]{64}$"),
            "changes", changes, "address", address, "email", email, "tax_exempt", object("type", "boolean")),
        object("store", EXAMPLE_STORE, "reference", EXAMPLE_REFERENCE, "draft_id", "gid://shopify/DraftOrder/1000000002",
            "confirm", true, "expected_edit_token", "a".repeat(64),
            "changes", array(object("variant_id", "gid://shopify/ProductVariant/1000000003", "uuid", EXAMPLE_REFERENCE)))));
    for (String action : List.of("invoice","complete")) {
      boolean invoice = action.equals("invoice");
      var props = object("store",store,"reference",reference,"draft_id",gid("DraftOrder"),
          "confirm",object("const",true),"expected_updated_at",string(48),
          "expected_currency", pattern("^[A-Z]{3}$"), "expected_tax_exempt", object("type", "boolean"),
          "expected_tax", pattern("^[0-9]{1,18}([.][0-9]{1,12})?$"),
          "expected_total", pattern("^[0-9]{1,18}([.][0-9]{1,12})?$"));
      var required = array("store","reference","draft_id","confirm","expected_updated_at");
      var requestExample = object(
          "store", EXAMPLE_STORE,
          "reference", EXAMPLE_REFERENCE,
          "draft_id", "gid://shopify/DraftOrder/1000000002",
          "confirm", true,
          "expected_updated_at", "2026-11-01T08:30:00Z");
      if (invoice) {
        props.set("email", email);
        required.add("email");
        requestExample.put("email", EXAMPLE_EMAIL);
      }
      catalog.operation(write(action, invoice ? "发送 Shopify 草稿账单" : "标记 Shopify 草稿已收款",
          invoice ? "draftOrderInvoiceSend" : "draftOrderComplete",
          object("type", "object", "additionalProperties", false, "required", required, "properties", props),
          requestExample));
    }
    catalog.operation(write("delete", "删除 Shopify 草稿订单", "draftOrderDelete",
        schema(array("store", "reference", "draft_id", "confirm", "expected_updated_at"),
            "store", store, "reference", reference, "draft_id", gid("DraftOrder"),
            "confirm", object("const", true), "expected_updated_at", string(48)),
        object("store", EXAMPLE_STORE, "reference", EXAMPLE_REFERENCE,
            "draft_id", "gid://shopify/DraftOrder/1000000002", "confirm", true,
            "expected_updated_at", "2026-11-01T08:30:00Z")));
  }

  private static BuiltinOperation read(
      String action, String title, String behavior, ObjectNode schema, ObjectNode requestExample) {
    return operation(PREFIX + action).summary(title).category("订单").tags("read")
        .sensitive(true).params(schema).requestExample(requestExample).review(review(behavior)).build();
  }

  private static BuiltinOperation write(
      String action, String title, String mutation, ObjectNode schema, ObjectNode requestExample) {
    return operation(PREFIX + action).summary(title).category("订单")
        .sensitive(true).idempotent(true).retries(0).tags("write","business","idempotency_required")
        .officialDocs("https://shopify.dev/docs/api/admin-graphql/2026-07/mutations/" + mutation)
        .params(schema).requestExample(requestExample).review(review(mutation)).build();
  }

  private static CapabilityReview review(String behavior) {
    return new CapabilityReview(ADAPTER, behavior, "使用 Shopify 的草稿和订单回执。",
        "店铺授权决定可访问范围。", "enhance", List.of(), CapabilityReview.Depth.ENHANCED,
        "店铺权限、入参校验和上游回执。", "实际结算以店铺的税费规则及 Shopify 回执为准。",
        List.of(new CapabilityReview.Evidence(ADAPTER, 9, "final class ShopifyDraftOrders")));
  }

  private static ObjectNode schema(Object required, Object... fields) {
    return object("type","object","additionalProperties",false,"required",required,"properties",object(fields));
  }

  private static ObjectNode string(int length) {
    return object("type","string","maxLength",length);
  }

  private static ObjectNode pattern(String value) {
    return object("type","string","pattern",value);
  }

  private static ObjectNode gid(String type) {
    return pattern("^gid://shopify/" + type + "/[0-9]+$");
  }
}
