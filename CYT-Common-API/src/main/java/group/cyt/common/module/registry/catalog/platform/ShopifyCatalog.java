package group.cyt.common.module.registry.catalog.platform;

import static group.cyt.common.module.registry.catalog.BuiltinOperation.operation;
import static group.cyt.common.module.registry.catalog.ContractNodes.*;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import group.cyt.common.module.registry.catalog.*;
import java.util.List;

/** Built-in shopify contracts. Edit metadata, parameters and review together here. */
public final class ShopifyCatalog implements PlatformCatalog {
  @Override
  public void register(CatalogBuilder catalog) {
    catalog.platform("shopify", "Shopify Admin", "120/min");
    catalog.credentials(credentials());
    catalog.alias("shopify.order.get", "shopify.orders.get");
    catalog.alias("shopify.product.list", "shopify.products.list");
    catalog.alias("shopify.product.get", "shopify.products.get");
    catalog.operation(inventorySet());
    catalog.operation(ordersCreate());
    catalog.operation(ordersGet());
    catalog.operation(orderTags());
    catalog.operation(ordersList());
    catalog.operation(disputesList());
    catalog.operation(ordersUpdate());
    catalog.operation(ordersCancel());
    catalog.operation(orderHolds(false));
    catalog.operation(orderHolds(true));
    catalog.operation(productsGet());
    catalog.operation(productsList());
    catalog.operation(refundsCreate());
    catalog.operation(refundsList());
    catalog.operation(returnsList());
    catalog.operation(ordersCollect());
    catalog.operation(productsCollect());
    catalog.operation(refundsQuote());
    catalog.operation(refundsExecutePlan());
    catalog.operation(storeCredit());
    ShopifyDraftCatalog.register(catalog);
  }

  private static PlatformCredentials credentials() {
    return new PlatformCredentials(
        "shopify",
        "Shopify Admin",
        "https://shopify.dev/docs/api/admin-rest",
        "店铺域名和 token 都按系统分：不同业务线常对接不同店铺",
        "inherit",
        true,
        false,
        "",
        "",
        "",
        List.of(
            new PlatformCredentials.Variable(
                "SHOPIFY_STORE",
                "店铺域名",
                true,
                false,
                "xxx.myshopify.com",
                "epomaker.myshopify.com",
                true,
                "SHOPIFY_{SYSTEM}_STORE",
                false),
            new PlatformCredentials.Variable(
                "SHOPIFY_ACCESS_TOKEN",
                "Admin API Token",
                true,
                true,
                "自定义应用 → Admin API access token",
                "",
                true,
                "SHOPIFY_{SYSTEM}_ACCESS_TOKEN",
                false),
            new PlatformCredentials.Variable(
                "SHOPIFY_API_VERSION",
                "API 版本",
                false,
                false,
                "默认 2025-01",
                "2025-01",
                false,
                "",
                false)));
  }

