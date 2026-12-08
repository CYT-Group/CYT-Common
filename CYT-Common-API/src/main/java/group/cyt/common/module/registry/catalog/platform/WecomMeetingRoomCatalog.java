package group.cyt.common.module.registry.catalog.platform;

import static group.cyt.common.module.registry.catalog.BuiltinOperation.operation;
import static group.cyt.common.module.registry.catalog.ContractNodes.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import group.cyt.common.module.registry.catalog.BuiltinOperation;
import group.cyt.common.module.registry.catalog.CapabilityReview;
import group.cyt.common.module.registry.catalog.CatalogBuilder;
import java.util.List;

final class WecomMeetingRoomCatalog {
  private static final String ADAPTER = "src/main/java/group/cyt/common/module/adapter/wecom/WecomMeetingRooms.java";

  private WecomMeetingRoomCatalog() {}

  static void register(CatalogBuilder catalog) {
    var room = object("type", "integer", "minimum", 1, "maximum", Integer.MAX_VALUE);
    var time = object("type", "integer", "minimum", 1, "maximum", 253402300799L);
    var receipt = object("type", "string", "minLength", 1, "maxLength", 255, "pattern", "^[A-Za-z0-9_.:@-]+$");
    catalog.operation(definition("rooms_list", "查询企业微信会议室", "读取同一企业的会议室与审批要求。", "read", 10)
        .params(schema(object()))
        .requestExample(object())
        .build());
    catalog.operation(definition("room_bookings", "查询会议室占用", "按房间和时段返回占用区间与预约编号。", "read", 20)
        .params(schema(object("meetingroom_id", room, "start_time", time, "end_time", time),
            "meetingroom_id", "start_time", "end_time"))
        .requestExample(object("meetingroom_id", 1, "start_time", 1796778000, "end_time", 1796781600))
        .build());
    catalog.operation(definition("room_book", "预订企业微信会议室", "为指定企业成员预订无需审批的会议室并返回预约编号。", "write", 30)
        .params(schema(object("meetingroom_id", room, "start_time", time, "end_time", time,
            "subject", object("type", "string", "minLength", 1, "maxLength", 100),
            "booker", object("type", "string", "minLength", 1, "maxLength", 128)),
            "meetingroom_id", "start_time", "end_time", "subject", "booker"))
        .requestExample(object("meetingroom_id", 1, "start_time", 1796778000, "end_time", 1796781600,
            "subject", "招聘面试", "booker", "sample-user"))
        .idempotent(true)
        .build());
    catalog.operation(definition("room_cancel", "取消会议室预订", "按企微预约编号释放会议室，可选择保留日程。", "write", 40)
        .params(schema(object("meeting_id", receipt, "keep_schedule", object("type", "integer", "enum", array(0, 1), "default", 0)), "meeting_id"))
        .requestExample(object("meeting_id", "sample-meeting", "keep_schedule", 0))
        .build());
  }

  private static ObjectNode schema(ObjectNode properties, String... required) {
    return object("type", "object", "additionalProperties", false, "properties", properties,
        "required", array((Object[]) required));
  }

  private static BuiltinOperation.Builder definition(String action, String name, String description, String effect, int order) {
    return operation("wecom.portal_bot." + action)
        .summary(name).description(description).since("2026-12").category("企业微信会议室")
        .order(order).tags(effect, "meeting_room").sensitive(true).timeout(20).retries(1)
        .review(new CapabilityReview(ADAPTER, description,
            "门户与 OA 共用同一企业下的会议室与占用数据。",
            "需企业微信会议室权限。预订接口只支持无需审批的会议室。",
            "support", List.of(), CapabilityReview.Depth.BASIC, description,
            "跨场次改约由业务系统通过新预订和原预订释放完成。",
            List.of(new CapabilityReview.Evidence(ADAPTER, 18, action))));
  }
}
