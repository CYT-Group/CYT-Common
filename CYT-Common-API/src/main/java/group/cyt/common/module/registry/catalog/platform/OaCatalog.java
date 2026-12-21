package group.cyt.common.module.registry.catalog.platform;

import static group.cyt.common.module.registry.catalog.BuiltinOperation.operation;
import static group.cyt.common.module.registry.catalog.ContractNodes.array;
import static group.cyt.common.module.registry.catalog.ContractNodes.object;

import com.fasterxml.jackson.databind.node.ObjectNode;
import group.cyt.common.module.registry.catalog.CapabilityReview;
import group.cyt.common.module.registry.catalog.CatalogBuilder;
import group.cyt.common.module.registry.catalog.PlatformCatalog;
import group.cyt.common.module.registry.catalog.PlatformCredentials;
import java.util.List;

public final class OaCatalog implements PlatformCatalog {
  @Override public void register(CatalogBuilder catalog) {
    catalog.platform("oa", "OA 办公协同", "600/min");
    catalog.credentials(new PlatformCredentials("oa", "OA 办公协同", "",
        "与门户快照共用 OA 后端连接。仅在 Common 和 OA 服务端配置通讯录令牌。",
        "inherit", false, false, "", "", "", List.of(
            new PlatformCredentials.Variable("PORTAL_DIRECTORY_BASE_URL", "OA 通讯录服务地址", true, false,
                "仅配置源地址，不含路径，正式环境使用 HTTPS", "", false, "", false),
            new PlatformCredentials.Variable("PORTAL_DIRECTORY_QUERY_TOKEN", "通讯录查询令牌", true, true,
                "与 OA 通讯录查询端配置一致", "", false, "", false))));
    catalog.operation(operation("oa.directory.list")
        .summary("查询 OA 组织通讯录")
        .description("按调用方可见部门分页。直属上级和直属下属来自 OA 员工档案，部门负责人单独维护。"
            + "部门结构与员工可见范围分别授权。部门包含 id、name、parentId，根节点的 parentId 为 0。"
            + "人员引用只含原始企微 userId 和姓名。无可见直属上级时 directManager 为 null，无可见下属时 directReports 为空数组。"
            + "精确授权后可用。续页带回 version，通讯录或可见关系变化时返回 409，请从第一页重读。")
        .category("通讯录").quota("60/min").sensitive(true).timeout(8).retries(0).tags("read", "internal")
        .since("2026-12")
        .params(object("type", "object", "additionalProperties", false, "properties", object(
            "page", object("type", "integer", "minimum", 1, "maximum", 1_000_000, "default", 1, "description", "页码"),
            "pageSize", object("type", "integer", "minimum", 1, "maximum", 200, "default", 50, "description", "每页成员数"),
            "departmentId", object("type", "integer", "minimum", 1, "maximum", Integer.MAX_VALUE,
                "description", "精确筛选所属部门，不改变关系可见范围"),
            "version", object("type", "integer", "minimum", 1, "maximum", 9_007_199_254_740_991L,
                "description", "首页返回的组织通讯录版本，原样带回"))))
        .requestExample(object("page", 1, "pageSize", 50))
        .response(response())
        .review(new CapabilityReview(
            "src/main/java/group/cyt/common/module/adapter/portal/PortalDirectoryAdapter.java",
            "从门户同步名单读取可见人员，在 OA 解析汇报关系与部门负责人。",
            "供获授权的业务系统选择成员和查询直属关系。",
            "复用门户通讯录连接，首次查询前须完成同步并配置调用方可见部门。",
            "ready", List.of(), CapabilityReview.Depth.ENHANCED,
            "同一版本覆盖可见名单和关系，支持跨页查询。",
            "只读直属关系，不推断间接上级。",
            List.of(new CapabilityReview.Evidence(
                "src/main/java/group/cyt/common/module/adapter/portal/PortalDirectoryAdapter.java", 37,
                "public Object invoke("))))
        .build());
  }

  static ObjectNode person(String id, String description) {
    return object("type", "object", "description", description, "required", array(id, "name"),
        "properties", object(id, object("type", "string", "description", "原始企微成员标识，保留大小写"),
            "name", object("type", "string", "description", "通讯录姓名")));
  }

  static ObjectNode departments(String id) {
    return object("type", "array", "description", "授权范围内的部门", "items",
        object("type", "object", "properties", object(
            "id", object("type", "integer"), "name", object("type", "string"),
            id.equals("userId") ? "parentId" : "parent_id", object("type", "integer", "description", "上级部门 ID，根部门为 0"),
            "leader", person(id, "OA 指定的可见部门负责人，仅在查询组织关系时提供"))));
  }

  static ObjectNode manager(String id) {
    var schema = person(id, "组织关系模式下可见的直属上级，未设置或超出人员范围时为 null");
    schema.set("type", array("object", "null"));
    return schema;
  }

  static ObjectNode reports(String id) {
    return object("type", "array", "description", "授权范围内全部直属下属，跨页返回，无可见下属时为空数组",
        "items", person(id, "直属下属"));
  }

  private static ObjectNode response() {
    var member = person("userId", "成员");
    var fields = member.withObject("/properties");
    fields.set("departments", departments("userId"));
    fields.set("status", object("type", "integer", "description", "企微同步的原始状态，1 表示已激活"));
    fields.set("active", object("type", "boolean", "description", "企微是否已激活"));
    fields.set("directManager", manager("userId"));
    fields.set("directReports", reports("userId"));
    var manager = object("userId", "LiSi", "name", "李四");
    var department = object("id", 12, "name", "销售部", "parentId", 1, "leader", manager);
    return object("type", "object",
        "required", array("users", "departments", "page", "pageSize", "total", "hasMore", "version", "syncedAt"),
        "properties", object("users", object("type", "array", "items", member),
            "departments", departments("userId"), "page", object("type", "integer"),
            "pageSize", object("type", "integer"), "total", object("type", "integer"),
            "hasMore", object("type", "boolean"),
            "version", object("type", "integer", "description", "用于校验续页的一致性，不按大小排序"),
            "syncedAt", object("type", "string", "format", "date-time", "description", "企微名单最近成功同步时间")),
        "examples", array(object("page", 1, "pageSize", 1, "total", 2, "hasMore", true,
            "version", 5200000000000001L, "syncedAt", "2026-12-14T01:00:00Z", "departments", array(department),
            "users", array(object("userId", "ZhangSan", "name", "张三", "departments", array(department),
                "status", 1, "active", true, "directManager", manager, "directReports", array())))));
  }
}
