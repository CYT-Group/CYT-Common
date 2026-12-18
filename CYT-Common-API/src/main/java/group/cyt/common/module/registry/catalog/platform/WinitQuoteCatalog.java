package group.cyt.common.module.registry.catalog.platform;

import static group.cyt.common.module.registry.catalog.BuiltinOperation.operation;
import static group.cyt.common.module.registry.catalog.ContractNodes.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import group.cyt.common.module.registry.catalog.*;
import java.util.List;

final class WinitQuoteCatalog {
  private WinitQuoteCatalog() {}

  private static ObjectNode text(String title, int limit) {
    return object("type", "string", "minLength", 1, "maxLength", limit, "title", title,
        "description", title);
  }

  static BuiltinOperation operationFor(boolean draft) {
    String source = "src/main/java/group/cyt/common/module/adapter/winit/WinitReturnQuote.java";
    var fields = object(
        "reference", text("CS 试算专用业务号", 32), "warehouseCode", text("收货仓代码", 40),
        "country", text("寄件国家", 2), "city", text("寄件城市", 100),
        "postcode", text("寄件邮编", 32), "strategy", text("处理策略", 2),
        "items", object("type", "array", "title", "退货明细", "description", "本箱完整 SKU 及件数",
            "minItems", 1, "maxItems", 100, "items", object("type", "object",
                "required", array("sku", "quantity"), "properties", object("sku", text("商品编码", 200),
                    "quantity", object("type", "integer", "minimum", 1, "maximum", 10000,
                        "title", "件数", "description", "本款退货件数")))));
    var required = array("reference", "warehouseCode", "country", "city", "postcode", "strategy", "items");
    for (String name : List.of("state", "method", "outboundOrderNo", "shippingNo", "vatNo",
        "length", "width", "height", "weight")) fields.set(name, text(name, 100));
    var example = object("reference", "CSQ-0123456789abcdef01234567", "warehouseCode", "USKY5",
        "country", "US", "city", "Seattle", "postcode", "98101", "strategy", "SA",
        "method", "GOOD_SA", "items", array(object("sku", "KB-1", "quantity", 1)),
        "length", "50", "width", "20", "height", "10", "weight", "2");
    if (draft) {
      fields.set("confirm", object("type", "boolean", "title", "确认试算", "description", "仅确认保存试算草稿"));
      required.add("confirm");
      example.put("confirm", true);
    } else {
      fields.set("rt", text("试算草稿单号", 80));
      example.put("rt", "RT10000CN");
    }
    String title = draft ? "保存退货试算草稿" : "查询草稿逐渠道退货费用";
    var op = operation("winit.returns." + (draft ? "quote_draft" : "quote_rates"))
        .requestExample(example).summary(title)
        .description(draft ? "仅保存退货地区、商品、处理方式与外箱。严禁自动重试或用作下单。"
            : "核对试算业务号、商品、地区与包裹后查询可用渠道及总费用，包含仓内处理费。")
        .quota(draft ? "10/min" : "30/min").timeout(draft ? 75 : 35).retries(0)
        .since("2026-12").category("退货").order(draft ? 9 : 10).cost("none")
        .params(object("type", "object", "title", "ReturnQuote", "required", required, "properties", fields))
        .review(new CapabilityReview(source, title, "客服申请面单前比较退货成本。",
            "仅供试算，最终以实际计费为准。", "ready", List.of(), CapabilityReview.Depth.BASIC,
            "逐单核对试算引用及状态。", "不提交退货或购买标签。",
            List.of(new CapabilityReview.Evidence(source, 1, "final class WinitReturnQuote"))));
    if (draft) return op.sensitive(true).idempotent(true).tags("write", "danger").build();
    return op.tags("read").build();
  }
}
