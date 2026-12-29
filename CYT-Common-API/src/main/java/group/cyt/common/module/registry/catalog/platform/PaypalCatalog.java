package group.cyt.common.module.registry.catalog.platform;

import static group.cyt.common.module.registry.catalog.BuiltinOperation.operation;
import static group.cyt.common.module.registry.catalog.ContractNodes.*;

import group.cyt.common.module.registry.catalog.*;
import java.util.List;

/** Built-in paypal contracts. Edit metadata, parameters and review together here. */
public final class PaypalCatalog implements PlatformCatalog {
  @Override
  public void register(CatalogBuilder catalog) {
    catalog.platform("paypal", "PayPal", "60/min");
    catalog.credentials(credentials());
    catalog.operation(disputesList());
    catalog.operation(disputeAction(true));
    catalog.operation(disputeAction(false));
    catalog.operation(submitEvidence());
    catalog.operation(disputesCollect());
    catalog.operation(PaymentDisputeCatalog.feed("paypal", false));
    catalog.operation(PaymentDisputeCatalog.feed("paypal", true));
  }

  private static PlatformCredentials credentials() {
    return new PlatformCredentials(
        "paypal",
        "PayPal 争议",
        "https://developer.paypal.com/api/customer-disputes/v1/disputes-list",
        "多账号独立配置，ENV 默认 sandbox。回复需争议更新权限，下载客户材料需 PayPal 开通文档访问。",
        "inherit",
        false,
        false,
        "PAYPAL_ACCOUNTS",
        "",
        "",
        List.of(
            new PlatformCredentials.Variable(
                "PAYPAL_{ACCOUNT}_CLIENT_ID", "CLIENT_ID", true, true, "", "", false, "", true),
            new PlatformCredentials.Variable(
                "PAYPAL_{ACCOUNT}_CLIENT_SECRET",
                "CLIENT_SECRET",
                true,
                true,
                "",
                "",
                false,
                "",
                true),
            new PlatformCredentials.Variable(
                "PAYPAL_{ACCOUNT}_ENV", "ENV", false, false, "", "", false, "", true),
            new PlatformCredentials.Variable(
                "PAYPAL_{ACCOUNT}_WEBHOOK_ID", "WEBHOOK_ID", false, true, "", "", false, "", true)));
  }

  private static BuiltinOperation disputeAction(boolean reply) {
    String summary = reply ? "确认后回复 PayPal 争议买家" : "下载 PayPal 争议买家材料";
    String restriction = reply ? "仅限允许发送消息的询问阶段，超时后须核实，禁止自动重发。"
        : "仅限当前案件买家提交的文件，下载需要 PayPal 授权。";
    var fields = object(
        "account", object("type", "string", "minLength", 1, "maxLength", 254),
        "dispute_id", object("type", "string", "pattern", "^[A-Za-z0-9-]+$", "maxLength", 255));
    var example = object("account", "default", "dispute_id", "PP-D-1234");
    var required = array("account", "dispute_id");
    var builder = operation(reply ? "paypal.disputes.send_message" : "paypal.disputes.document");
    if (reply) {
      fields.set("message", object("type", "string", "minLength", 1, "maxLength", 2000));
      fields.set("confirm", object("type", "boolean", "const", true));
      required.add("message").add("confirm");
      example.put("message", "Thank you for the details.").put("confirm", true);
      builder.tags("write", "idempotency_required").idempotent(true);
    } else {
      fields.set("document_key", object("type", "string", "pattern", "^[a-f0-9]{64}$"));
      required.add("document_key");
      example.put("document_key", "a".repeat(64));
      builder.tags("read");
    }
    String path = "src/main/java/group/cyt/common/module/adapter/source/PaypalDisputeAction.java";
    return builder.summary(summary).description(restriction).category("争议处理")
        .quota(reply ? "15/min" : "30/min").timeout(30).retries(0).sensitive(true)
        .requestExample(example)
        .params(object("type", "object", "additionalProperties", false,
            "properties", fields, "required", required))
        .review(new CapabilityReview(path, summary, restriction, restriction, "recommended",
            List.of("paypal.disputes.list"), CapabilityReview.Depth.DEEP,
            "按商户实时复核争议及可用操作。", restriction,
            List.of(new CapabilityReview.Evidence(path, 1, "class PaypalDisputeAction"))))
        .build();
  }

