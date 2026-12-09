package group.cyt.common.module.registry.catalog.platform;

import static group.cyt.common.module.registry.catalog.BuiltinOperation.operation;
import static group.cyt.common.module.registry.catalog.ContractNodes.*;

import group.cyt.common.module.registry.catalog.*;
import java.util.List;

public final class TencentDocsCatalog implements PlatformCatalog {
  private static final String SOURCE = "src/main/java/group/cyt/common/module/adapter/tencentdocs/TencentDocsAdapter.java";

  @Override public void register(CatalogBuilder catalog) {
    catalog.platform("tencentdocs", "腾讯文档", "200/min");
    add(catalog, "configuration", "读取畅韵云正式后端的腾讯文档配置", null);
    add(catalog, "app_token", "获取畅韵云腾讯文档应用账号令牌", null);
    add(catalog, "exchange", "用员工授权码换取腾讯文档令牌", "authorization_code");
    add(catalog, "refresh", "续期员工腾讯文档令牌", "refresh_token");
  }

  private void add(CatalogBuilder catalog, String action, String summary, String field) {
    var properties = object();
    var required = array();
    if (field != null) {
      properties.set(field, object("type", "string", "minLength", 1, "maxLength", 8192));
      required.add(field);
    }
    catalog.operation(operation("tencentdocs.oauth." + action).summary(summary)
        .description("仅向正式畅韵云的专用服务端调用方签发令牌。")
        .category("账号授权").sensitive(true).timeout(18).retries(0).tags("write")
        .params(object("type", "object", "properties", properties, "required", required,
            "additionalProperties", false, "examples",
            array(field == null ? object() : object(field, "example-" + field))))
        .response(action.equals("configuration") ? object("type", "object",
            "required", array("client_id","callback_url","token_encryption_key"),
            "properties", object("client_id", object("type","string"), "callback_url", object("type","string"),
                "token_encryption_key", object("type","string"))) : object("type", "object", "required", array("access_token","user_id","client_id","expires_in"),
            "properties", object("access_token", object("type","string"), "user_id", object("type","string"),
                "client_id", object("type","string"), "expires_in", object("type","integer"),
                "refresh_token", object("type","string"))))
        .review(new CapabilityReview(SOURCE, summary, "供畅韵云后端使用。", "个人账号需先由本人授权。", "ready",
            List.of(), CapabilityReview.Depth.ENHANCED, "固定腾讯应用及回调地址，按操作鉴权。",
            "由畅韵云保存员工授权并发起续期。", List.of(new CapabilityReview.Evidence(SOURCE, 1, "public class TencentDocsAdapter"))))
        .build());
  }
}
