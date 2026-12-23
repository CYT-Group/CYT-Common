package group.cyt.common.module.registry.catalog.platform;

import group.cyt.common.module.registry.catalog.BuiltinOperation;
import group.cyt.common.module.registry.catalog.CapabilityReview;
import group.cyt.common.module.registry.catalog.CatalogBuilder;
import group.cyt.common.module.registry.catalog.ContractNodes;
import group.cyt.common.module.registry.catalog.PlatformCatalog;
import java.util.List;

/**
 * 财务速卖通客服只读服务与卖家开放平台的授权、额度和响应契约分别管理。
 *
 * @author Codex
 * @date 2026-12-22 19:34:45
 */
public final class AliexpressCsCatalog implements PlatformCatalog {
    private static final String SOURCE =
            "src/main/java/group/cyt/common/module/adapter/aliexpress/AliexpressCsAdapter.java";
    private static final String KEY = "aliexpresscs.resources.list";

    @Override
    public void register(CatalogBuilder catalog) {
        catalog.platform("aliexpresscs", "速卖通客服只读数据", "60/min");
        var properties = ContractNodes.object(
                "resource", ContractNodes.object("type", "string", "enum", ContractNodes.array(
                        "shops", "orders", "items", "item-specs", "buyers",
                        "reviews", "disputes", "dispute-steps", "dispute-solutions", "dispute-messages",
                        "item-messages", "order-notes", "shipments", "logistics-orders", "tracking",
                        "events", "refund-orders", "refund-items", "returns", "products",
                        "skus", "sku-specs", "managed-products", "managed-titles", "managed-skus",
                        "managed-specs", "evidence", "product-images", "managed-images", "related-orders",
                        "refund-order-supplements", "refund-item-supplements", "ordered-products")),
                "seller_id", ContractNodes.object("type", "string", "pattern", "^[0-9]{1,32}$"),
                "page_size", ContractNodes.object("type", "integer", "minimum", 1, "maximum", 200),
                "cursor", ContractNodes.object("type", "string", "minLength", 1, "maxLength", 1200));
        for (String filter : List.of("child_order_id",
                "international_tracking_no",
                "issue_id",
                "parent_order_id",
                "product_id",
                "return_no",
                "tracking_no")) {
            properties.set(filter, ContractNodes.object("type", "string", "minLength", 1, "maxLength", 128));
        }
        catalog.operation(BuiltinOperation.operation(KEY)
                .summary("读取速卖通授权店铺和业务记录")
                .description("先读取 shops，其他资源必须指定 seller_id。按资源精确筛选，沿用原条件传入下一页游标。")
                .requestExample(ContractNodes.object("resource", "shops"))
                .quota("60/min").timeout(21).retries(0).since("2026-12").category("客服")
                .order(1).cost("none").tags("read").sensitive(true)
                .params(ContractNodes.object("type", "object", "additionalProperties", false,
                        "required", ContractNodes.array("resource"), "properties", properties))
                .review(new CapabilityReview(SOURCE, "按财务授权查询店铺和资源。",
                        "查看评价、子单留言、纠纷、物流及退货状态。", "没有在线聊天、改订单和发货写权限。",
                        "enhance", List.of(KEY), CapabilityReview.Depth.ENHANCED,
                        "每个调用系统单独授权，按卖家校验返回行。", "需运行身份、系统专属密钥及文字授权。",
                        List.of(new CapabilityReview.Evidence(SOURCE, 24, "class AliexpressCsAdapter"))))
                .build());
    }
}
