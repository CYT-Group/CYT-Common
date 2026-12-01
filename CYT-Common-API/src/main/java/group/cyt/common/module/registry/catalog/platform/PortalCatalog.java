package group.cyt.common.module.registry.catalog.platform;

import static group.cyt.common.module.registry.catalog.BuiltinOperation.operation;
import static group.cyt.common.module.registry.catalog.ContractNodes.array;
import static group.cyt.common.module.registry.catalog.ContractNodes.object;

import com.fasterxml.jackson.databind.node.ObjectNode;
import group.cyt.common.module.registry.catalog.CapabilityReview;
import group.cyt.common.module.registry.catalog.CatalogBuilder;
import group.cyt.common.module.registry.catalog.PlatformCatalog;
import java.util.List;

public final class PortalCatalog implements PlatformCatalog {
  @Override public void register(CatalogBuilder catalog) {
    catalog.platform("portal", "企业门户", "600/min");
    catalog.operation(operation("portal.directory.search_users")
        .summary("搜索门户企微通讯录")
        .description("查询门户最近一次完整同步的企微通讯录。按系统可见范围返回同名成员、部门、原始 userid 和快照更新时间。")
        .category("通讯录")
        .quota("120/min")
        .timeout(8)
        .retries(0)
        .tags("read")
        .params(object("type", "object", "additionalProperties", false, "required", array("keyword"),
            "properties", object("keyword", object("type", "string", "minLength", 1, "maxLength", 64,
                "pattern", "\\S", "description", "成员姓名或姓名片段"))))
        .requestExample(object("keyword", "张三"))
        .response(object("type", "object", "required", array("users", "total", "version", "synced_at"),
            "properties", object(
                "users", users(),
                "total", object("type", "integer"),
                "version", object("type", "integer", "description", "门户快照版本"),
                "synced_at", object("type", "string", "format", "date-time", "description", "最近成功取得完整快照的时间")),
            "examples", array(object("total", 2, "version", 8, "synced_at", "2026-12-01T06:30:00Z",
                "users", array(
                    object("userid", "ZhangSan_01", "name", "张三", "departments", array(object("id", 12, "name", "销售部"))),
                    object("userid", "ZhangSan_02", "name", "张三", "departments", array(object("id", 23, "name", "售后部"))))))))
        .review(new CapabilityReview(
            "src/main/java/group/cyt/common/module/adapter/portal/PortalDirectoryAdapter.java",
            "调用门户的已同步通讯录，通过网关身份限制可见范围。",
            "供子系统搜索并选择企微成员。",
            "首次查询前需完成一次门户同步并配置调用方范围。",
            "ready", List.of(), CapabilityReview.Depth.ENHANCED,
            "返回最近成功的快照版本与时间。",
            "通讯录刷新由门户管理端负责。",
            List.of(new CapabilityReview.Evidence(
                "src/main/java/group/cyt/common/module/adapter/portal/PortalDirectoryAdapter.java", 35,
                "public Object invoke("))))
        .build());
  }

  private static ObjectNode users() {
    return object("type", "array", "items", object("type", "object",
        "properties", object("userid", object("type", "string", "description", "原始企微 userid"),
            "name", object("type", "string"),
            "departments", departments())));
  }

  private static ObjectNode departments() {
    return object("type", "array", "items", object("type", "object",
        "properties", object("id", object("type", "integer"), "name", object("type", "string"))));
  }
}
