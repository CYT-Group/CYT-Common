package group.cyt.common.module.registry.catalog.platform;

import static group.cyt.common.module.registry.catalog.BuiltinOperation.operation;
import static group.cyt.common.module.registry.catalog.ContractNodes.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import group.cyt.common.module.registry.catalog.*;
import group.cyt.common.module.registry.service.WecomGroupParams;
import java.util.List;

/** 群消息使用预先绑定的群机器人，不接受应用选择器或上游地址。 */
final class WecomGroupCatalog {
  private static final String SOURCE =
      "src/main/java/group/cyt/common/module/adapter/wecom/WecomGroupMessages.java";

  private WecomGroupCatalog() {}

  static void register(CatalogBuilder catalog) {
    catalog.operation(
        send("text", "发送企微群文本通知", "可按成员账号或手机号提醒指定成员。")
            .params(
                schema(
                    "content",
                    object(
                        "content", content(WecomGroupParams.TEXT_BYTES),
                        "mentioned_list",
                            mentions("成员 UserID", "^[A-Za-z0-9][A-Za-z0-9_.@-]{0,63}$"),
                        "mentioned_mobile_list", mentions("成员手机号", "^\\+?[0-9]{5,20}$"))))
            .requestExample(
                object(
                    "group",
                    "alerts",
                    "request_id",
                    "alert-20261218-001",
                    "content",
                    "待处理工单已超过阈值，请查看工单列表。",
                    "mentioned_list",
                    array("Employee1")))
            .build());
    catalog.operation(
        send("markdown", "发送企微群 Markdown 通知", "使用企微机器人的 Markdown 格式。")
            .params(schema("content", object("content", content(WecomGroupParams.MARKDOWN_BYTES))))
            .requestExample(
                object(
                    "group",
                    "alerts",
                    "request_id",
                    "report-20261218-001",
                    "content",
                    "## 客服日报\n> 今日已处理 **36** 个工单"))
            .build());
    catalog.operation(
        send("image", "发送企微群图片通知", "支持 PNG、JPEG 原图，由 Common 计算 MD5。")
            .params(
                schema(
                    "content_base64",
                    object(
                        "content_base64",
                        object(
                            "type",
                            "string",
                            "minLength",
                            1,
                            "maxLength",
                            WecomGroupParams.MAX_BASE64_LENGTH,
                            "description",
                            "不带 data URI 前缀的 Base64，原图不超过 2 MiB"))))
            .requestExample(
                object(
                    "group",
                    "alerts",
                    "request_id",
                    "chart-20261218-001",
                    "content_base64",
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="))
            .build());
  }

  private static BuiltinOperation.Builder send(String type, String summary, String detail) {
    String description = detail + "按调用系统和群标识选择机器人。同一条通知重试须复用 request_id。";
    return operation("wecom.group.send_" + type)
        .summary(summary)
        .description(description)
        .category("群机器人通知")
        .order(27)
        .quota("20/min")
        .tags("write", "bot", "business", "idempotency_required")
        .sensitive(true)
        .idempotent(true)
        .timeout(15)
        .retries(0)
        .since("2026-12")
        .officialDocs("https://developer.work.weixin.qq.com/document/path/99110")
        .response(
            object(
                "type",
                "object",
                "properties",
                object(
                    "group", object("type", "string", "description", "目标群标识"),
                    "errcode", object("type", "integer", "const", 0, "description", "企微已受理"),
                    "errmsg", object("type", "string", "const", "ok"),
                    "_mock", object("type", "boolean", "description", "仅模拟响应返回 true")),
                "required",
                array("group", "errcode", "errmsg")))
        .review(
            new CapabilityReview(
                SOURCE,
                description,
                "为调用方精确授权并配置群机器人。",
                "同一机器人共用每分钟 20 条的发送额度。",
                "retain",
                List.of(),
                CapabilityReview.Depth.BASIC,
                summary,
                "仅支持已绑定机器人的群，不提供成员已读状态。",
                List.of(new CapabilityReview.Evidence(SOURCE, 1, "class WecomGroupMessages"))));
  }

  private static ObjectNode schema(String field, ObjectNode message) {
    var properties =
        object(
            "group",
            object(
                "type",
                "string",
                "pattern",
                WecomGroupParams.GROUP_PATTERN,
                "description",
                "当前调用系统的群标识，例如 alerts。由 Common 管理员分配。"),
            "request_id",
            object(
                "type",
                "string",
                "minLength",
                1,
                "maxLength",
                128,
                "pattern",
                "\\S",
                "description",
                "调用系统内唯一的通知编号。如传 Idempotency-Key，两者须一致。"));
    properties.setAll(message);
    return object(
        "type",
        "object",
        "additionalProperties",
        false,
        "properties",
        properties,
        "required",
        array("group", "request_id", field));
  }

  private static ObjectNode content(int maxBytes) {
    return object(
        "type",
        "string",
        "minLength",
        1,
        "maxLength",
        maxBytes,
        "description",
        "消息正文，UTF-8 编码后最多 " + maxBytes + " 字节");
  }

  private static ObjectNode mentions(String label, String pattern) {
    return object(
        "type",
        "array",
        "minItems",
        1,
        "maxItems",
        100,
        "uniqueItems",
        true,
        "description",
        "需要提醒的" + label + "列表，仅支持指定成员",
        "items",
        object("type", "string", "pattern", pattern));
  }
}
