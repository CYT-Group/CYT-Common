package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.MockAdapter;
import group.cyt.common.module.adapter.support.TokenCache;
import group.cyt.common.module.adapter.wecom.WecomAdapter;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.junit.jupiter.api.Test;

class WecomBotOperationsTest {
  OperationRegistry registry() throws Exception {
    return new OperationRegistry(mock(GatewayStore.class));
  }

  CredentialService credentials() {
    var c = mock(CredentialService.class);
    when(c.raw("WEWORK_MEETING_ROOM_SECRET")).thenReturn("");
    when(c.resolve(anyString(), eq("oa"))).thenReturn("");
    when(c.required("WEWORK_SECRET", "oa")).thenReturn("secret-fixture");
    when(c.required("WEWORK_CORP_ID", "oa")).thenReturn("corp-fixture");
    when(c.resolve("WEWORK_AGENT_ID", "oa")).thenReturn("7");
    return c;
  }

  UpstreamHttp http() {
    var h = mock(UpstreamHttp.class);
    when(h.object(eq("GET"), anyString(), anyMap(), isNull()))
        .thenReturn(
            JsonUtils.obj("errcode", 0, "access_token", "token-fixture", "expires_in", 7200));
    return h;
  }

  @Test
  void operationsHaveStrictTypedSchemasAndWritesRequireStableIdempotency() throws Exception {
    var r = registry();
    for (String key :
        List.of(
            "journals.list",
            "journals.get",
            "meeting_rooms.list",
            "meeting_rooms.bookings",
            "meeting_rooms.book",
            "meeting_rooms.cancel",
            "agents.list",
            "js_sdk.signature")) {
      var op = r.get("wecom." + key);
      assertTrue(op.sensitive());
      assertEquals("wecom", op.platform());
      assertFalse(op.schema().path("additionalProperties").asBoolean(true));
      if (key.endsWith("book") || key.endsWith("cancel")) {
        assertTrue(op.idempotent());
        assertTrue(op.tags().contains("idempotency_required"));
        assertEquals(0, op.retryMax());
      }
    }
    var booking = r.get("wecom.meeting_rooms.book");
    assertThrows(
        RuntimeException.class,
        () ->
            r.validate(
                booking,
                JsonUtils.obj(
                    "meetingroom_id",
                    1,
                    "booker",
                    "u",
                    "subject",
                    "meeting",
                    "start_time",
                    2000000000,
                    "end_time",
                    2000003600)));
    assertThrows(
        RuntimeException.class,
        () ->
            r.validate(
                r.get("wecom.journals.get"),
                JsonUtils.obj("journaluuid", "id", "url", "https://evil.example")));
  }

  @Test
  void journalAdapterUsesOfficialPathsAndNeverGuessesSuccessfulDetails() throws Exception {
    var r = registry();
    var h = http();
    when(h.json(eq("POST"), contains("/oa/journal/get_record_list"), anyMap(), any(), anyDouble()))
        .thenReturn(
            JsonUtils.obj("errcode", 0, "journaluuid_list", List.of("j1"), "next_cursor", 0));
    try (var close =
        new CloseableAdapter(new WecomAdapter(credentials(), h, new TokenCache(), r))) {
      var op = r.get("wecom.journals.list");
      var result =
          JsonUtils.map(
              close.a.invoke(
                  op,
                  r.validate(
                      op, JsonUtils.obj("template_id", "weekly", "starttime", 1, "endtime", 2)),
                  "oa"));
      assertEquals(List.of("j1"), result.get("journaluuid_list"));
      var captor = org.mockito.ArgumentCaptor.forClass(Object.class);
      verify(h)
          .json(
              eq("POST"),
              contains("/oa/journal/get_record_list?access_token="),
              anyMap(),
              captor.capture(),
              anyDouble());
      var body = JsonUtils.map(captor.getValue());
      assertEquals(100, body.get("limit"));
      assertEquals(
          List.of(JsonUtils.obj("key", "template_id", "value", "weekly")), body.get("filters"));
    }
  }

