package group.cyt.common.module.registry.catalog.platform;

import static group.cyt.common.module.registry.catalog.BuiltinOperation.operation;
import static group.cyt.common.module.registry.catalog.ContractNodes.array;
import static group.cyt.common.module.registry.catalog.ContractNodes.object;

import com.fasterxml.jackson.databind.node.ObjectNode;
import group.cyt.common.module.registry.catalog.CapabilityReview;
import group.cyt.common.module.registry.catalog.CatalogBuilder;
import group.cyt.common.module.registry.catalog.PlatformCatalog;
import group.cyt.common.module.adapter.portal.PortalDirectoryAdapter;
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
    catalog.operation(operation(PortalDirectoryAdapter.DEPARTMENT_LEADERS)
        .summary("批量查询企微部门负责人")
        .description("按部门 ID 查询 OA 已同步的企微负责人，保留原始 userid。部门未同步时 synced 为 false，已确认没有负责人时 leaders 为空。")
        .category("通讯录")
        .quota("120/min")
        .timeout(8)
        .retries(0)
        .tags("read")
        .params(object("type", "object", "additionalProperties", false, "required", array("department_ids"),
            "properties", object("department_ids", object("type", "array", "minItems", 1, "maxItems", 100,
                "items", object("type", "integer", "minimum", 1, "maximum", Integer.MAX_VALUE)))))
        .requestExample(object("department_ids", array(12, 23)))
        .response(object("type", "object", "required", array("departments", "missing_department_ids"),
            "properties", object("departments", departmentLeaders(),
                "missing_department_ids", object("type", "array", "items", object("type", "integer")))))
        .review(new CapabilityReview(
            "src/main/java/group/cyt/common/module/adapter/portal/PortalDirectoryAdapter.java",
            "使用 Common 的调用方身份和门户通讯录凭据读取部门负责人。",
            "财务等系统按企微部门 ID 查询负责人。",
            "OA 需完成负责人同步并为调用方配置部门可见范围。",
            "ready", List.of(), CapabilityReview.Depth.ENHANCED,
            "返回已同步的企微负责人、未同步状态和缺失部门 ID。",
            "查询为只读，部门负责人由企微通讯录同步更新。",
            List.of(new CapabilityReview.Evidence(
                "src/main/java/group/cyt/common/module/adapter/portal/PortalDirectoryAdapter.java", 36,
                "public Object invoke("))))
        .build());
  }

  private static ObjectNode departmentLeaders() {
    var leader = object("type", "object", "properties",
        object("userid", object("type", "string"), "name", object("type", array("string", "null"))));
    var department = object("type", "object", "properties", object(
        "id", object("type", "integer"), "name", object("type", "string"),
        "synced", object("type", "boolean"), "leaders", object("type", "array", "items", leader)));
    return object("type", "array", "items", department);
  }

  private static ObjectNode users() {
    return object("type", "array", "items", object("type", "object",
        "properties", object("userid", object("type", "string", "description", "原始企微 userid"),
            "name", object("type", "string"),
            "is_department_leader", object("type", array("boolean", "null")),
            "leader_department_ids", object("type", "array", "items", object("type", "integer")),
            "departments", departments())));
  }

  private static ObjectNode departments() {
    return object("type", "array", "items", object("type", "object",
        "properties", object("id", object("type", "integer"), "name", object("type", "string"))));
  }
}
