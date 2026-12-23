package group.cyt.common.module.adapter.aliexpress;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * 速卖通客服 OpenAPI 1.0.0 的资源、筛选和返回字段白名单。新增资源需显式审核。
 *
 * @author Codex
 * @date 2026-12-22 19:34:20
 */
final class AliexpressCsResources {
    private AliexpressCsResources() {}

    record Resource(List<String> filters, List<String> fields) {
        Resource(String filters, String fields) {
            this(filters.isEmpty() ? List.of() : Arrays.asList(filters.split(" ")), Arrays.asList(fields.split(" ")));
        }
    }

    static final Map<String, Resource> RESOURCES = Map.ofEntries(
        Map.entry("orders", new Resource("parent_order_id",
                "seller_id record_id parent_order_id order_created_at paid_at modified_at trade_end_at order_status buyer_country order_amount order_currency logistics_status issue_status buyer_ref")),
        Map.entry("items", new Resource("parent_order_id child_order_id product_id",
                "seller_id record_id parent_order_id child_order_id order_created_at product_id product_title detail_sku list_sku quantity unit_price price_currency item_status delivery_status")),
        Map.entry("item-specs", new Resource("parent_order_id child_order_id product_id",
                "seller_id record_id parent_order_id child_order_id product_id sku position attribute_id attribute_name attribute_value_id attribute_value")),
        Map.entry("buyers", new Resource("",
                "seller_id record_id buyer_country order_count first_order_at latest_order_at latest_parent_order_id buyer_ref")),
        Map.entry("reviews", new Resource("parent_order_id child_order_id product_id",
                "seller_id record_id parent_order_id child_order_id product_id rating reviewed_at created_at updated_at buyer_feedback buyer_reply seller_reply buyer_ref")),
        Map.entry("disputes", new Resource("parent_order_id child_order_id issue_id product_id",
                "seller_id record_id parent_order_id child_order_id issue_id created_at modified_at product_id issue_reason_id reason_cn reason_en issue_type issue_status reverse_status timeout_type timeout_at buyer_ref")),
        Map.entry("dispute-steps", new Resource("parent_order_id child_order_id issue_id",
                "seller_id record_id parent_order_id child_order_id issue_id position action_at action_type submitter_type has_buyer_video has_seller_video")),
        Map.entry("dispute-solutions", new Resource("parent_order_id child_order_id issue_id",
                "seller_id record_id parent_order_id child_order_id issue_id solution_source solution_id solution_type created_at updated_at proposed_refund refund_currency reached_at solution_status")),
        Map.entry("dispute-messages", new Resource("parent_order_id child_order_id issue_id",
                "seller_id record_id parent_order_id child_order_id issue_id message_at submitter_type action_type content")),
        Map.entry("item-messages", new Resource("parent_order_id child_order_id product_id",
                "seller_id record_id parent_order_id child_order_id product_id order_created_at buyer_memo list_memo")),
        Map.entry("order-notes", new Resource("parent_order_id",
                "seller_id record_id parent_order_id order_created_at order_memo")),
        Map.entry("shipments", new Resource("parent_order_id tracking_no",
                "seller_id record_id parent_order_id order_created_at position tracking_no service_code carrier_service destination_country sent_at receive_status received_at")),
        Map.entry("logistics-orders", new Resource("parent_order_id international_tracking_no",
                "seller_id record_id parent_order_id logistics_order_id international_tracking_no international_service logistics_order_status created_at closed_at destination_country")),
        Map.entry("tracking", new Resource("parent_order_id tracking_no",
                "seller_id record_id parent_order_id tracking_no service_code country receive_status query_status event_count")),
        Map.entry("events", new Resource("parent_order_id tracking_no",
                "seller_id record_id tracking_record_id parent_order_id tracking_no service_code country event_position event_date action_code event_desc")),
        Map.entry("refund-orders", new Resource("parent_order_id",
                "seller_id record_id parent_order_id order_created_at refund_at refund_status refund_type cash_refund cash_currency coupon_refund coupon_currency")),
        Map.entry("refund-items", new Resource("parent_order_id child_order_id product_id",
                "seller_id record_id parent_order_id child_order_id product_id sku order_created_at refund_at refund_status refund_type cash_refund cash_currency coupon_refund coupon_currency")),
        Map.entry("returns", new Resource("parent_order_id child_order_id issue_id return_no",
                "seller_id record_id parent_order_id child_order_id issue_id issue_created_at return_no return_carrier reverse_status issue_status")),
        Map.entry("products", new Resource("product_id",
                "seller_id record_id product_id product_title product_status category_id created_at modified_at captured_at")),
        Map.entry("skus", new Resource("product_id",
                "seller_id record_id product_id sku_position sku_record_id sku stock_status")),
        Map.entry("sku-specs", new Resource("product_id",
                "seller_id record_id product_id sku_position sku_record_id sku spec_position attribute_id attribute_value_id parent_attribute_id parent_value_id")),
        Map.entry("managed-products", new Resource("product_id",
                "seller_id record_id product_id category_id product_status created_at modified_at captured_at")),
        Map.entry("managed-titles", new Resource("product_id",
                "seller_id record_id product_id locale product_title")),
        Map.entry("managed-skus", new Resource("product_id",
                "seller_id record_id product_id sku_position sku_record_id sku_id sku status")),
        Map.entry("managed-specs", new Resource("product_id",
                "seller_id record_id product_id sku_position sku_id sku spec_position attribute_id attribute_name attribute_value_id attribute_value")),
        Map.entry("evidence", new Resource("parent_order_id issue_id child_order_id",
                "seller_id record_id message_record_id parent_order_id issue_id child_order_id priority clue_type has_explicit_url")),
        Map.entry("product-images", new Resource("product_id",
                "seller_id record_id product_id position image_url")),
        Map.entry("managed-images", new Resource("product_id",
                "seller_id record_id product_id position image_url")),
        Map.entry("related-orders", new Resource("parent_order_id",
                "seller_id record_id parent_order_id order_created_at date_source")),
        Map.entry("refund-order-supplements", new Resource("parent_order_id",
                "seller_id record_id parent_order_id order_created_at refund_at refund_status refund_type cash_refund cash_currency coupon_refund coupon_currency")),
        Map.entry("refund-item-supplements", new Resource("parent_order_id child_order_id product_id",
                "seller_id record_id parent_order_id child_order_id product_id sku order_created_at refund_at refund_status refund_type cash_refund cash_currency coupon_refund coupon_currency")),
        Map.entry("ordered-products", new Resource("product_id",
                "seller_id record_id product_id sku product_title item_count first_ordered_at last_ordered_at")));
}