  @Test
  void meetingBookingStripsGatewayFieldsAndChecksUpstreamResponse() throws Exception {
    var r = registry();
    var h = http();
    when(h.json(eq("POST"), contains("/oa/meetingroom/book?"), anyMap(), any(), anyDouble()))
        .thenReturn(JsonUtils.obj("errcode", 0, "meeting_id", "m1"));
    try (var close =
        new CloseableAdapter(new WecomAdapter(credentials(), h, new TokenCache(), r))) {
      var op = r.get("wecom.meeting_rooms.book");
      var p =
          r.validate(
              op,
              JsonUtils.obj(
                  "request_id",
                  "stable-1",
                  "meetingroom_id",
                  1,
                  "booker",
                  "OriginalID",
                  "subject",
                  "meeting",
                  "start_time",
                  2000000000,
                  "end_time",
                  2000003600));
      assertEquals("m1", JsonUtils.map(close.a.invoke(op, p, "oa")).get("meeting_id"));
      var captor = org.mockito.ArgumentCaptor.forClass(Object.class);
      verify(h)
          .json(
              eq("POST"),
              contains("/oa/meetingroom/book?"),
              anyMap(),
              captor.capture(),
              anyDouble());
      var body = JsonUtils.map(captor.getValue());
      assertFalse(body.containsKey("request_id"));
      assertEquals("OriginalID", body.get("booker"));
      when(h.json(eq("POST"), contains("/oa/meetingroom/book?"), anyMap(), any(), anyDouble()))
          .thenReturn(JsonUtils.obj("errcode", 0));
      assertThrows(RuntimeException.class, () -> close.a.invoke(op, p, "oa"));
    }
  }

  @Test
  void jsSdkSignsWithCachedAppTicketWithoutReturningTicketOrSecret() throws Exception {
    var r = registry();
    var h = http();
    when(h.json(eq("GET"), contains("/ticket/get?"), anyMap(), isNull(), anyDouble()))
        .thenReturn(JsonUtils.obj("errcode", 0, "ticket", "ticket-fixture", "expires_in", 7200));
    try (var close =
        new CloseableAdapter(new WecomAdapter(credentials(), h, new TokenCache(), r))) {
      var op = r.get("wecom.js_sdk.signature");
      var params = r.validate(op, Map.of("url", "https://portal.example/oa/"));
      var first = JsonUtils.map(close.a.invoke(op, params, "oa"));
      close.a.invoke(op, params, "oa");
      String raw =
          "jsapi_ticket=ticket-fixture&noncestr="
              + first.get("nonceStr")
              + "&timestamp="
              + first.get("timestamp")
              + "&url=https://portal.example/oa/";
      assertEquals(
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-1").digest(raw.getBytes(StandardCharsets.UTF_8))),
          first.get("signature"));
      assertEquals("corp-fixture", first.get("corpid"));
      assertEquals(7, first.get("agentid"));
      assertFalse(JsonUtils.write(first).contains("ticket-fixture"));
      verify(h, times(1))
          .json(eq("GET"), contains("/ticket/get?"), anyMap(), isNull(), anyDouble());
      assertThrows(
          RuntimeException.class, () -> close.a.invoke(op, Map.of("url", "file:///private"), "oa"));
    }
  }

  @Test
  void explicitMocksHaveExpectedShapeAndNeverUseNetwork() throws Exception {
    var r = registry();
    var mock = new MockAdapter();
    for (String name :
        List.of(
            "journals.list",
            "journals.get",
            "meeting_rooms.list",
            "meeting_rooms.bookings",
            "meeting_rooms.book",
            "meeting_rooms.cancel",
            "agents.list",
            "js_sdk.signature")) {
      var result =
          JsonUtils.map(mock.invoke(r.get("wecom." + name), Map.of("request_id", "fixture"), "oa"));
      assertEquals(true, result.get("mock"));
    }
  }

  @Test
  void cannotSelectAnotherCallersApplication() throws Exception {
    var r = registry();
    var h = http();
    try (var close =
        new CloseableAdapter(new WecomAdapter(credentials(), h, new TokenCache(), r))) {
      assertThrows(
          RuntimeException.class,
          () -> close.a.invoke(r.get("wecom.agents.list"), Map.of("app", "other"), "oa"));
      verifyNoInteractions(h);
    }
  }

  record CloseableAdapter(WecomAdapter a) implements AutoCloseable {
    public void close() {
      a.close();
    }
  }
}
