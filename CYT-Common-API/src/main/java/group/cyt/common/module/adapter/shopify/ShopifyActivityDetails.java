package group.cyt.common.module.adapter.shopify;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.web.util.HtmlUtils;

/**
 * 仅向客服返回事件说明和可展示的明细，不转发内部备注、原始参数或链接。
 *
 * @author Codex
 * @date 2026-12-22 19:29:58
 */
final class ShopifyActivityDetails {
    private static final int MAX_DETAILS = 40;
    private static final Set<String> DISPLAY_KEYS = Set.of(
            "title", "label", "description", "text", "name", "value", "amount", "currency",
            "currency_code", "currencyCode", "quantity", "sku", "gateway", "status", "reason", "type",
            "tracking_number", "trackingNumber", "tracking_company", "trackingCompany", "payment_method",
            "subject", "recipient", "email_type", "message_type", "shipping_method", "transaction_id");

    private ShopifyActivityDetails() {}

    static void append(Map<String, Object> row, Map<String, Object> event) {
        String action = JsonUtils.str(event, "action");
        if (action.isBlank() || Set.of("comment", "note_created", "note", "email", "changed", "edited", "updated")
                .contains(action)) {
            return;
        }
        String summary = plainText(row.get("message"));
        // 不把联系邮箱的历史变更当成通知的收件人。
        if ("mail_sent".equals(action) && !summary.matches("(?is).*(sent|emailed|发送|发出).*")) {
            return;
        }
        if (!summary.isBlank()) {
            event.put("summary", summary);
        }
        List<String> details = new ArrayList<>();
        if ("mail_sent".equals(action)) {
            String kind = mailSubject(summary);
            if (!kind.isBlank()) {
                details.add(kind);
            }
        }
        appendContent(row.get("secondaryMessage"), details);
        appendContent(row.get("additionalContent"), details);
        if (!details.isEmpty()) {
            event.put("details", details);
        }
    }

    private static String mailSubject(String summary) {
        String lower = summary.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("shipping confirmation")) return "发货确认邮件";
        if (lower.contains("order confirmation")) return "订单确认邮件";
        if (lower.contains("shipment delivered")) return "包裹签收通知";
        if (lower.contains("out for delivery")) return "派送中通知";
        return "";
    }

    // Shopify 以字符串返回序列化的组件树。只提取可见文本，忽略链接和内部配置。
    private static void appendContent(Object value, List<String> details) {
        if (value instanceof String raw) {
            String content = raw.strip();
            if (content.isBlank() || content.equals("null") || content.length() > 131072) return;
            if (content.startsWith("{") || content.startsWith("[")) {
                try {
                    value = JsonUtils.parse(content);
                } catch (GatewayException invalid) {
                    return;
                }
            }
        }
        if (value instanceof Map<?, ?> map && map.containsKey("root_component")) {
            component(map.get("root_component"), details, 0);
        } else if (value instanceof Map<?, ?> map && "root_component".equals(map.get("type"))) {
            component(value, details, 0);
        } else {
            collect(value, "", details, 0);
        }
    }

    private static void component(Object node, List<String> lines, int depth) {
        if (depth > 12 || lines.size() >= MAX_DETAILS) return;
        if (node instanceof List<?> children) {
            for (Object child : children) {
                component(child, lines, depth + 1);
            }
            return;
        }
        if (!(node instanceof Map<?, ?> part)) return;
        String type = String.valueOf(part.get("type"));
        switch (type) {
            case "text" -> {
                String text = plainText(part.get("content"));
                if (!text.isBlank()) lines.add(text);
            }
            case "root_component", "list", "key_value_list" -> component(part.get("content"), lines, depth + 1);
            case "table" -> {
                component(part.get("header_content"), lines, depth + 1);
                component(part.get("body_content"), lines, depth + 1);
            }
            case "list_item", "table_row", "table_row_item", "key_value_pair" -> {
                List<String> cells = new ArrayList<>();
                if (type.equals("key_value_pair")) {
                    component(part.get("key"), cells, depth + 1);
                    component(part.get("value"), cells, depth + 1);
                } else {
                    component(part.get("content"), cells, depth + 1);
                }
                if (!cells.isEmpty()) {
                    String line = String.join(type.equals("key_value_pair") ? " · " : "  |  ", cells);
                    lines.add(line.length() > 1200 ? line.substring(0, 1200) + "…" : line);
                }
            }
            default -> { /* 过滤未知组件，避免泄露隐藏参数。 */ }
        }
    }

    private static void collect(Object value, String key, List<String> details, int depth) {
        if (depth > 6 || details.size() >= MAX_DETAILS || value == null) {
            return;
        }
        if (value instanceof List<?> list) {
            for (Object element : list) {
                collect(element, key, details, depth + 1);
            }
        } else if (value instanceof Map<?, ?> fields) {
            for (var entry : fields.entrySet()) {
                String name = String.valueOf(entry.getKey());
                if (DISPLAY_KEYS.contains(name) || Set.of("items", "rows", "sections", "content", "fields",
                        "line_items", "lineItems", "details", "data", "attributes", "values").contains(name)) {
                    collect(entry.getValue(), name, details, depth + 1);
                }
            }
        } else if (DISPLAY_KEYS.contains(key) || key.isEmpty()) {
            String text = plainText(value);
            if (!text.isBlank()) {
                details.add(key.isEmpty() ? text : key + " · " + text);
            }
        }
    }

    private static String plainText(Object value) {
        if (!(value instanceof String) && !(value instanceof Number)) {
            return "";
        }
        String text = HtmlUtils.htmlUnescape(value.toString().replaceAll("<[^>]*>", " "))
                .replace('\u00a0', ' ').replaceAll("\\s+", " ").strip();
        if (text.matches("(?is).*(https?://|bearer |token=|signature=).*")) {
            return "";
        }
        return text.length() <= 1200 ? text : text.substring(0, 1200) + "…";
    }
}
