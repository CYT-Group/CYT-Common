package group.cyt.common.module.registry.catalog.platform;

import static group.cyt.common.module.registry.catalog.BuiltinOperation.operation;
import static group.cyt.common.module.registry.catalog.ContractNodes.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import group.cyt.common.module.registry.catalog.BuiltinOperation;
import group.cyt.common.module.registry.catalog.CapabilityReview;
import group.cyt.common.module.registry.catalog.CatalogBuilder;
import java.util.List;

final class WecomBotCatalog {
  private static final String ADAPTER =
      "src/main/java/group/cyt/common/module/adapter/wecom/WecomAdapter.java";

  private WecomBotCatalog() {}

  static void register(CatalogBuilder catalog) {
    catalog.operation(
        definition("wecom.journals.list", "读取汇报记录列表", "读取汇报记录列表，凭据与调用系统绑定，模拟结果包含 mock 标识。", "93448")
            .category("企业助手")
            .order(50)
            .quota("120/min")
            .tags("read", "business", "bot")
            .idempotent(false)
            .timeout(45)
            .retries(1)
            .params(
                schema(
                    object(
                        "template_id",
                        text(128),
                        "starttime",
                        object("type", "integer", "minimum", 1),
                        "endtime",
                        object("type", "integer", "minimum", 1),
                        "cursor",
                        object("type", "integer", "minimum", 0, "default", 0),
                        "limit",
                        object("type", "integer", "minimum", 1, "maximum", 100, "default", 100),
                        "app",
                        text(128)),
                    array("template_id", "starttime", "endtime")))
            .requestExample(
                object("template_id", "weekly", "starttime", 1796778000, "endtime", 1796781600))
            .build());
    catalog.operation(
        definition("wecom.journals.get", "读取汇报详情", "读取汇报详情，凭据与调用系统绑定，模拟结果包含 mock 标识。", "93449")
            .category("企业助手")
            .order(50)
            .quota("120/min")
            .tags("read", "business", "bot")
            .idempotent(false)
            .timeout(45)
            .retries(1)
            .params(
                schema(object("journaluuid", text(128), "app", text(128)), array("journaluuid")))
            .requestExample(object("journaluuid", "report-123"))
            .build());
    catalog.operation(
        definition(
                "wecom.meeting_rooms.list",
                "查询会议室列表",
                "门户和 OA 通过共享应用使用会议室，时段按北京时间向外取整到半小时。",
                "93619")
            .category("企业助手")
            .order(50)
            .quota("120/min")
            .tags("read", "business", "bot")
            .idempotent(false)
            .timeout(45)
            .retries(1)
            .params(schema(object("app", text(128)), array()))
            .requestExample(object("app", "oa"))
            .build());
    catalog.operation(
        definition(
                "wecom.meeting_rooms.bookings",
                "查询会议室占用",
                "门户和 OA 通过共享应用使用会议室，时段按北京时间向外取整到半小时。",
                "93621")
            .category("企业助手")
            .order(50)
            .quota("120/min")
            .tags("read", "business", "bot")
            .idempotent(false)
            .timeout(45)
            .retries(1)
            .params(
                schema(
                    object(
                        "meetingroom_id",
                        object("type", "integer", "minimum", 1),
                        "start_time",
                        object("type", "integer", "minimum", 1, "maximum", 253402300799L),
                        "end_time",
                        object("type", "integer", "minimum", 1, "maximum", 253402300799L),
                        "app",
                        text(128)),
                    array("meetingroom_id", "start_time", "end_time")))
            .requestExample(
                object("meetingroom_id", 1, "start_time", 1796778000, "end_time", 1796781600))
            .build());
    catalog.operation(
        definition(
                "wecom.meeting_rooms.book", "预订会议室", "门户和 OA 通过共享应用使用会议室，时段按北京时间向外取整到半小时。", "93620")
            .category("企业助手")
            .order(50)
            .quota("120/min")
            .tags("write", "business", "bot", "idempotency_required")
            .idempotent(true)
            .timeout(45)
            .retries(0)
            .params(
                schema(
                    object(
                        "request_id",
                        text(160),
                        "meetingroom_id",
                        object("type", "integer", "minimum", 1),
                        "start_time",
                        object("type", "integer", "minimum", 1, "maximum", 253402300799L),
                        "end_time",
                        object("type", "integer", "minimum", 1, "maximum", 253402300799L),
                        "booker",
                        text(128),
                        "subject",
                        text(255),
                        "app",
                        text(128)),
                    array(
                        "request_id",
                        "meetingroom_id",
                        "start_time",
                        "end_time",
                        "booker",
                        "subject")))
            .requestExample(
                object(
                    "meetingroom_id",
                    1,
                    "start_time",
                    1796778000,
                    "end_time",
                    1796781600,
                    "booker",
                    "Employee1",
                    "subject",
                    "项目例会",
                    "request_id",
                    "plan-01"))
            .build());
    catalog.operation(
        definition(
                "wecom.meeting_rooms.cancel",
                "取消会议室预订",
                "门户和 OA 通过共享应用使用会议室，时段按北京时间向外取整到半小时。",
                "93622")
            .category("企业助手")
            .order(50)
            .quota("120/min")
            .tags("write", "business", "bot", "idempotency_required")
            .idempotent(true)
            .timeout(45)
            .retries(0)
            .params(
                schema(
                    object(
                        "request_id",
                        text(160),
                        "meeting_id",
                        text(128),
                        "booker",
                        text(128),
                        "app",
                        text(128)),
                    array("request_id", "meeting_id", "booker")))
            .requestExample(
                object(
                    "request_id", "cancel-01", "meeting_id", "meeting-01", "booker", "Employee1"))
            .build());
    catalog.operation(
        definition(
                "wecom.agents.list", "查询当前应用可见应用", "查询当前应用可见应用，凭据与调用系统绑定，模拟结果包含 mock 标识。", "90227")
            .category("企业助手")
            .order(50)
            .quota("120/min")
            .tags("read", "business", "bot")
            .idempotent(false)
            .timeout(45)
            .retries(1)
            .params(schema(object("app", text(128)), array()))
            .requestExample(object("app", "oa"))
            .build());
    catalog.operation(
        definition(
                "wecom.js_sdk.signature",
                "生成当前应用JS-SDK签名",
                "生成当前应用JS-SDK签名，凭据与调用系统绑定，模拟结果包含 mock 标识。",
                "90506")
            .category("企业助手")
            .order(50)
            .quota("120/min")
            .tags("read", "business", "bot")
            .idempotent(false)
            .timeout(45)
            .retries(1)
            .params(schema(object("url", text(4000), "app", text(128)), array("url")))
            .requestExample(object("url", "https://portal.example/oa/"))
            .build());
    catalog.operation(
        definition(
                "wecom.messages.send_textcard",
                "发送文本卡片",
                "固定消息类型，使用调用系统企微应用，request_id用于业务幂等，不转发上游。",
                "90236")
            .category("消息")
            .order(25)
            .quota("60/min")
            .tags("write", "idempotency_required")
            .idempotent(true)
            .timeout(30)
            .retries(0)
            .params(
                message(
                    object(
                        "title",
                        text(128),
                        "description",
                        text(512),
                        "url",
                        link(),
                        "btntxt",
                        object("type", "string", "maxLength", 24)),
                    "title",
                    "description",
                    "url"))
            .requestExample(
                object(
                    "title",
                    "项目进度",
                    "description",
                    "本周进度已更新",
                    "url",
                    "https://portal.example/project",
                    "to_users",
                    array("Employee1"),
                    "request_id",
                    "notice-01"))
            .build());
    catalog.operation(
        definition(
                "wecom.messages.send_news",
                "发送图文消息",
                "固定消息类型，使用调用系统企微应用，request_id用于业务幂等，不转发上游。",
                "90236")
            .category("消息")
            .order(25)
            .quota("60/min")
            .tags("write", "idempotency_required")
            .idempotent(true)
            .timeout(30)
            .retries(0)
            .params(
                message(
                    object(
                        "articles",
                        object(
                            "type",
                            "array",
                            "minItems",
                            1,
                            "maxItems",
                            8,
                            "items",
                            object(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                object(
                                    "title",
                                    text(128),
                                    "description",
                                    object("type", "string", "maxLength", 2048),
                                    "url",
                                    link(),
                                    "picurl",
                                    link()),
                                "required",
                                array("title", "url", "picurl")))),
                    "articles"))
            .requestExample(
                object(
                    "articles",
                    array(
                        object(
                            "title",
                            "项目进度",
                            "url",
                            "https://portal.example/project",
                            "picurl",
                            "https://portal.example/cover.png")),
                    "to_users",
                    array("Employee1"),
                    "request_id",
                    "notice-01"))
            .build());
    catalog.operation(
        definition(
                "wecom.messages.send_image",
                "发送图片消息",
                "固定消息类型，使用调用系统企微应用，request_id用于业务幂等，不转发上游。",
                "90236")
            .category("消息")
            .order(25)
            .quota("60/min")
            .tags("write", "idempotency_required")
            .idempotent(true)
            .timeout(30)
            .retries(0)
            .params(message(object("media_id", text(1024)), "media_id"))
            .requestExample(
                object(
                    "media_id",
                    "image-01",
                    "to_users",
                    array("Employee1"),
                    "request_id",
                    "notice-01"))
            .build());
    catalog.operation(
        definition(
                "wecom.messages.send_template_card",
                "发送文本通知模板卡片",
                "固定消息类型，使用调用系统企微应用，request_id用于业务幂等，不转发上游。",
                "90236")
            .category("消息")
            .order(25)
            .quota("60/min")
            .tags("write", "idempotency_required")
            .idempotent(true)
            .timeout(30)
            .retries(0)
            .params(
                message(
                    object(
                        "card",
                        object(
                            "type",
                            "object",
                            "additionalProperties",
                            false,
                            "properties",
                            object(
                                "card_type",
                                object("const", "text_notice"),
                                "source",
                                object(
                                    "type",
                                    "object",
                                    "additionalProperties",
                                    false,
                                    "properties",
                                    object(
                                        "desc",
                                        text(128),
                                        "desc_color",
                                        object("type", "integer", "minimum", 0, "maximum", 3)),
                                    "required",
                                    array("desc")),
                                "main_title",
                                object(
                                    "type",
                                    "object",
                                    "additionalProperties",
                                    false,
                                    "properties",
                                    object(
                                        "title",
                                        text(128),
                                        "desc",
                                        object("type", "string", "maxLength", 256)),
                                    "required",
                                    array("title")),
                                "emphasis_content",
                                object(
                                    "type",
                                    "object",
                                    "additionalProperties",
                                    false,
                                    "properties",
                                    object("title", text(128), "desc", text(128)),
                                    "required",
                                    array("title", "desc")),
                                "sub_title_text",
                                object("type", "string", "maxLength", 1024),
                                "horizontal_content_list",
                                object(
                                    "type",
                                    "array",
                                    "maxItems",
                                    6,
                                    "items",
                                    object(
                                        "type",
                                        "object",
                                        "additionalProperties",
                                        false,
                                        "properties",
                                        object("keyname", text(128), "value", text(256)),
                                        "required",
                                        array("keyname", "value"))),
                                "jump_list",
                                object(
                                    "type",
                                    "array",
                                    "maxItems",
                                    3,
                                    "items",
                                    object(
                                        "type",
                                        "object",
                                        "additionalProperties",
                                        false,
                                        "properties",
                                        object(
                                            "type",
                                            object("const", 1),
                                            "title",
                                            text(128),
                                            "url",
                                            link()),
                                        "required",
                                        array("type", "title", "url"))),
                                "card_action",
                                object(
                                    "type",
                                    "object",
                                    "additionalProperties",
                                    false,
                                    "properties",
                                    object("type", object("const", 1), "url", link()),
                                    "required",
                                    array("type", "url"))),
                            "required",
                            array("card_type", "main_title", "card_action"))),
                    "card"))
            .requestExample(
                object(
                    "card",
                    object(
                        "card_type",
                        "text_notice",
                        "main_title",
                        object("title", "周报已更新"),
                        "card_action",
                        object("type", 1, "url", "https://portal.example/weekly")),
                    "to_users",
                    array("Employee1"),
                    "request_id",
                    "notice-01"))
            .build());
    catalog.operation(
        definition(
                "wecom.messages.send_mpnews",
                "发送内嵌正文图文消息",
                "固定消息类型，使用调用系统企微应用，request_id用于业务幂等，不转发上游。",
                "90236")
            .category("消息")
            .order(25)
            .quota("60/min")
            .tags("write", "idempotency_required")
            .idempotent(true)
            .timeout(30)
            .retries(0)
            .params(
                message(
                    object(
                        "articles",
                        object(
                            "type",
                            "array",
                            "minItems",
                            1,
                            "maxItems",
                            8,
                            "items",
                            object(
                                "type",
                                "object",
                                "additionalProperties",
                                false,
                                "properties",
                                object(
                                    "title",
                                    text(128),
                                    "thumb_media_id",
                                    text(1024),
                                    "content",
                                    text(682000),
                                    "author",
                                    object("type", "string", "maxLength", 128),
                                    "digest",
                                    object("type", "string", "maxLength", 2048),
                                    "content_source_url",
                                    link()),
                                "required",
                                array("title", "thumb_media_id", "content")))),
                    "articles"))
            .requestExample(
                object(
                    "articles",
                    array(
                        object(
                            "title",
                            "项目进度",
                            "thumb_media_id",
                            "cover-01",
                            "content",
                            "<p>本周进度已更新</p>")),
                    "to_users",
                    array("Employee1"),
                    "request_id",
                    "notice-01"))
            .build());
    catalog.operation(
        definition(
                "wecom.media.upload_image",
                "上传图片临时素材",
                "仅PNG/JPEG/GIF真实字节，最大2MiB，不接受远程URL，不修改公开素材权限。",
                "90253")
            .category("消息素材")
            .order(26)
            .quota("30/min")
            .tags("write")
            .idempotent(false)
            .timeout(30)
            .retries(0)
            .params(
                schema(
                    object(
                        "filename",
                        object(
                            "type",
                            "string",
                            "minLength",
                            1,
                            "maxLength",
                            120,
                            "pattern",
                            "^[A-Za-z0-9_][A-Za-z0-9_.-]{0,119}$"),
                        "content_type",
                        object(
                            "type",
                            "string",
                            "enum",
                            array("image/png", "image/jpeg", "image/gif")),
                        "content_base64",
                        text(2800000),
                        "app",
                        object("type", "string", "pattern", "^[a-z][a-z0-9_-]{0,31}$")),
                    array("filename", "content_type", "content_base64")))
            .requestExample(
                object(
                    "filename",
                    "image.png",
                    "content_type",
                    "image/png",
                    "content_base64",
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="))
            .build());
  }

  private static BuiltinOperation.Builder definition(
      String key, String name, String description, String doc) {
    return operation(key)
        .summary(name)
        .description(description)
        .sensitive(true)
        .since("2026-12")
        .officialDocs("https://developer.work.weixin.qq.com/document/path/" + doc)
        .review(
            new CapabilityReview(
                ADAPTER,
                description,
                "供已授权的企业应用调用。",
                "应用需具备对应的企业微信接口权限。",
                "retain",
                List.of(),
                CapabilityReview.Depth.BASIC,
                name,
                "上游可见范围由企业应用配置决定。",
                List.of(new CapabilityReview.Evidence(ADAPTER, 1, "public Object invoke("))));
  }

  private static ObjectNode text(int max) {
    return object("type", "string", "minLength", 1, "maxLength", max);
  }

  private static ObjectNode link() {
    return object("type", "string", "minLength", 1, "maxLength", 2048, "pattern", "^https?://");
  }

  private static ObjectNode schema(
      ObjectNode properties, com.fasterxml.jackson.databind.node.ArrayNode required) {
    return object(
        "type",
        "object",
        "additionalProperties",
        false,
        "properties",
        properties,
        "required",
        required);
  }

  private static ObjectNode message(ObjectNode properties, String... fields) {
    properties.setAll(
        object(
            "to_users",
            object(
                "type",
                "array",
                "minItems",
                1,
                "maxItems",
                100,
                "uniqueItems",
                true,
                "items",
                object("type", "string", "pattern", "^[A-Za-z0-9][A-Za-z0-9_.@-]{0,63}$")),
            "request_id",
            text(128),
            "app",
            object("type", "string", "pattern", "^[a-z][a-z0-9_-]{0,31}$"),
            "safe",
            object("type", "integer", "enum", array(0, 1), "default", 0),
            "enable_id_trans",
            object("type", "integer", "enum", array(0, 1), "default", 0),
            "enable_duplicate_check",
            object("type", "integer", "enum", array(0, 1), "default", 1),
            "duplicate_check_interval",
            object("type", "integer", "minimum", 0, "maximum", 14400, "default", 1800)));
    return schema(properties, array((Object[]) fields).add("to_users").add("request_id"));
  }
}
