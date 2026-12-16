package group.cyt.common.module.adapter.wecom;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

final class WecomMeetingRooms {
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  private static final long SLOT = 1800;
  private static final String BASE = "/oa/meetingroom/";

  private WecomMeetingRooms() {}

  static Map<String, Object> invoke(
      String action, Map<String, Object> params, BiFunction<String, Map<String, Object>, Map<String, Object>> call) {
    return switch (action) {
      case "rooms_list" -> {
        var response = call.apply(BASE + "list", Map.of());
        requiredList(response, "meetingroom_list");
        yield response;
      }
      case "room_bookings" -> bookings(params, call);
      case "room_book" -> {
        var slot = slot(params);
        var response = call.apply(BASE + "book", JsonUtils.obj(
            "meetingroom_id", params.get("meetingroom_id"),
            "start_time", slot.start(), "end_time", slot.end(),
            "subject", params.get("subject"), "booker", params.get("booker")));
        if (JsonUtils.str(response, "meeting_id").isBlank()) throw badResponse();
        yield response;
      }
      case "room_cancel" -> call.apply(BASE + "cancel_book", JsonUtils.obj(
          "meeting_id", params.get("meeting_id"), "keep_schedule", params.getOrDefault("keep_schedule", 0)));
      default -> throw GatewayException.invalid("未知企业微信会议室操作");
    };
  }

  private static Map<String, Object> bookings(
      Map<String, Object> params, BiFunction<String, Map<String, Object>, Map<String, Object>> call) {
    long roomId = seconds(params.get("meetingroom_id"));
    var slot = slot(params);
    var response = call.apply(BASE + "get_booking_info", JsonUtils.obj(
        "meetingroom_id", roomId, "start_time", slot.start(), "end_time", slot.end()));
    var bookings = new ArrayList<Map<String, Object>>();
    for (Object row : requiredList(response, "booking_list")) {
      var room = JsonUtils.map(row);
      if (seconds(room.get("meetingroom_id")) != roomId) continue;
      for (Object entry : requiredList(room, "schedule")) {
        var schedule = JsonUtils.map(entry);
        String id = JsonUtils.str(schedule, "meeting_id");
        long start = seconds(schedule.get("start_time"));
        long end = seconds(schedule.get("end_time"));
        if (id.isBlank() || end <= start) throw badResponse();
        if (start < slot.end() && end > slot.start())
          bookings.add(JsonUtils.obj("meeting_id", id, "start_time", start, "end_time", end));
      }
    }
    return JsonUtils.obj("errcode", 0, "errmsg", "ok", "booking_list", bookings);
  }

  private static List<?> requiredList(Map<String, Object> response, String field) {
    if (!(response.get(field) instanceof List<?> rows)) throw badResponse();
    return rows;
  }

  private static long seconds(Object value) {
    if (!(value instanceof Number number) || number.longValue() <= 0) throw badResponse();
    return number.longValue();
  }

  private static Slot slot(Map<String, Object> params) {
    long start = seconds(params.get("start_time"));
    long end = seconds(params.get("end_time"));
    if (end <= start) throw GatewayException.invalid("会议室结束时间必须晚于开始时间");
    var startLocal = Instant.ofEpochSecond(start).atZone(ZONE);
    var endLocal = Instant.ofEpochSecond(end).atZone(ZONE);
    if (!startLocal.toLocalDate().equals(endLocal.toLocalDate())
        || startLocal.toLocalTime().isBefore(LocalTime.of(8, 0))
        || endLocal.toLocalTime().isAfter(LocalTime.of(23, 0)))
      throw GatewayException.invalid("会议室时段须在北京时间同一天 08:00 至 23:00 内");
    return new Slot(start - start % SLOT, end % SLOT == 0 ? end : end + SLOT - end % SLOT);
  }

  private static GatewayException badResponse() {
    return new GatewayException(502, "upstream_error", "企业微信会议室响应缺少有效数据", false);
  }

  private record Slot(long start, long end) {}
}
