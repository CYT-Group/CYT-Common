package group.cyt.common.module.registry.catalog.platform;

import static group.cyt.common.module.registry.catalog.BuiltinOperation.operation;
import static group.cyt.common.module.registry.catalog.ContractNodes.*;

import group.cyt.common.module.registry.catalog.*;
import java.util.List;

/** Seller-authorized buyer product reviews. No generic order endpoint is exposed. */
public final class AliexpressCatalog implements PlatformCatalog {
  private static final String SOURCE =
      "src/main/java/group/cyt/common/module/adapter/aliexpress/AliexpressReviewsAdapter.java";

  @Override
  public void register(CatalogBuilder catalog) {
    catalog.platform("aliexpress", "AliExpress 速卖通", "30/min");
    catalog.credentials(
        new PlatformCredentials(
            "aliexpress", "速卖通产品评价", "https://developer.alibaba.com/docs/api.htm?apiId=35927",
            "卖家应用需要简化订单列表和生效评价查询的只读授权。按卖家账号分别配置。",
            "inherit", false, false, "ALIEXPRESS_ACCOUNTS", "", "",
            List.of(variable("APP_KEY", false), variable("APP_SECRET", true),
                    variable("ACCESS_TOKEN", true))));
    catalog.operation(
        operation("aliexpress.reviews.list")
            .summary("查询速卖通买家产品评价")
            .description("分页读取已结束订单的生效评价。每页按父订单计数，未评价的订单不生成评价记录。")
            .requestExample(object("account", "demo", "cursor", object("page", 1), "limit", 20))
            .quota("30/min")
            .since("2026-12")
            .category("客服")
            .order(1)
            .cost("none")
            .tags("read", "review")
            .params(object(
                "type", "object", "additionalProperties", false, "required", array("account"),
                "properties", object(
                    "account", object("type", "string", "minLength", 1, "maxLength", 100,
                                      "description", "网关登记的卖家账号"),
                    "cursor", object("type", "object", "additionalProperties", false,
                                     "properties", object("page", object("type", "integer", "minimum", 1)),
                                     "default", object()),
                    "limit", object("type", "integer", "minimum", 1, "maximum", 50, "default", 50))))
            .review(new CapabilityReview(SOURCE, "按已结束父订单查询有效买家评价。",
                "按子订单同步星级、评价和卖家回复状态。", "仅覆盖卖家应用有权读取的记录。",
                "enhance", List.of("aliexpress.reviews.list"), CapabilityReview.Depth.ENHANCED,
                "核对父子订单和商品标识，不对外返回订单原文。",
                "需在目标环境验证卖家授权、可见历史范围及限流。",
                List.of(new CapabilityReview.Evidence(SOURCE, 21, "class AliexpressReviewsAdapter"))))
            .build());
  }

  private static PlatformCredentials.Variable variable(String key, boolean secret) {
    return new PlatformCredentials.Variable(
        "ALIEXPRESS_{ACCOUNT}_" + key, key, true, secret, "", "", false, "", true);
  }
}