  /**
   * 声明人工确认举证的写权限、幂等和脱敏边界。
   *
   * @return 仅受理本案陈述与受限附件的操作
   */
  private static BuiltinOperation submitEvidence() {
    String summary = "向 PayPal 提交卖家举证";
    String restriction = "仅限等待卖家响应且实时允许举证的争议，结果不明确时不得重发。";
    String path = "src/main/java/group/cyt/common/module/adapter/source/PaypalEvidence.java";
    var attachment = object("type", "object", "additionalProperties", false,
        "required", array("filename", "mime_type", "content_base64", "sha256"),
        "properties", object(
            "filename", object("type", "string", "minLength", 1, "maxLength", 255),
            "mime_type", object("type", "string", "enum", array("image/png", "image/jpeg", "application/pdf")),
            "sha256", object("type", "string", "pattern", "^[a-f0-9]{64}$"),
            "content_base64", object("type", "string", "minLength", 4, "maxLength", 11184812)));
    var fields = object(
        "account", object("type", "string", "minLength", 1, "maxLength", 254),
        "dispute_id", object("type", "string", "pattern", "^[A-Za-z0-9-]{1,255}$"),
        "text", object("type", "string", "minLength", 1, "maxLength", 2000),
        "request_key", object("type", "string", "minLength", 1, "maxLength", 128),
        "tracking_number", object("type", "string", "maxLength", 255),
        "carrier", object("type", "string", "maxLength", 255),
        "attachments", object("type", "array", "maxItems", 5, "items", attachment),
        "confirm", object("type", "boolean", "const", true));
    return operation("paypal.disputes.submit_evidence")
        .summary(summary).description(restriction).category("争议处理")
        .tags("write", "idempotency_required").idempotent(true)
        .quota("15/min").timeout(45).retries(0).sensitive(true)
        .requestExample(object("account", "default", "dispute_id", "PP-D-1234",
            "text", "Order delivered.", "request_key", "example-1", "confirm", true, "attachments", array()))
        .params(object("type", "object", "additionalProperties", false, "properties", fields,
            "required", array("account", "dispute_id", "text", "request_key", "confirm", "attachments")))
        .review(new CapabilityReview(path, summary, restriction, restriction, "recommended",
            List.of("paypal.disputes.list"), CapabilityReview.Depth.DEEP,
            "实时检查商户、案件与卖家举证链接，核对平台响应中的案件号。", restriction,
            List.of(new CapabilityReview.Evidence(path, 1, "class PaypalEvidence"))))
        .build();
  }

  private static BuiltinOperation disputesList() {
    return operation("paypal.disputes.list")
        .requestExample(object("account", "default", "limit", 20))
        .summary("读取 PayPal 争议及取证信息")
        .description("只读拉取、账号独立路由、标准分页；缺授权明确失败，不返回模拟数据。")
        .quota("30/min")
        .timeout(120)
        .since("2026-10")
        .category("只读归集")
        .cost("none")
        .tags("read")
        .params(
            object(
                "properties",
                object(
                    "account",
                    object("default", "", "maxLength", 254, "title", "Account", "type", "string"),
                    "cursor",
                    object(
                        "additionalProperties",
                        true,
                        "title",
                        "Cursor",
                        "type",
                        "object",
                        "default",
                        object()),
                    "limit",
                    object(
                        "default", 100, "maximum", 100, "minimum", 1, "title", "Limit", "type",
                        "integer")),
                "title",
                "Page",
                "type",
                "object"))
        .review(
            new CapabilityReview(
                "src/main/java/group/cyt/common/module/adapter/source/CustomerSourcesAdapter.java",
                "读取争议并补齐取证详情，归一客服字段。",
                "使用 collect 汇总；进一步可生成取证缺项清单。",
                "详情补齐存在额外调用成本；当前来源详情失败会使该页报错，后续可深化为逐条失败保留。",
                "recommended",
                List.of("paypal.disputes.collect"),
                CapabilityReview.Depth.DEEP,
                "自动从列表逐项补齐争议详情，整理买家、订单、金额和响应期限。",
                "任一详情失败仍会使当页失败；多笔争议交易只选首笔，不是完整取证工作流。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/source/CustomerSourcesAdapter.java",
                        298,
                        "private Map<String, Object> paypalDisputes("))))
        .build();
  }

  private static BuiltinOperation disputesCollect() {
    return operation("paypal.disputes.collect")
        .summary("自动分页汇总：读取 PayPal 争议及取证信息")
        .description(
            "自动分页、统一 items/page/errors；支持 max_items、max_pages 与签名续传游标。仅扫描根记录，嵌套资源遵循原接口的范围。读取能力独立授权，保留原接口兼容。")
        .quota("30/min")
        .timeout(90)
        .category("业务聚合")
        .order(-50)
        .sourceOperation("paypal.disputes.list")
        .tags("read", "business", "collection")
        .params(
            object(
                "type",
                "object",
                "additionalProperties",
                false,
                "properties",
                object(
                    "account",
                    object("default", "", "maxLength", 254, "title", "Account", "type", "string"),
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
                        "account", "default",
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
                CapabilityReview.Depth.DEEP,
                "在逐笔详情补齐和争议业务字段整理之上增加有界分页。",
                "继承来源单条失败导致当页失败的限制，也未实现取证准备或争议处置。",
                List.of(
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/support/BusinessWorkflows.java",
                        101,
                        "public Object invoke("),
                    new CapabilityReview.Evidence(
                        "src/main/java/group/cyt/common/module/adapter/source/CustomerSourcesAdapter.java",
                        298,
                        "private Map<String, Object> paypalDisputes("))))
        .build();
  }
}