  private static BuiltinOperation inventorySet() {
    return operation("shopify.inventory.set")
        .requestExample(
            object(
                "store", "example-shop.myshopify.com",
                "inventory_item_id", "gid://shopify/InventoryItem/1000000004",
                "location_id", "gid://shopify/Location/1000000005",
                "available", 5))
        .summary("设置可售库存（直接覆盖）")
        .description("会把库存**覆盖**为给定值，不是增减。属于高危操作，需单独授权。")
        .quota("30/min")
        .sensitive(true)
        .since("2026-10")
        .category("库存")
        .order(10)
        .cost("none")
        .tags("write", "danger")
        .params(
            object(
                "additionalProperties",
                false,
                "properties",
                object(
                    "store",
                    object(
                        "anyOf",
                        array(object("maxLength", 255, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "目标店铺，必须与本实例实际授权店铺一致",
                        "title",
                        "Store"),
                    "inventory_item_id",
                    object(
                        "description",
                        "gid://shopify/InventoryItem/123",
                        "title",
                        "Inventory Item Id",
                        "type",
                        "string"),
                    "location_id",
                    object(
                        "description",
                        "gid://shopify/Location/123",
                        "title",
                        "Location Id",
                        "type",
                        "string"),
                    "available",
                    object(
                        "description",
                        "设置后的可售数量",
                        "minimum",
                        0,
                        "title",
                        "Available",
                        "type",
                        "integer"),
                    "reason",
                    object(
                        "default",
                        "correction",
                        "maxLength",
                        64,
                        "title",
                        "Reason",
                        "type",
                        "string")),
                "required",
                array("inventory_item_id", "location_id", "available"),
                "title",
                "InventorySetParams",
                "type",
                "object"))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                "将库存覆盖转换为 GraphQL mutation。",
                "增加库存预检、可选 compareQuantity 并发校验，显示库位与变动量。",
                "覆盖值与增量不同，不能自动猜测库位。",
                "enhance",
                List.of(),
                CapabilityReview.Depth.BASIC,
                "把库存条目、库位和覆盖数量转为 mutation。",
                "仍需官方 ID；没有 SKU/库位解析、差异预览和比较版本前置条件。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                        86,
                        "case \"inventory.set\""))))
        .build();
  }

  private static BuiltinOperation ordersCreate() {
    return operation("shopify.orders.create")
        .requestExample(
            object(
                "store", "example-shop.myshopify.com",
                "order_id", 1000000001,
                "reference", "RMA-20261101-001",
                "customer_email", "buyer@example.invalid",
                "currency", "USD",
                "shipping_address", object(
                    "name", "Example Buyer",
                    "address1", "100 Example Avenue",
                    "city", "Los Angeles",
                    "province", "CA",
                    "zip", "90001",
                    "countryCode", "US"),
                "line_items", array(object("sku", "KB-104-BLACK", "quantity", 1)),
                "confirm", true))
        .summary("创建零金额补发订单（仅测试店铺）")
        .sensitive(true)
        .idempotent(true)
        .retries(0)
        .since("2026-10")
        .category("订单")
        .order(25)
        .cost("none")
        .tags("write", "danger")
        .params(
            object(
                "$defs",
                object(
                    "ReshipLineIn",
                    object(
                        "additionalProperties",
                        false,
                        "properties",
                        object(
                            "store",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 255, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "description",
                                "目标店铺，必须与本实例实际授权店铺一致",
                                "title",
                                "Store"),
                            "sku",
                            object(
                                "maxLength", 200, "minLength", 1, "title", "Sku", "type", "string"),
                            "quantity",
                            object(
                                "maximum",
                                100,
                                "minimum",
                                1,
                                "title",
                                "Quantity",
                                "type",
                                "integer")),
                        "required",
                        array("sku", "quantity"),
                        "title",
                        "ReshipLineIn",
                        "type",
                        "object"),
                    "ShippingAddressIn",
                    object(
                        "additionalProperties",
                        false,
                        "properties",
                        object(
                            "store",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 255, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "description",
                                "目标店铺，必须与本实例实际授权店铺一致",
                                "title",
                                "Store"),
                            "name",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 120, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "Name"),
                            "address1",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 255, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "Address1"),
                            "address2",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 255, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "Address2"),
                            "city",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 120, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "City"),
                            "province",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 120, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "Province"),
                            "zip",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 32, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "Zip"),
                            "countryCode",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 8, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "description",
                                "ISO 两位国家码，如 US",
                                "title",
                                "Countrycode"),
                            "phone",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 40, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "Phone")),
                        "title",
                        "ShippingAddressIn",
                        "type",
                        "object")),
                "additionalProperties",
                false,
                "properties",
                object(
                    "store",
                    object(
                        "anyOf",
                        array(object("maxLength", 255, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "目标店铺，必须与本实例实际授权店铺一致",
                        "title",
                        "Store"),
                    "order_id",
                    object(
                        "anyOf",
                        array(object("type", "integer"), object("type", "null")),
                        "default",
                        null,
                        "title",
                        "Order Id"),
                    "reference",
                    object(
                        "pattern", "^[A-Za-z0-9_-]{1,80}$", "title", "Reference", "type", "string"),
                    "customer_email",
                    object(
                        "maxLength",
                        254,
                        "minLength",
                        3,
                        "title",
                        "Customer Email",
                        "type",
                        "string"),
                    "currency",
                    object(
                        "default",
                        "USD",
                        "pattern",
                        "^[A-Z]{3}$",
                        "title",
                        "Currency",
                        "type",
                        "string"),
                    "shipping_address",
                    object("$ref", "#/$defs/ShippingAddressIn"),
                    "line_items",
                    object(
                        "items",
                        object("$ref", "#/$defs/ReshipLineIn"),
                        "maxItems",
                        50,
                        "minItems",
                        1,
                        "title",
                        "Line Items",
                        "type",
                        "array"),
                    "confirm",
                    object("default", false, "title", "Confirm", "type", "boolean")),
                "required",
                array("reference", "customer_email", "shipping_address", "line_items"),
                "title",
                "OrderCreateParams",
                "type",
                "object"))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                "已有业务 reference 查重、SKU 唯一匹配、地址校验和零金额补发，并限制测试店铺。",
                "补独立的补发预检计划、原订单关联和并发唯一性。",
                "测试店铺限制保留，不能宣称已开放正式订单写入。",
                "enhance",
                List.of(),
                CapabilityReview.Depth.DEEP,
                "按业务 reference 查重，逐 SKU 唯一解析变体，校验地址并创建零金额补发单。",
                "限测试店铺；按标签查重不是并发唯一约束，尚无完整预检计划和原订单校验。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                        181,
                        "private Object create("))))
        .build();
  }

  private static BuiltinOperation ordersGet() {
    return operation("shopify.orders.get")
        .requestExample(
            object(
                "store", "example-shop.myshopify.com",
                "order_id", "gid://shopify/Order/1000000001"))
        .summary("查询订单")
        .quota("120/min")
        .retries(3)
        .since("2026-10")
        .category("订单")
        .order(10)
        .cost("none")
        .tags("read")
        .params(
            object(
                "additionalProperties",
                false,
                "properties",
                object(
                    "fulfillment_origin_only",
                    object("type", "boolean", "description", "仅查询订单标识、发货地点和履约 SKU，不读取订单其他资料"),
                    "events_only",
                    object("type", "boolean", "description", "分页读取订单操作类型和时间，客服系统可同时读取操作人或应用名称"),
                    "events_after", object("type", "string", "maxLength", 1024),
                    "include_notice",
                    object("type", "boolean", "description", "只读通知预览所需的订单链接及包裹商品"),
                    "include_billing_address",
                    object("type", "boolean", "description", "仅在查看单笔订单时按需读取账单地址"),
                    "include_fulfillment_origin",
                    object("type", "boolean", "default", false,
                        "description", "读取单笔订单实际履约地点和已发商品明细"),
                    "store",
                    object(
                        "anyOf",
                        array(object("maxLength", 255, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "目标店铺，必须与本实例实际授权店铺一致",
                        "title",
                        "Store"),
                    "order_id",
                    object(
                        "description",
                        "GraphQL ID，如 gid://shopify/Order/123",
                        "title",
                        "Order Id",
                        "type",
                        "string")),
                "required",
                array("order_id"),
                "title",
                "OrderGetParams",
                "type",
                "object"))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                "合并 GraphQL 订单及明细查询。",
                "增加业务字段视图和嵌套连接完整性信息。",
                "嵌套 lineItems/transactions 的 first 上限不代表全量。",
                "ready",
                List.of(),
                CapabilityReview.Depth.BASIC,
                "返回预定义 GraphQL 的订单或商品节点。",
                "业务关联和嵌套连接完整性仍需调用方处理。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                        63,
                        "case \"orders.get\""),
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                        69,
                        "case \"products.get\""))))
        .build();
  }

  private static BuiltinOperation orderTags() {
    String adapter = "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyOrderTags.java";
    return operation("shopify.orders.tags")
        .requestExample(object("store", "example-shop.myshopify.com"))
        .summary("查找店铺已有的 Shopify 订单标签")
        .description("读取店铺订单标签目录。目录不完整时可传 tag_query 核对同名标签。")
        .category("订单")
        .quota("120/min")
        .tags("read")
        .params(object("type", "object", "additionalProperties", false, "required", array("store"),
            "properties", object(
                "store", object("type", "string", "pattern", "^[a-z0-9][a-z0-9-]*\\.myshopify\\.com$"),
                "tag_query", object("type", "string", "minLength", 1, "maxLength", 255))))
        .officialDocs("https://shopify.dev/docs/api/admin-graphql/latest/objects/Shop#field-Shop.fields.orderTags")
        .review(new CapabilityReview(adapter, "读取授权店铺的订单标签，支持核对输入的标签名。",
            "使用 Shop.orderTags，并在目录截断时按标签查询订单。",
            "Shopify 目录限 250 个。订单权限不足时，无法确认的同名查询结果为 null。", "ready",
            List.of(), CapabilityReview.Depth.ENHANCED, "仅回传标签和匹配状态。",
            "不读取订单客户信息。", List.of(new CapabilityReview.Evidence(adapter, 32, "read"))))
        .build();
  }

  private static BuiltinOperation ordersList() {
    return operation("shopify.orders.list")
        .requestExample(
            object(
                "store", "example-shop.myshopify.com",
                "query", "status:open",
                "sort_key", "UPDATED_AT",
                "reverse", true,
                "limit", 20))
        .summary("按更新时间增量拉订单列表（含明细/支付流水/客户/地址）")
        .description("用 query 传 updated_at:>=时间 做增量，翻页用返回的 page_info.endCursor 传 after。可按需仅读取订单 ID 和确认单号。")
        .quota("120/min")
        .retries(3)
        .since("2026-10")
        .category("订单")
        .order(5)
        .cost("none")
        .tags("read")
        .params(
            object(
                "additionalProperties",
                false,
                "properties",
                object(
                    "confirmations_only",
                    object("type", "boolean", "default", false,
                        "description", "仅返回 id 和 confirmationNumber，用于回填历史订单确认单号"),
                    "card_last4",
                    object("type", "string", "enum", array("include", "only"),
                        "description", "客服订单同步可选。include 随流水返回卡号后四位，only 仅回填订单及流水 ID 和卡号后四位。"),
                    "store",
                    object(
                        "anyOf",
                        array(object("maxLength", 255, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "目标店铺，必须与本实例实际授权店铺一致",
                        "title",
                        "Store"),
                    "limit",
                    object(
                        "default",
                        50,
                        "description",
                        "每页数量，Shopify GraphQL 最大 250",
                        "maximum",
                        250,
                        "minimum",
                        1,
                        "title",
                        "Limit",
                        "type",
                        "integer"),
                    "query",
                    object(
                        "anyOf",
                        array(object("maxLength", 500, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "Shopify 搜索语法，如 updated_at:>=2026-10-01T00:00:00Z 或 status:open",
                        "title",
                        "Query"),
                    "after",
                    object(
                        "anyOf",
                        array(object("maxLength", 2048, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "上一页 pageInfo.endCursor",
                        "title",
                        "After"),
                    "sort_key",
                    object(
                        "anyOf",
                        array(
                            object(
                                "enum",
                                array("CREATED_AT", "ID", "UPDATED_AT", "TOTAL_PRICE"),
                                "type",
                                "string"),
                            object("type", "null")),
                        "default",
                        "UPDATED_AT",
                        "description",
                        "默认按更新时间升序，便于用游标增量",
                        "title",
                        "Sort Key"),
                    "reverse",
                    object(
                        "default",
                        false,
                        "description",
                        "是否反向排序",
                        "title",
                        "Reverse",
                        "type",
                        "boolean")),
                "title",
                "OrderListParams",
                "type",
                "object"))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                "已整理订单结果和 GraphQL page_info。",
                "优先用 collect 自动翻根订单页；后续单独补齐大订单嵌套连接。",
                "本次 collect 的 coverage=root_records，不承诺嵌套明细全量。",
                "recommended",
                List.of("shopify.orders.collect"),
                CapabilityReview.Depth.ENHANCED,
                "将根连接转成 items 和 page_info。",
                "仅根分页；订单行和变体等嵌套连接仍受查询 first 限制。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                        128,
                        "private Object list("))))
        .build();
  }

  private static BuiltinOperation disputesList() {
    String adapter = "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyDisputes.java";
    return operation("shopify.disputes.list")
        .requestExample(
            object(
                "store", "example-shop.myshopify.com",
                "limit", 25,
                "mode", "payments"))
        .summary("读取 Shopify Payments 拒付和争议")
        .description("按店铺分页读取拒付状态与时间。缺少支付争议读取权限时，查询订单可见的拒付及时间线。")
        .category("支付争议")
        .quota("90/min")
        .retries(2)
        .tags("read")
        .params(object(
            "type", "object", "additionalProperties", false,
            "required", array("store"),
            "properties", object(
                "store", object("type", "string", "pattern", "^[a-z0-9][a-z0-9-]*\\.myshopify\\.com$"),
                "limit", object("type", "integer", "minimum", 1, "maximum", 25, "default", 25),
                "after", object("type", "string", "minLength", 1, "maxLength", 4096),
                "mode", object("type", "string", "enum", array("payments", "orders")))))
        .review(new CapabilityReview(adapter, "按店铺读取争议来源、状态、订单和权威事件时间。",
            "通过 Shopify Admin GraphQL 翻页，沿用店铺已有应用授权。",
            "订单模式受订单可见范围限制，无法唯一匹配的时间保留为空。", "ready",
            List.of(), CapabilityReview.Depth.ENHANCED, "保留支付争议和订单时间线的字段来源。",
            "依赖店铺已授予的权限。", List.of(new CapabilityReview.Evidence(adapter, 71, "list"))))
        .build();
  }

  private static ObjectNode tagDeltaSchema(int maxLength) {
    return object("type", "array", "minItems", 1, "maxItems", 250, "uniqueItems", true,
        "items", object("type", "string", "minLength", 1, "maxLength", maxLength, "pattern", "^[^,]+$"));
  }

  private static BuiltinOperation ordersUpdate() {
    return operation("shopify.orders.update")
        .requestExample(
            object(
                "store", "example-shop.myshopify.com",
                "order_id", "gid://shopify/Order/1000000001",
                "email", "buyer@example.com",
                "note", "客户确认更新订单联系信息",
                "tags", array("support-reviewed")))
        .summary("更新订单备注 / 标签 / 收货地址 / 联系邮箱")
        .description("tags 全量替换；使用 tags_add / tags_remove 单独提交标签增删，保留其他标签。")
        .since("2026-10")
        .category("订单")
        .order(15)
        .cost("none")
        .tags("write")
        .params(
            object(
                "$defs",
                object(
                    "ShippingAddressIn",
                    object(
                        "additionalProperties",
                        false,
                        "properties",
                        object(
                            "store",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 255, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "description",
                                "目标店铺，必须与本实例实际授权店铺一致",
                                "title",
                                "Store"),
                            "name",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 120, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "Name"),
                            "address1",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 255, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "Address1"),
                            "address2",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 255, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "Address2"),
                            "city",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 120, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "City"),
                            "province",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 120, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "Province"),
                            "zip",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 32, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "Zip"),
                            "countryCode",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 8, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "description",
                                "ISO 两位国家码，如 US",
                                "title",
                                "Countrycode"),
                            "phone",
                            object(
                                "anyOf",
                                array(
                                    object("maxLength", 40, "type", "string"),
                                    object("type", "null")),
                                "default",
                                null,
                                "title",
                                "Phone")),
                        "title",
                        "ShippingAddressIn",
                        "type",
                        "object")),
                "additionalProperties",
                false,
                "properties",
                object(
                    "store",
                    object(
                        "anyOf",
                        array(object("maxLength", 255, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "目标店铺，必须与本实例实际授权店铺一致",
                        "title",
                        "Store"),
                    "order_id",
                    object(
                        "description",
                        "gid://shopify/Order/123",
                        "title",
                        "Order Id",
                        "type",
                        "string"),
                    "email",
                    object(
                        "type", "string",
                        "maxLength", 254,
                        "format", "email",
                        "description", "单笔订单的联系邮箱（覆盖写）"),
                    "note",
                    object(
                        "anyOf",
                        array(object("maxLength", 5000, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "订单备注（覆盖写）",
                        "title",
                        "Note"),
                    "tags",
                    object(
                        "anyOf",
                        array(
                            object(
                                "items",
                                object("type", "string"),
                                "maxItems",
                                250,
                                "type",
                                "array"),
                            object("type", "null")),
                        "default",
                        null,
                        "description",
                        "标签（覆盖写）",
                        "title",
                        "Tags"),
                    "tags_add", tagDeltaSchema(55),
                    "tags_remove", tagDeltaSchema(255),
                    "shipping_address",
                    object(
                        "anyOf",
                        array(object("$ref", "#/$defs/ShippingAddressIn"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "改收货地址（覆盖写）；已发货订单 Shopify 会拒绝")),
                "required",
                array("order_id"),
                "title",
                "OrderUpdateParams",
                "type",
                "object"))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                "转换备注、标签与收货地址更新。",
                "支持通过 Shopify 标签增删操作更新本次选项。",
                "覆盖标签前需读取最新状态。",
                "enhance",
                List.of(),
                CapabilityReview.Depth.BASIC,
                "映射备注、标签、地址等更新字段。",
                "标签增删返回 Shopify 确认的订单标签。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                        76,
                        "case \"orders.update\""))))
        .build();
  }

  private static BuiltinOperation ordersCancel() {
    String adapter = "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java";
    return operation("shopify.orders.cancel")
        .requestExample(
            object(
                "store", "example-shop.myshopify.com",
                "order_id", "gid://shopify/Order/1000000001",
                "updated_at", "2026-11-01T08:30:00Z",
                "refund_method", "later",
                "reason", "CUSTOMER",
                "restock", true,
                "notify_customer", false,
                "staff_note", "客户申请取消未发货订单"))
        .summary("取消未履约订单")
        .description("重新核对目标店铺、订单版本、履约状态和退款金额，再提交 Shopify 取消任务。")
        .quota("30/min")
        .sensitive(true)
        .idempotent(true)
        .retries(0)
        .category("订单")
        .order(16)
        .cost("none")
        .tags("write", "danger", "idempotency_required")
        .officialDocs("https://shopify.dev/docs/api/admin-graphql/2026-07/mutations/orderCancel")
        .params(object(
            "type", "object", "additionalProperties", false,
            "required", array("store", "order_id", "updated_at", "refund_method", "reason", "restock",
                "notify_customer"),
            "properties", object(
                "store", object("type", "string", "minLength", 1, "maxLength", 255),
                "order_id", object("type", "string", "pattern", "^gid://shopify/Order/[1-9][0-9]*$"),
                "updated_at", object("type", "string", "minLength", 1, "maxLength", 50),
                "refund_method", object("type", "string", "enum", array("original", "credit", "later")),
                "reason", object("type", "string", "enum",
                    array("CUSTOMER", "DECLINED", "FRAUD", "INVENTORY", "STAFF", "OTHER")),
                "restock", object("type", "boolean"),
                "notify_customer", object("type", "boolean"),
                "staff_note", object("type", "string", "maxLength", 255),
                "amount", object("type", "string", "pattern", "^[0-9]+(\\.[0-9]+)?$", "maxLength", 50),
                "currency", object("type", "string", "pattern", "^[A-Z]{3}$"))))
        .review(new CapabilityReview(adapter, "按实时订单状态提交取消任务。", "根据订单状态核对取消结果。",
            "退款取决于 Shopify 和支付渠道处理结果。", "enhance", List.of(),
            CapabilityReview.Depth.ENHANCED, "核对店铺、版本、履约及付款金额后执行。",
            "取消任务受理后需再次读取订单。", List.of(
                new CapabilityReview.Evidence(adapter, 109, "case \"orders.cancel\""))))
        .build();
  }

  private static BuiltinOperation orderHolds(boolean release) {
    String adapter = "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyOrderHolds.java";
    var properties = object(
        "store", object("type", "string", "pattern", "^[a-z0-9][a-z0-9-]*\\.myshopify\\.com$"),
        "order_id", object("type", "string", "pattern", "^gid://shopify/Order/[1-9][0-9]*$"));
    var required = array("store", "order_id");
    var example = object("store", "example-shop.myshopify.com", "order_id", "gid://shopify/Order/123");
    var builder = operation(release ? "shopify.orders.release_hold" : "shopify.orders.holds");
    if (release) {
      required.add("updated_at").add("fulfillment_order_id").add("hold_id").add("confirm");
      properties.set("updated_at", object("type", "string", "minLength", 1, "maxLength", 50));
      properties.set("fulfillment_order_id", object("type", "string", "pattern", "^gid://shopify/FulfillmentOrder/[1-9][0-9]*$"));
      properties.set("hold_id", object("type", "string", "pattern", "^gid://shopify/FulfillmentHold/[1-9][0-9]*$"));
      properties.set("confirm", object("type", "boolean", "enum", array(true)));
      example.put("updated_at", "2026-12-01T00:00:00Z").put("confirm", true)
          .put("fulfillment_order_id", "gid://shopify/FulfillmentOrder/456")
          .put("hold_id", "gid://shopify/FulfillmentHold/789");
      builder.tags("write", "danger", "idempotency_required").idempotent(true).retries(0);
    } else {
      builder.tags("read");
    }
    return builder.requestExample(example).category("订单").sensitive(true)
        .summary(release ? "解除指定的 Shopify 暂缓发货" : "查询 Shopify 暂缓发货原因")
        .description(release ? "核对订单版本、履约单和暂缓记录，单次只解除一项。" : "返回可见履约单的暂缓记录、原因及店铺写权限。")
        .quota(release ? "30/min" : "60/min")
        .officialDocs("https://shopify.dev/docs/api/admin-graphql/2026-07/"
            + (release ? "mutations/fulfillmentOrderReleaseHold" : "objects/FulfillmentHold"))
        .params(object("type", "object", "additionalProperties", false, "required", required, "properties", properties))
        .review(new CapabilityReview(adapter, "客服核对风险订单暂缓记录。", "按订单核对履约单及暂缓编号。",
            "受店铺履约权限限制。", "ready", List.of(), CapabilityReview.Depth.ENHANCED,
            "校验店铺及订单归属。", "解除一项后仍可能有其他暂缓。",
            List.of(new CapabilityReview.Evidence(adapter, release ? 76 : 46, release ? "release" : "inspect"))))
        .build();
  }

  private static BuiltinOperation productsGet() {
    return operation("shopify.products.get")
        .requestExample(
            object(
                "store", "example-shop.myshopify.com",
                "product_id", "gid://shopify/Product/1000000006"))
        .summary("商品详情")
        .quota("120/min")
        .retries(3)
        .since("2026-10")
        .category("商品")
        .order(20)
        .cost("none")
        .tags("read")
        .params(
            object(
                "additionalProperties",
                false,
                "properties",
                object(
                    "store",
                    object(
                        "anyOf",
                        array(object("maxLength", 255, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "目标店铺，必须与本实例实际授权店铺一致",
                        "title",
                        "Store"),
                    "product_id",
                    object(
                        "description",
                        "gid://shopify/Product/123",
                        "title",
                        "Product Id",
                        "type",
                        "string")),
                "required",
                array("product_id"),
                "title",
                "ProductGetParams",
                "type",
                "object"))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                "读取商品、变体和库存关联信息。",
                "提供按 SKU 的唯一变体解析，展示重复 SKU 与子连接截断。",
                "",
                "ready",
                List.of(),
                CapabilityReview.Depth.BASIC,
                "返回预定义 GraphQL 的订单或商品节点。",
                "业务关联和嵌套连接完整性仍需调用方处理。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                        63,
                        "case \"orders.get\""),
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                        69,
                        "case \"products.get\""))))
        .build();
  }

  private static BuiltinOperation productsList() {
    return operation("shopify.products.list")
        .requestExample(
            object(
                "store", "example-shop.myshopify.com",
                "query", "status:active",
                "limit", 20))
        .summary("商品列表")
        .quota("120/min")
        .retries(3)
        .since("2026-10")
        .category("商品")
        .order(10)
        .cost("none")
        .tags("read")
        .params(
            object(
                "additionalProperties",
                false,
                "properties",
                object(
                    "store",
                    object(
                        "anyOf",
                        array(object("maxLength", 255, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "目标店铺，必须与本实例实际授权店铺一致",
                        "title",
                        "Store"),
                    "limit",
                    object(
                        "default",
                        20,
                        "description",
                        "每页数量；要带出每个商品的变体 SKU，实际每页按 50 封顶（Shopify 单查询成本上限）",
                        "maximum",
                        250,
                        "minimum",
                        1,
                        "title",
                        "Limit",
                        "type",
                        "integer"),
                    "query",
                    object(
                        "anyOf",
                        array(object("maxLength", 200, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "Shopify 搜索语法，如 status:active",
                        "title",
                        "Query"),
                    "after",
                    object(
                        "anyOf",
                        array(object("maxLength", 2048, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "上一页 pageInfo.endCursor，用于下一页",
                        "title",
                        "After"),
                    "sort_key",
                    object(
                        "anyOf",
                        array(
                            object(
                                "enum",
                                array(
                                    "CREATED_AT",
                                    "ID",
                                    "INVENTORY_TOTAL",
                                    "PRODUCT_TYPE",
                                    "PUBLISHED_AT",
                                    "RELEVANCE",
                                    "TITLE",
                                    "UPDATED_AT",
                                    "VENDOR"),
                                "type",
                                "string"),
                            object("type", "null")),
                        "default",
                        null,
                        "description",
                        "产品排序字段；query 有全文搜索时可用 RELEVANCE",
                        "title",
                        "Sort Key"),
                    "reverse",
                    object(
                        "default",
                        false,
                        "description",
                        "是否反向排序",
                        "title",
                        "Reverse",
                        "type",
                        "boolean")),
                "title",
                "ProductListParams",
                "type",
                "object"))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                "返回商品页和 GraphQL page_info。",
                "优先用 collect 自动翻商品根页，再按需要补齐变体。",
                "不能把根分页完成等同于全部嵌套变体已读取。",
                "recommended",
                List.of("shopify.products.collect"),
                CapabilityReview.Depth.ENHANCED,
                "将根连接转成 items 和 page_info。",
                "仅根分页；订单行和变体等嵌套连接仍受查询 first 限制。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                        128,
                        "private Object list("))))
        .build();
  }

  private static BuiltinOperation refundsCreate() {
    return operation("shopify.refunds.create")
        .requestExample(
            object(
                "store", "example-shop.myshopify.com",
                "order_id", "gid://shopify/Order/1000000001",
                "amount", "10.00",
                "note", "部分商品退款",
                "notify", false,
                "confirm", true))
        .summary("发起退款（不可逆，必须 confirm=true）")
        .description(
            "会先查订单算「可退余额」并用原始 SALE 流水做 parentId。amount 必填且不能超过余额；restock=true 才把货退回库存。retry_max=0：退款不可重试，重试就是重复退钱。")
        .quota("30/min")
        .sensitive(true)
        .idempotent(true)
        .retries(0)
        .since("2026-10")
        .category("订单")
        .order(20)
        .cost("none")
        .tags("write", "money")
        .params(
            object(
                "additionalProperties",
                false,
                "properties",
                object(
                    "store",
                    object(
                        "anyOf",
                        array(object("maxLength", 255, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "目标店铺，必须与本实例实际授权店铺一致",
                        "title",
                        "Store"),
                    "order_id",
                    object(
                        "description",
                        "gid://shopify/Order/123",
                        "title",
                        "Order Id",
                        "type",
                        "string"),
                    "amount",
                    object(
                        "description",
                        "退款金额（正数，字符串避免浮点误差），必须 ≤ 可退余额",
                        "title",
                        "Amount",
                        "type",
                        "string"),
                    "currency",
                    object(
                        "type",
                        "string",
                        "pattern",
                        "^[A-Z]{3}$",
                        "description",
                        "调用方订单金额币种，提供时必须与 Shopify 订单币种一致",
                        "title",
                        "Currency"),
                    "refund_target",
                    object(
                        "type",
                        "string",
                        "enum",
                        array("original", "store_credit"),
                        "description",
                        "默认原路退款；正式客服订单退款可选退至订单客户的 Shopify 店铺余额",
                        "title",
                        "Refund Target"),
                    "note",
                    object(
                        "anyOf",
                        array(object("maxLength", 255, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "退款备注（写进 Shopify 退款记录）",
                        "title",
                        "Note"),
                    "notify",
                    object(
                        "default",
                        true,
                        "description",
                        "是否邮件通知客户",
                        "title",
                        "Notify",
                        "type",
                        "boolean"),
                    "restock",
                    object(
                        "default",
                        false,
                        "description",
                        "是否把货退回库存（true 会改库存）",
                        "title",
                        "Restock",
                        "type",
                        "boolean"),
                    "confirm",
                    object(
                        "default",
                        false,
                        "description",
                        "二次确认：必须显式传 true，否则拒绝执行",
                        "title",
                        "Confirm",
                        "type",
                        "boolean"),
                    "idempotency_key",
                    object(
                        "anyOf",
                        array(object("maxLength", 64, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "幂等键（Shopify @idempotent 用）。不传则网关生成 uuid；同一 key 重复调用 Shopify 返回同一笔退款，不会重复退钱",
                        "title",
                        "Idempotency Key")),
                "required",
                array("order_id", "amount"),
                "title",
                "RefundCreateParams",
                "type",
                "object"))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                "已读取订单余额及成功 SALE 流水，校验可退金额并构造退款/退库请求。",
                "补独立的退款计划、强制稳定业务编号、多支付分摊和逐项退库。",
                "退款不可逆；当前 restock=true 使用当前订单行数量，需明确业务范围。",
                "enhance",
                List.of(),
                CapabilityReview.Depth.DEEP,
                "读取订单余额和成功 SALE 流水，检查可退金额并构建退款/退库请求。",
                "默认随机生成供应商幂等键；多支付分摊和逐项退库未封装，restock=true 使用当前订单行数量。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                        269,
                        "private Object refund("))))
        .build();
  }

  private static BuiltinOperation refundsQuote() {
    return operation("shopify.refunds.quote")
        .summary("预览原币退款和混合支付分配")
        .description("与 Python common-api a65dedb 保持同一原币退款方案、参数契约和独立 Credit 凭证；写操作禁止自动重试。")
        .category("退款")
        .order(30)
        .officialDocs("https://shopify.dev/docs/api/admin-graphql/2026-07/mutations/refundCreate")
        .tags("read")
        .params(
            refundPlanSchema(
                refundPlanProperties(),
                array("store", "order_id"),
                "QuoteParams",
                array(
                    object(
                        "store", "example-shop.myshopify.com",
                        "order_id", "gid://shopify/Order/1"))))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyRefundMethods.java",
                "按客户原币及本位币预计算折扣、税费、运费、支付渠道和余额，生成可跨 Java/Python 校验的方案指纹。",
                "业务侧保持不可变审批及唯一资金执行方，核对原支付和分步骤真实资金回执。",
                "正式店铺资金操作需要精确授权和真实账号联调。",
                "enhance",
                List.of(),
                CapabilityReview.Depth.DEEP,
                "按客户原币及本位币预计算折扣、税费、运费、支付渠道和余额，生成可跨 Java/Python 校验的方案指纹。",
                "业务审批和正式财务通道联调由调用方完成；本地模拟不代表真实出款验收。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyRefundMethods.java",
                        36,
                        "public Map<String, Object> quote("))))
        .build();
  }

  private static BuiltinOperation refundsExecutePlan() {
    var properties = refundPlanProperties();
    properties.set("amount", object("title", "Amount", "type", "string"));
    properties.set("currency", object("pattern", "^[A-Z]{3}$", "title", "Currency", "type", "string"));
    properties.set("quote_hash", object("pattern", "^[a-f0-9]{64}$", "title", "Quote Hash", "type", "string"));
    properties.set("confirm", object("default", false, "title", "Confirm", "type", "boolean"));
    properties.set("idempotency_key", object(
                    "pattern", "^[A-Za-z0-9_-]{1,64}$",
                    "title", "Idempotency Key",
                    "type", "string"));
    properties.set("note", object("default", "", "maxLength", 255, "title", "Note", "type", "string"));
    properties.set("notify", object("default", false, "title", "Notify", "type", "boolean"));
    return operation("shopify.refunds.execute_plan")
        .summary("执行已确认的原币退款方案")
        .description("与 Python common-api a65dedb 保持同一原币退款方案、参数契约和独立 Credit 凭证；写操作禁止自动重试。")
        .quota("30/min")
        .sensitive(true)
        .idempotent(true)
        .retries(0)
        .category("退款")
        .order(30)
        .officialDocs("https://shopify.dev/docs/api/admin-graphql/2026-07/mutations/refundCreate")
        .tags("write", "money")
        .params(
            refundPlanSchema(
                properties,
                array(
                    "store",
                    "order_id",
                    "amount",
                    "currency",
                    "quote_hash",
                    "idempotency_key"),
                "ExecuteParams",
                array(
                    object(
                        "store", "example-shop.myshopify.com",
                        "order_id", "gid://shopify/Order/1",
                        "amount", "100.00",
                        "currency", "EUR",
                        "quote_hash",
                        "0000000000000000000000000000000000000000000000000000000000000000",
                        "confirm", true,
                        "idempotency_key", "refund-RMA-20261101-001"))))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyRefundMethods.java",
                "执行前复核原币、余额与方案指纹，按原支付分配或全部转店铺 Credit，回传资金和运费原始回执。",
                "业务侧保持不可变审批及唯一资金执行方，核对原支付和分步骤真实资金回执。",
                "正式店铺资金操作需要精确授权和真实账号联调。",
                "enhance",
                List.of(),
                CapabilityReview.Depth.DEEP,
                "执行前复核原币、余额与方案指纹，按原支付分配或全部转店铺 Credit，回传资金和运费原始回执。",
                "业务审批和正式财务通道联调由调用方完成；本地模拟不代表真实出款验收。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyRefundMethods.java",
                        69,
                        "public Map<String, Object> execute("))))
        .build();
  }

  private static BuiltinOperation storeCredit() {
    return operation("shopify.store_credit.credit")
        .summary("向订单客户额外发放店铺 Credit")
        .description("与 Python common-api a65dedb 保持同一原币退款方案、参数契约和独立 Credit 凭证；写操作禁止自动重试。")
        .quota("30/min")
        .sensitive(true)
        .idempotent(true)
        .retries(0)
        .category("退款")
        .order(30)
        .officialDocs("https://shopify.dev/docs/api/admin-graphql/2026-07/mutations/refundCreate")
        .tags("write", "money", "idempotency_required")
        .params(
            object(
                "additionalProperties", false,
                "properties",
                object(
                    "store",
                    object(
                        "maxLength", 255,
                        "minLength", 1,
                        "title", "Store",
                        "type", "string"),
                    "order_id",
                    object(
                        "pattern", "^gid://shopify/Order/[0-9]+$",
                        "title", "Order Id",
                        "type", "string"),
                    "amount", object("title", "Amount", "type", "string"),
                    "currency",
                    object("pattern", "^[A-Z]{3}$", "title", "Currency", "type", "string"),
                    "customer_id",
                    object(
                        "pattern", "^gid://shopify/Customer/[0-9]+$",
                        "title", "Customer Id",
                        "type", "string"),
                    "confirm", object("default", false, "title", "Confirm", "type", "boolean")),
                "required", array("store", "order_id", "amount", "currency", "customer_id"),
                "title", "CreditParams",
                "type", "object",
                "examples",
                array(
                    object(
                        "store", "example-shop.myshopify.com",
                        "order_id", "gid://shopify/Order/1",
                        "customer_id", "gid://shopify/Customer/2",
                        "amount", "20.00",
                        "currency", "EUR",
                        "confirm", true))))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyRefundMethods.java",
                "独立发放额外店铺 Credit，关联订单客户和原币；核心执行器先持久化占位，结果未知时阻止重发。",
                "业务侧保持不可变审批及唯一资金执行方，核对原支付和分步骤真实资金回执。",
                "正式店铺资金操作需要精确授权和真实账号联调。",
                "enhance",
                List.of(),
                CapabilityReview.Depth.DEEP,
                "独立发放额外店铺 Credit，关联订单客户和原币；核心执行器先持久化占位，结果未知时阻止重发。",
                "业务审批和正式财务通道联调由调用方完成；本地模拟不代表真实出款验收。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyRefundMethods.java",
                        134,
                        "public Map<String, Object> credit("))))
        .build();
  }

  private static ObjectNode refundPlanProperties() {
    return object(
            "store", object("maxLength", 255, "minLength", 1, "title", "Store", "type", "string"),
            "order_id",
            object(
                "pattern", "^gid://shopify/Order/[0-9]+$",
                "title", "Order Id",
                "type", "string"),
            "target",
            object(
                "default", "original",
                "enum", array("original", "store_credit"),
                "title", "Target",
                "type", "string"),
            "amount",
            object(
                "anyOf", array(object("type", "string"), object("type", "null")),
                "default", null,
                "title", "Amount"),
            "currency",
            object(
                "anyOf",
                array(
                    object("pattern", "^[A-Z]{3}$", "type", "string"),
                    object("type", "null")),
                "default", null,
                "title", "Currency"),
            "items",
            object(
                "items", object("$ref", "#/$defs/Line"),
                "maxItems", 100,
                "title", "Items",
                "type", "array",
                "default", array()),
            "refund_shipping",
            object("default", false, "title", "Refund Shipping", "type", "boolean"),
            "allocations",
            object(
                "items", object("$ref", "#/$defs/Allocation"),
                "maxItems", 250,
                "title", "Allocations",
                "type", "array",
                "default", array()));
  }

  private static ObjectNode refundPlanSchema(
      ObjectNode properties, ArrayNode required, String title, ArrayNode examples) {
    return object(
        "$defs",
        object(
            "Allocation",
            object(
                "additionalProperties", false,
                "properties",
                object(
                    "parent_id",
                    object(
                        "pattern", "^gid://shopify/OrderTransaction/[0-9]+$",
                        "title", "Parent Id",
                        "type", "string"),
                    "amount", object("title", "Amount", "type", "string")),
                "required", array("parent_id", "amount"),
                "title", "Allocation",
                "type", "object"),
            "Line",
            object(
                "additionalProperties", false,
                "properties",
                object(
                    "line_item_id",
                    object(
                        "pattern", "^gid://shopify/LineItem/[0-9]+$",
                        "title", "Line Item Id",
                        "type", "string"),
                    "quantity",
                    object(
                        "maximum", 10000,
                        "minimum", 1,
                        "title", "Quantity",
                        "type", "integer")),
                "required", array("line_item_id", "quantity"),
                "title", "Line",
                "type", "object")),
        "additionalProperties", false,
        "properties", properties,
        "required", required,
        "title", title,
        "type", "object",
        "examples", examples);
  }

  private static BuiltinOperation refundsList() {
    return operation("shopify.refunds.list")
        .requestExample(
            object(
                "store", "example-shop.myshopify.com",
                "limit", 20,
                "query", "name:#1001"))
        .summary("拉退款记录（含退款明细/原因备注/支付渠道）")
        .description(
            "Shopify GraphQL 没有顶层 refunds 查询，Refund 只能挂在 Order 下，所以这里按订单翻页再摊平成「一行一笔退款」。用 query 传 updated_at:>=时间 做增量；翻页用返回的 page_info.endCursor 传 after。")
        .quota("120/min")
        .retries(3)
        .since("2026-10")
        .category("退款")
        .order(10)
        .cost("none")
        .tags("read")
        .params(
            object(
                "additionalProperties",
                false,
                "description",
                "退款没有顶层查询：Shopify 的 Refund 只能挂在 Order 下，所以按订单翻页再摊平。",
                "properties",
                object(
                    "order_ids",
                    object(
                        "type", "array",
                        "description", "指定订单 GID 时返回各订单成功退款汇总，与 query/after 互斥",
                        "minItems", 1,
                        "maxItems", 25,
                        "uniqueItems", true,
                        "items", object("type", "string", "pattern", "^gid://shopify/Order/[1-9][0-9]*$")),
                    "store",
                    object(
                        "anyOf",
                        array(object("maxLength", 255, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "目标店铺，必须与本实例实际授权店铺一致",
                        "title",
                        "Store"),
                    "limit",
                    object(
                        "default",
                        50,
                        "description",
                        "每页订单数，Shopify GraphQL 最大 250",
                        "maximum",
                        250,
                        "minimum",
                        1,
                        "title",
                        "Limit",
                        "type",
                        "integer"),
                    "query",
                    object(
                        "anyOf",
                        array(object("maxLength", 500, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "Shopify 订单搜索语法，如 updated_at:>=2026-10-01T00:00:00Z 或 financial_status:refunded",
                        "title",
                        "Query"),
                    "after",
                    object(
                        "anyOf",
                        array(object("maxLength", 2048, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "上一页 pageInfo.endCursor",
                        "title",
                        "After")),
                "title",
                "RefundListParams",
                "type",
                "object"))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                "把按订单查询的退款展平成业务记录并附带订单。",
                "设计双层游标：根订单页与页内退款偏移，再提供 collect。",
                "当前游标以订单为单位；退款数量可能大于 limit，不能套用通用收集器。",
                "enhance",
                List.of(),
                CapabilityReview.Depth.ENHANCED,
                "整理退货/退款查询；退款展平时附带订单信息。",
                "退款游标属于根订单且子记录有独立数量，未提供双层续传与所有内连接补齐。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                        128,
                        "private Object list("))))
        .build();
  }

  private static BuiltinOperation returnsList() {
    return operation("shopify.returns.list")
        .requestExample(
            object(
                "store", "example-shop.myshopify.com",
                "limit", 20,
                "query", "name:#1001"))
        .summary("拉退货单（含退货原因/状态/明细 SKU）")
        .description(
            "需要 Shopify 后台给应用勾 read_returns 权限，否则返回 ACCESS_DENIED。用 query 传 created_at:>=时间 做增量；翻页用 page_info.endCursor。")
        .quota("120/min")
        .retries(3)
        .since("2026-10")
        .category("退货")
        .order(10)
        .cost("none")
        .tags("read")
        .params(
            object(
                "additionalProperties",
                false,
                "properties",
                object(
                    "store",
                    object(
                        "anyOf",
                        array(object("maxLength", 255, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "目标店铺，必须与本实例实际授权店铺一致",
                        "title",
                        "Store"),
                    "limit",
                    object(
                        "default",
                        50,
                        "description",
                        "每页数量，Shopify GraphQL 最大 250",
                        "maximum",
                        250,
                        "minimum",
                        1,
                        "title",
                        "Limit",
                        "type",
                        "integer"),
                    "query",
                    object(
                        "anyOf",
                        array(object("maxLength", 500, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "退货搜索语法，如 created_at:>=2026-10-01 或 status:OPEN；需要 read_returns 权限",
                        "title",
                        "Query"),
                    "after",
                    object(
                        "anyOf",
                        array(object("maxLength", 2048, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "上一页 pageInfo.endCursor",
                        "title",
                        "After")),
                "title",
                "ReturnListParams",
                "type",
                "object"))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                "读取退货单及退货原因、状态与明细。",
                "独立处理退货根连接及明细连接，提供 coverage 和续传。",
                "嵌套连接仍有上限，本次未套通用 collect。",
                "enhance",
                List.of(),
                CapabilityReview.Depth.ENHANCED,
                "整理退货/退款查询；退款展平时附带订单信息。",
                "退款游标属于根订单且子记录有独立数量，未提供双层续传与所有内连接补齐。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/shopify/ShopifyAdapter.java",
                        128,
                        "private Object list("))))
        .build();
  }

  private static BuiltinOperation ordersCollect() {
    return operation("shopify.orders.collect")
        .summary("自动分页汇总：按更新时间增量拉订单列表（含明细/支付流水/客户/地址）")
        .description(
            "自动分页、统一 items/page/errors；支持 max_items、max_pages 与签名续传游标。仅扫描根记录，嵌套资源遵循原接口的范围。读取能力独立授权，保留原接口兼容。")
        .quota("120/min")
        .timeout(90)
        .category("业务聚合")
        .order(-50)
        .sourceOperation("shopify.orders.list")
        .tags("read", "business", "collection")
        .params(
            object(
                "type",
                "object",
                "additionalProperties",
                false,
                "properties",
                object(
                    "store",
                    object(
                        "anyOf",
                        array(object("maxLength", 255, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "目标店铺，必须与本实例实际授权店铺一致",
                        "title",
                        "Store"),
                    "query",
                    object(
                        "anyOf",
                        array(object("maxLength", 500, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "Shopify 搜索语法，如 updated_at:>=2026-10-01T00:00:00Z 或 status:open",
                        "title",
                        "Query"),
                    "sort_key",
                    object(
                        "anyOf",
                        array(
                            object(
                                "enum",
                                array("CREATED_AT", "ID", "UPDATED_AT", "TOTAL_PRICE"),
                                "type",
                                "string"),
                            object("type", "null")),
                        "default",
                        "UPDATED_AT",
                        "description",
                        "默认按更新时间升序，便于用游标增量",
                        "title",
                        "Sort Key"),
                    "reverse",
                    object(
                        "default",
                        false,
                        "description",
                        "是否反向排序",
                        "title",
                        "Reverse",
                        "type",
                        "boolean"),
                    "page_size",
                    object("type", "integer", "default", 50, "minimum", 1, "maximum", 1000),
                    "max_items",
                    object("type", "integer", "default", 100, "minimum", 1, "maximum", 1000),
                    "max_pages",
                    object("type", "integer", "default", 10, "minimum", 1, "maximum", 100),
                    "resume_cursor",
                    object(
                        "type",
                        "string",
                        "minLength",
                        0,
                        "maxLength",
                        16000,
                        "description",
                        "回传 page.next_cursor；绑定调用系统和筛选条件")),
                "required",
                array(),
                "examples",
                array(
                    object(
                        "store", "example-shop.myshopify.com",
                        "query", "status:open",
                        "sort_key", "UPDATED_AT",
                        "reverse", true,
                        "page_size", 20,
                        "max_items", 100,
                        "max_pages", 5))))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/support/BusinessWorkflows.java",
                "自动分页、统一 items/page/errors；支持 max_items、max_pages 与签名续传游标。仅扫描根记录，嵌套资源遵循原接口的范围。读取能力独立授权，保留原接口兼容。",
                "使用接入文档和 Python/TypeScript SDK；保留稳定业务编号、续传游标与逐项错误。",
                "自动翻页覆盖根记录；嵌套连接、供应商可见范围和来源快照仍有各自限制。",
                "recommended",
                List.of(),
                CapabilityReview.Depth.ENHANCED,
                "在固定只读能力上增加上限、分页、去重、统一返回和签名续传。",
                "只补根订单页，嵌套商品行和交易有 first 上限。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/support/BusinessWorkflows.java",
                        101,
                        "public Object invoke("),
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/support/BusinessWorkflows.java",
                        327,
                        "\"root_records\""))))
        .build();
  }

  private static BuiltinOperation productsCollect() {
    return operation("shopify.products.collect")
        .summary("自动分页汇总：商品列表")
        .description(
            "自动分页、统一 items/page/errors；支持 max_items、max_pages 与签名续传游标。仅扫描根记录，嵌套资源遵循原接口的范围。读取能力独立授权，保留原接口兼容。")
        .quota("120/min")
        .timeout(90)
        .category("业务聚合")
        .order(-50)
        .sourceOperation("shopify.products.list")
        .tags("read", "business", "collection")
        .params(
            object(
                "type",
                "object",
                "additionalProperties",
                false,
                "properties",
                object(
                    "store",
                    object(
                        "anyOf",
                        array(object("maxLength", 255, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "目标店铺，必须与本实例实际授权店铺一致",
                        "title",
                        "Store"),
                    "query",
                    object(
                        "anyOf",
                        array(object("maxLength", 200, "type", "string"), object("type", "null")),
                        "default",
                        null,
                        "description",
                        "Shopify 搜索语法，如 status:active",
                        "title",
                        "Query"),
                    "sort_key",
                    object(
                        "anyOf",
                        array(
                            object(
                                "enum",
                                array(
                                    "CREATED_AT",
                                    "ID",
                                    "INVENTORY_TOTAL",
                                    "PRODUCT_TYPE",
                                    "PUBLISHED_AT",
                                    "RELEVANCE",
                                    "TITLE",
                                    "UPDATED_AT",
                                    "VENDOR"),
                                "type",
                                "string"),
                            object("type", "null")),
                        "default",
                        null,
                        "description",
                        "产品排序字段；query 有全文搜索时可用 RELEVANCE",
                        "title",
                        "Sort Key"),
                    "reverse",
                    object(
                        "default",
                        false,
                        "description",
                        "是否反向排序",
                        "title",
                        "Reverse",
                        "type",
                        "boolean"),
                    "page_size",
                    object("type", "integer", "default", 50, "minimum", 1, "maximum", 1000),
                    "max_items",
                    object("type", "integer", "default", 100, "minimum", 1, "maximum", 1000),
                    "max_pages",
                    object("type", "integer", "default", 10, "minimum", 1, "maximum", 100),
                    "resume_cursor",
                    object(
                        "type",
                        "string",
                        "minLength",
                        0,
                        "maxLength",
                        16000,
                        "description",
                        "回传 page.next_cursor；绑定调用系统和筛选条件")),
                "required",
                array(),
                "examples",
                array(
                    object(
                        "store", "example-shop.myshopify.com",
                        "query", "status:active",
                        "page_size", 20,
                        "max_items", 100,
                        "max_pages", 5))))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/support/BusinessWorkflows.java",
                "自动分页、统一 items/page/errors；支持 max_items、max_pages 与签名续传游标。仅扫描根记录，嵌套资源遵循原接口的范围。读取能力独立授权，保留原接口兼容。",
                "使用接入文档和 Python/TypeScript SDK；保留稳定业务编号、续传游标与逐项错误。",
                "自动翻页覆盖根记录；嵌套连接、供应商可见范围和来源快照仍有各自限制。",
                "recommended",
                List.of(),
                CapabilityReview.Depth.ENHANCED,
                "在固定只读能力上增加上限、分页、去重、统一返回和签名续传。",
                "只补商品根页，大量变体需独立翻子连接。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/support/BusinessWorkflows.java",
                        101,
                        "public Object invoke("),
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/support/BusinessWorkflows.java",
                        327,
                        "\"root_records\""))))
        .build();
  }
}
