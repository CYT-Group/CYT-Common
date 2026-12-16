package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.support.TokenCache;
import group.cyt.common.module.adapter.wecom.WecomAdapter;
import group.cyt.common.module.adapter.wecom.WecomMessagePayloads;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;

class WecomMessageOperationsTest {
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
  void newOperationsHaveStrictSchemasAndExplicitWriteSemantics() throws Exception {
    var r = registry();
    for (String key :
        List.of("send_textcard", "send_news", "send_image", "send_template_card", "send_mpnews")) {
      var op = r.get("wecom.messages." + key);
      assertTrue(op.sensitive());
      assertTrue(op.idempotent());
      assertEquals(0, op.retryMax());
      assertTrue(op.tags().contains("idempotency_required"));
      assertFalse(op.schema().path("additionalProperties").asBoolean(true));
    }
    var image = r.get("wecom.messages.send_image");
    assertThrows(
        RuntimeException.class,
        () -> r.validate(image, Map.of("media_id", "m1", "to_users", List.of("u"))));
    assertThrows(
        RuntimeException.class,
        () ->
            r.validate(
                image, Map.of("media_id", "m1", "to_users", List.of("@all"), "request_id", "r1")));
    assertThrows(
        RuntimeException.class,
        () ->
            r.validate(r.get("wecom.media.upload_image"), Map.of("url", "https://evil.test/file")));
  }

  @Test
  void textcardAndMpnewsUseMessageSendAndFullArticlesWithoutGatewayFields() throws Exception {
    var r = registry();
    var h = http();
    when(h.json(eq("POST"), contains("/message/send?"), anyMap(), any(), anyDouble()))
        .thenReturn(JsonUtils.obj("errcode", 0, "msgid", "accepted"));
    var adapter = new WecomAdapter(credentials(), h, new TokenCache(), r);
    try {
      var p =
          r.validate(
              r.get("wecom.messages.send_textcard"),
              JsonUtils.obj(
                  "request_id",
                  "r1",
                  "to_users",
                  List.of("User"),
                  "title",
                  "生日快乐",
                  "description",
                  "<div class=\"normal\">祝福</div>",
                  "url",
                  "https://portal.example/welcome"));
      adapter.invoke(r.get("wecom.messages.send_textcard"), p, "oa");
      var article =
          JsonUtils.obj("title", "生日快乐", "thumb_media_id", "thumb-id", "content", "<p>HTML祝福</p>");
      adapter.invoke(
          r.get("wecom.messages.send_mpnews"),
          r.validate(
              r.get("wecom.messages.send_mpnews"),
              JsonUtils.obj(
                  "request_id", "r2", "to_users", List.of("User"), "articles", List.of(article))),
          "oa");
      var bodies = org.mockito.ArgumentCaptor.forClass(Object.class);
      verify(h, times(2))
          .json(
              eq("POST"),
              contains("/message/send?access_token=token-fixture"),
              anyMap(),
              bodies.capture(),
              anyDouble());
      var first = JsonUtils.map(bodies.getAllValues().get(0));
      assertEquals("textcard", first.get("msgtype"));
      assertEquals(7, first.get("agentid"));
      assertFalse(first.containsKey("request_id"));
      var second = JsonUtils.map(bodies.getAllValues().get(1));
      assertEquals(List.of(article), JsonUtils.map(second.get("mpnews")).get("articles"));
      verify(h, never())
          .json(anyString(), contains("/media/uploadnews"), anyMap(), any(), anyDouble());
    } finally {
      adapter.close();
    }
  }

  @Test
  void imageUploadSendsActualMultipartBytesAndRequiresRealMediaId() throws Exception {
    var r = registry();
    var h = http();
    when(h.raw(
            eq("POST"),
            contains("/media/upload?"),
            anyMap(),
            any(byte[].class),
            anyDouble(),
            isNull()))
        .thenReturn(
            "{\"errcode\":0,\"media_id\":\"real-response-fixture\"}"
                .getBytes(StandardCharsets.UTF_8));
    byte[] bytes = {(byte) 137, 80, 78, 71, 13, 10, 26, 10, 1};
    var op = r.get("wecom.media.upload_image");
    var params =
        r.validate(
            op,
            JsonUtils.obj(
                "filename",
                "card.png",
                "content_type",
                "image/png",
                "content_base64",
                Base64.getEncoder().encodeToString(bytes)));
    var adapter = new WecomAdapter(credentials(), h, new TokenCache(), r);
    try {
      assertEquals(
          "real-response-fixture", JsonUtils.map(adapter.invoke(op, params, "oa")).get("media_id"));
      var body = org.mockito.ArgumentCaptor.forClass(byte[].class);
      verify(h)
          .raw(
              eq("POST"),
              argThat(url -> url.contains("/media/upload?") && url.contains("type=image")),
              argThat(headers -> headers.get("Content-Type").startsWith("multipart/form-data")),
              body.capture(),
              eq(30.0),
              isNull());
      String multipart = new String(body.getValue(), StandardCharsets.ISO_8859_1);
      assertTrue(multipart.contains("filename=\"card.png\""));
      assertTrue(multipart.contains("Content-Type: image/png"));
      when(h.raw(anyString(), anyString(), anyMap(), any(byte[].class), anyDouble(), isNull()))
          .thenReturn("{\"errcode\":0}".getBytes(StandardCharsets.UTF_8));
      assertThrows(RuntimeException.class, () -> adapter.invoke(op, params, "oa"));
    } finally {
      adapter.close();
    }
  }

  @Test
  void imageSpoofingPathHeaderInjectionAndSizeNeverReachUpstream() throws Exception {
    var r = registry();
    var h = http();
    var adapter = new WecomAdapter(credentials(), h, new TokenCache(), r);
    try {
      var base =
          JsonUtils.obj(
              "filename",
              "a.png",
              "content_type",
              "image/png",
              "content_base64",
              Base64.getEncoder().encodeToString("<html>".getBytes()));
      assertThrows(
          RuntimeException.class,
          () -> adapter.invoke(r.get("wecom.media.upload_image"), base, "oa"));
      verifyNoInteractions(h);
      base.put("filename", "../../private.png");
      assertThrows(RuntimeException.class, () -> WecomMessagePayloads.image(base));
      base.put("filename", "a.png\r\nInjected: x");
      assertThrows(RuntimeException.class, () -> WecomMessagePayloads.image(base));
      base.put("filename", "a.png");
      base.put("content_base64", "x".repeat(2800001));
      assertThrows(RuntimeException.class, () -> WecomMessagePayloads.image(base));
    } finally {
      adapter.close();
    }
  }

  @Test
  void upstreamErrorAndMissingSendConfirmationCannotBeReportedSuccessful() throws Exception {
    var r = registry();
    var h = http();
    var adapter = new WecomAdapter(credentials(), h, new TokenCache(), r);
    var op = r.get("wecom.messages.send_image");
    var params =
        r.validate(op, Map.of("media_id", "m1", "to_users", List.of("u"), "request_id", "r1"));
    try {
      when(h.json(anyString(), anyString(), anyMap(), any(), anyDouble()))
          .thenReturn(JsonUtils.obj("errcode", 81013, "errmsg", "invalid user"));
      assertThrows(RuntimeException.class, () -> adapter.invoke(op, params, "oa"));
      when(h.json(anyString(), anyString(), anyMap(), any(), anyDouble()))
          .thenReturn(JsonUtils.obj("msgid", "unknown"));
      assertThrows(RuntimeException.class, () -> adapter.invoke(op, params, "oa"));
    } finally {
      adapter.close();
    }
  }
}
