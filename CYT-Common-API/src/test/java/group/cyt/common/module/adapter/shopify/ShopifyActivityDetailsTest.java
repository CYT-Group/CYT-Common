package group.cyt.common.module.adapter.shopify;

import static org.assertj.core.api.Assertions.assertThat;

import group.cyt.common.core.util.JsonUtils;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 验证 Shopify 的富文本组件只产生可读的订单明细。
 *
 * @author Codex
 * @date 2026-12-22 19:50:00
 */
class ShopifyActivityDetailsTest {
    @Test
    void unwrapsOnlyVisibleComponentFields() {
        var input = JsonUtils.obj("message", "<b>Packed</b> &amp; sent", "additionalContent", """
                {"root_component":{"type":"root_component","content":[
                {"type":"key_value_pair","key":[{"type":"text","content":"Service"}],
                "value":[{"type":"text","content":"Manual","options":{"href":"private"}}]},
                {"type":"table","body_content":[{"type":"table_row","content":[
                {"type":"table_row_item","content":[{"type":"text","content":"item"}]},
                {"type":"table_row_item","content":[{"type":"text","content":"2"}]}]}]},
                {"type":"unknown","content":"skip me"}]}}
                """);
        var event = JsonUtils.obj("action", "fulfilled");
        ShopifyActivityDetails.append(input, event);
        assertThat(event).containsEntry("summary", "Packed & sent")
                .containsEntry("details", java.util.List.of("Service · Manual", "item  |  2"));
    }

    @Test
    void rejectsNotesInvalidJsonAndLinkTargets() {
        var comment = JsonUtils.obj("action", "comment");
        ShopifyActivityDetails.append(Map.of("message", "sensitive"), comment);
        assertThat(comment).hasSize(1);
        var event = JsonUtils.obj("action", "mail_sent");
        ShopifyActivityDetails.append(JsonUtils.obj("message", "Order confirmation email was sent",
                "additionalContent", "{invalid", "secondaryMessage", "https://example.invalid"), event);
        assertThat(event).containsEntry("details", java.util.List.of("订单确认邮件"));
    }
}
