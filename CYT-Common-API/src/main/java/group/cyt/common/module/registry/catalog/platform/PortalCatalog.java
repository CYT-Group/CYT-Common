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
    catalog.operation(operation("portal.directory.list")
        .summary("分页拉取门户企微通讯录")
        .description("按调用系统可见范围分页返回成员，可按部门 ID 筛选。翻页时传首屏版本可检测快照是否更新。")
        .category("通讯录")
        .quota("120/min")
        .timeout(8)
        .retries(0)
        .tags("read")
        .params(object("type", "object", "additionalProperties", false, "properties", object(
            "page", object("type", "integer", "minimum", 1, "maximum", 1_000_000, "default", 1,
                "description", "页码，从 1 开始"),
            "page_size", object("type", "integer", "minimum", 1, "maximum", 200, "default", 50,
                "description", "每页成员数"),
            "department_id", object("type", "integer", "minimum", 1, "maximum", Integer.MAX_VALUE,
                "description", "精确匹配部门 ID，省略时返回可见范围内的全部成员"),
            "version", object("type", "integer", "minimum", 1, "maximum", Long.MAX_VALUE,
                "description", "首屏返回的版本，快照已更新时返回 409，请重新从第一页拉取"))))
        .requestExample(object("page", 2, "page_size", 50, "department_id", 12, "version", 8))
        .response(object("type", "object", "required",
            array("users", "total", "page", "page_size", "has_more", "departments", "version", "synced_at"),
            "properties", object("users", users(),
                "total", object("type", "integer", "description", "符合当前筛选条件的可见成员总数"),
                "page", object("type", "integer"),
                "page_size", object("type", "integer"),
                "has_more", object("type", "boolean"),
                "departments", departments().put("description", "调用方可见成员所属的部门，可作为筛选选项"),
                "version", object("type", "integer", "description", "门户快照版本"),
                "synced_at", object("type", "string", "format", "date-time")),
            "examples", array(object("total", 51, "page", 2, "page_size", 50, "has_more", false,
                "version", 8, "synced_at", "2026-12-01T06:30:00Z",
                "departments", array(object("id", 12, "name", "销售部")),
                "users", array(object("userid", "ZhangSan_01", "name", "张三",
                    "departments", array(object("id", 12, "name", "销售部"))))))))
        .review(new CapabilityReview(
            "src/main/java/group/cyt/common/module/adapter/portal/PortalDirectoryAdapter.java",
            "从门户已完成同步的快照分页读取成员。",
            "同一调用系统可用部门 ID 筛选、按版本续翻。",
            "数据库快照和可见部门按现有同步与系统授权刷新。",
            "ready", List.of(), CapabilityReview.Depth.ENHANCED,
            "同版本按固定顺序分页，快照新版发布后旧版本续翻返回 409。",
            "部门选项来自调用方可见成员的所属部门。",
            List.of(new CapabilityReview.Evidence(
                "src/main/java/group/cyt/common/module/adapter/portal/PortalDirectoryAdapter.java", 36,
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
