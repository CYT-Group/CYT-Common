package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.support.TokenCache;
import group.cyt.common.module.adapter.wecom.WecomAdapter;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WecomMeetingRoomsTest {
  private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
  private static final long START = LocalDateTime.of(2027, 2, 1, 14, 0).atZone(ZONE).toEpochSecond();
  private final OperationRegistry registry = new OperationRegistry(mock(GatewayStore.class));
  private final CredentialService credentials = mock(CredentialService.class);
  private final UpstreamHttp http = mock(UpstreamHttp.class);

  @Test
  void portalAndOaUseTheSameApplicationAndReadOnlyTheRequestedRoomOccupancy() {
    when(credentials.resolve(anyString(), anyString())).thenReturn("");
    when(credentials.resolve("WEWORK_APP_OA_SECRET", "oa")).thenReturn("fixture-oa");
    when(credentials.resolve("WEWORK_APP_OA_CORP_ID", "oa")).thenReturn("fixture-tenant");
    when(credentials.raw("WEWORK_MEETING_ROOM_SECRET")).thenReturn("fixture-rooms");
    when(http.object(eq("GET"), contains("corpsecret=fixture-rooms"), anyMap(), isNull()))
        .thenReturn(JsonUtils.obj("errcode", 0, "access_token", "fixture-token", "expires_in", 7200));
    when(http.json(eq("POST"), contains("/meetingroom/list?"), anyMap(), anyMap(), anyDouble()))
        .thenReturn(JsonUtils.obj("errcode", 0, "meetingroom_list",
            List.of(JsonUtils.obj("meetingroom_id", 4, "name", "示例会议室"))));
    when(http.json(eq("POST"), contains("/meetingroom/get_booking_info?"), anyMap(), anyMap(), anyDouble()))
        .thenAnswer(call -> {
          assertEquals(JsonUtils.obj("meetingroom_id", 4L, "start_time", START, "end_time", START + 3600),
              call.getArgument(3));
          return JsonUtils.obj("errcode", 0, "booking_list", List.of(
              JsonUtils.obj("meetingroom_id", 7, "schedule", List.of(JsonUtils.obj("booker", "不可外泄"))),
              JsonUtils.obj("meetingroom_id", 4, "schedule", List.of(
                  JsonUtils.obj("meeting_id", "ends-at-start", "start_time", START - 1800, "end_time", START),
                  JsonUtils.obj("meeting_id", "booked", "start_time", START, "end_time", START + 1800,
                      "booker", "不可外泄")))));
        });
    var adapter = new WecomAdapter(credentials, http, new TokenCache(), registry);
    try {
      assertEquals(invoke(adapter, "oa", "rooms_list", Map.of()), invoke(adapter, "portal", "rooms_list", Map.of()));
      var result = invoke(adapter, "oa", "room_bookings",
          JsonUtils.obj("meetingroom_id", 4, "start_time", START + 60, "end_time", START + 3500));
      assertEquals(List.of(JsonUtils.obj("meeting_id", "booked", "start_time", START, "end_time", START + 1800)),
          result.get("booking_list"));
      assertThrows(GatewayException.class, () -> invoke(adapter, "cs", "rooms_list", Map.of()));
      verify(http, times(1)).object(eq("GET"), contains("corpsecret=fixture-rooms"), anyMap(), isNull());
    } finally {
      adapter.close();
    }
  }

  @Test
  void bookingRoundsOutwardAndCancellationUsesTheReservationReceipt() {
    when(credentials.resolve(anyString(), anyString())).thenReturn("");
    when(credentials.required("WEWORK_SECRET", "oa")).thenReturn("fixture-oa");
    when(credentials.required("WEWORK_CORP_ID", "oa")).thenReturn("fixture-tenant");
    when(credentials.raw("WEWORK_MEETING_ROOM_SECRET")).thenReturn("");
    when(http.object(eq("GET"), anyString(), anyMap(), isNull()))
        .thenReturn(JsonUtils.obj("errcode", 0, "access_token", "fixture-token", "expires_in", 7200));
    when(http.json(eq("POST"), contains("/meetingroom/book?"), anyMap(), anyMap(), anyDouble()))
        .thenAnswer(call -> {
          var body = call.<Map<String, Object>>getArgument(3);
          assertEquals(START, body.get("start_time"));
          assertEquals(START + 3600, body.get("end_time"));
          return JsonUtils.obj("errcode", 0, "meeting_id", "fixture-booking");
        });
    when(http.json(eq("POST"), contains("/meetingroom/cancel_book?"), anyMap(), anyMap(), anyDouble()))
        .thenReturn(JsonUtils.obj("errcode", 0));
    var adapter = new WecomAdapter(credentials, http, new TokenCache(), registry);
    try {
      var receipt = invoke(adapter, "oa", "room_book", JsonUtils.obj("meetingroom_id", 4, "start_time", START + 900,
          "end_time", START + 2700, "subject", "测试预约", "booker", "fixture-user")).get("meeting_id");
      invoke(adapter, "portal", "room_cancel", JsonUtils.obj("meeting_id", receipt, "keep_schedule", 0));
      verify(http).json(eq("POST"), contains("/meetingroom/cancel_book?"), anyMap(),
          eq(JsonUtils.obj("meeting_id", receipt, "keep_schedule", 0)), anyDouble());
      assertThrows(GatewayException.class, () -> invoke(adapter, "oa", "room_bookings",
          JsonUtils.obj("meetingroom_id", 4, "start_time", START, "end_time", START + 86400)));
    } finally {
      adapter.close();
    }
  }

  private Map<String, Object> invoke(WecomAdapter adapter, String system, String name, Map<String, Object> params) {
    var operation = registry.get("wecom.portal_bot." + name);
    return JsonUtils.map(adapter.invoke(operation, registry.validate(operation, params), system));
  }
}
