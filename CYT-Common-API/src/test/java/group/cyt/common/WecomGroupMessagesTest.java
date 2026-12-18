package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.MockAdapter;
import group.cyt.common.module.adapter.support.TokenCache;
import group.cyt.common.module.adapter.wecom.WecomAdapter;
import group.cyt.common.module.adapter.wecom.WecomGroupMessages;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.credential.service.WecomGroupWebhooks;
import group.cyt.common.module.grant.service.QuotaService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.util.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;

class WecomGroupMessagesTest {
  private static final String TEXT = "wecom.group.send_text";
  private static final String MARKDOWN = "wecom.group.send_markdown";
  private static final String IMAGE = "wecom.group.send_image";
  private static final String ENDPOINT = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=";
  private static final String WEBHOOK = ENDPOINT + "fixture-only";
  private static final String SECRET = WecomGroupWebhooks.NAME;
  private final GatewayStore store = mock(GatewayStore.class);
  private final OperationRegistry registry = new OperationRegistry(store);
  private final MockEnvironment env =
      new MockEnvironment()
          .withProperty(
              SECRET,
              JsonUtils.write(
                  Map.of(
                      "cs",
                      Map.of("alerts", WEBHOOK),
                      "oa",
                      Map.of("alerts", ENDPOINT + "other", "shared", WEBHOOK))));
  private final GatewaySettings settings = new GatewaySettings(env);
  private final CredentialService credentials = new CredentialService(store, settings, registry);
  private final UpstreamHttp http = mock(UpstreamHttp.class);
  private final QuotaService quota = new QuotaService(settings);
  private final WecomAdapter adapter =
      new WecomAdapter(
          credentials,
          http,
          new TokenCache(),
          registry,
          null,
          new WecomGroupMessages(credentials, http, quota));

  @AfterEach
  void close() {
    adapter.close();
    quota.close();
  }

  private Map<String, Object> example(String key) {
    return JsonUtils.read(registry.get(key).schema().path("examples").get(0).toString());
  }

  private Object send(String key, String system, Map<String, Object> params) {
    var operation = registry.get(key);
    return adapter.invoke(operation, registry.validate(operation, params), system);
  }

  @Test
  void examplesAreValidAndSimulatedWithoutAccessingWebhooks() {
    var mockAdapter = new MockAdapter();
    for (String key : List.of(TEXT, MARKDOWN, IMAGE)) {
      var operation = registry.get(key);
      assertTrue(operation.sensitive());
      assertTrue(operation.idempotent());
      assertTrue(operation.tags().contains("idempotency_required"));
      assertFalse(operation.readOnly());
      assertEquals(0, operation.retryMax());
      var params = registry.validate(operation, example(key));
      var result = mockAdapter.invoke(operation, params, "no_credentials");
      assertEquals(Map.of("group", "alerts", "errcode", 0, "errmsg", "ok", "_mock", true), result);
      for (String field : List.of("request_id", "group")) {
        var missing = example(key);
        missing.remove(field);
        assertThrows(GatewayException.class, () -> registry.validate(operation, missing));
      }
      for (String field : List.of("app", "system", "webhook", "key", "url", "msgtype")) {
        var extra = example(key);
        extra.put(field, "forbidden");
        assertThrows(GatewayException.class, () -> registry.validate(operation, extra));
      }
    }
    verifyNoInteractions(http);
  }

  @Test
  void onlySendsTheWhitelistedPayloadToTheCallersConfiguredRobot() {
    adapter.checkSimulationConfiguration(registry.get(TEXT), "cs");
    when(http.json(eq("POST"), anyString(), eq(Map.of()), any(), anyDouble()))
        .thenReturn(Map.of("errcode", 0, "errmsg", WEBHOOK, "unexpected", WEBHOOK));
    var text = example(TEXT);
    text.put("mentioned_mobile_list", List.of("13800000000"));
    assertEquals(Map.of("group", "alerts", "errcode", 0, "errmsg", "ok"), send(TEXT, "cs", text));
    var markdown = example(MARKDOWN);
    send(MARKDOWN, "oa", markdown);
    verify(http)
        .json(
            eq("POST"),
            eq(WEBHOOK),
            eq(Map.of()),
            eq(
                Map.of(
                    "msgtype",
                    "text",
                    "text",
                    Map.of(
                        "content",
                        text.get("content"),
                        "mentioned_list",
                        List.of("Employee1"),
                        "mentioned_mobile_list",
                        List.of("13800000000")))),
            anyDouble());
    verify(http)
        .json(
            eq("POST"),
            eq(ENDPOINT + "other"),
            eq(Map.of()),
            eq(
                Map.of(
                    "msgtype", "markdown", "markdown", Map.of("content", markdown.get("content")))),
            anyDouble());
    verifyNoMoreInteractions(http);
  }

  @Test
  void imageHashUsesOriginalBinaryAndDoesNotRequireMediaOrAnAppToken() {
    var params = example(IMAGE);
    when(http.json(eq("POST"), eq(WEBHOOK), anyMap(), any(), anyDouble()))
        .thenReturn(Map.of("errcode", 0));
    send(IMAGE, "cs", params);
    var body = ArgumentCaptor.forClass(Object.class);
    verify(http).json(eq("POST"), eq(WEBHOOK), eq(Map.of()), body.capture(), anyDouble());
    byte[] bytes = Base64.getDecoder().decode(JsonUtils.str(params, "content_base64"));
    String digest = org.springframework.util.DigestUtils.md5DigestAsHex(bytes);
    assertEquals(
        Map.of(
            "msgtype",
            "image",
            "image",
            Map.of("base64", params.get("content_base64"), "md5", digest)),
        body.getValue());
    verifyNoMoreInteractions(http);
  }

  @Test
  void validatesUtf8LimitsMentionsAndImageBytesBeforeAnyAttempt() {
    for (String key : List.of(TEXT, MARKDOWN)) {
      var params = example(key);
      int limit = key.equals(TEXT) ? 2048 : 4096;
      String boundary = "中".repeat(limit / 3) + "a".repeat(limit % 3);
      params.put("content", boundary);
      registry.validate(registry.get(key), params);
      for (String content : List.of("  ", boundary + "a")) {
        params.put("content", content);
        assertThrows(GatewayException.class, () -> registry.validate(registry.get(key), params));
      }
    }
    var text = example(TEXT);
    for (var mentions : List.of(List.of("@all"), List.of("id", "id"), List.of("a|b"))) {
      text.put("mentioned_list", mentions);
      assertThrows(GatewayException.class, () -> registry.validate(registry.get(TEXT), text));
    }
    var image = example(IMAGE);
    byte[] oversized =
        Arrays.copyOf(
            Base64.getDecoder().decode(JsonUtils.str(image, "content_base64")),
            2 * 1024 * 1024 + 1);
    for (String encoded :
        List.of("not-valid!", "R0lGODlh", Base64.getEncoder().encodeToString(oversized))) {
      image.put("content_base64", encoded);
      assertThrows(GatewayException.class, () -> registry.validate(registry.get(IMAGE), image));
    }
    verifyNoInteractions(http);
  }

  @Test
  void configurationRejectsUnsafeOrAmbiguousBindingsAndNeverFallsBack() {
    assertTrue(credentials.sensitive(SECRET));
    assertThrows(
        GatewayException.class,
        () -> adapter.checkSimulationConfiguration(registry.get(TEXT), "sales"));
    var params = example(TEXT);
    params.put("group", "shared");
    assertEquals(403, assertThrows(GatewayException.class, () -> send(TEXT, "cs", params)).status);
    env.setProperty("CREDENTIAL_MASTER_KEY", "local-test-only");
    for (String config :
        List.of(
            "{",
            "null",
            "[]",
            "{\"cs\":{}}",
            "{\"cs\":{},\"cs\":{\"alerts\":\"" + WEBHOOK + "\"}}",
            JsonUtils.write(Map.of("cs", Map.of("alerts", "https://example.org/" + WEBHOOK))),
            JsonUtils.write(Map.of("cs", Map.of("alerts", WEBHOOK + "&extra=1"))),
            JsonUtils.write(Map.of("cs", Map.of("alerts", WEBHOOK))) + " {}")) {
      env.setProperty(SECRET, config);
      var error = assertThrows(GatewayException.class, () -> send(TEXT, "cs", example(TEXT)));
      assertEquals(503, error.status);
      assertFalse(JsonUtils.write(error.payload()).contains(WEBHOOK));
      assertEquals(
          422,
          assertThrows(
                  GatewayException.class,
                  () -> credentials.save("local", Map.of(SECRET, config), "admin"))
              .status);
    }
    verifyNoInteractions(http);
  }

  @Test
  void businessErrorsAndUnknownResponsesNeverLookLikeAcceptedMessages() {
    when(http.json(eq("POST"), eq(WEBHOOK), anyMap(), any(), anyDouble()))
        .thenReturn(Map.of("errcode", 93000, "errmsg", WEBHOOK))
        .thenReturn(Map.of("errcode", "0"))
        .thenReturn(Map.of("errmsg", "ok"))
        .thenThrow(new GatewayException(504, "upstream_timeout", WEBHOOK, true));
    for (int status : List.of(502, 502, 502, 504)) {
      var error = assertThrows(GatewayException.class, () -> send(TEXT, "cs", example(TEXT)));
      assertEquals(status, error.status);
      assertFalse(error.retryable);
      assertFalse(JsonUtils.write(error.payload()).contains(WEBHOOK));
    }
    verify(http, times(4)).json(eq("POST"), eq(WEBHOOK), anyMap(), any(), anyDouble());
  }

  @Test
  void robotQuotaIsSharedAcrossCallersAliasesAndMessageTypes() {
    when(http.json(eq("POST"), anyString(), anyMap(), any(), anyDouble()))
        .thenReturn(Map.of("errcode", 0));
    for (int count = 0; count < 20; count++) send(TEXT, "cs", example(TEXT));
    var params = example(MARKDOWN);
    params.put("group", "shared");
    assertEquals(
        429, assertThrows(GatewayException.class, () -> send(MARKDOWN, "oa", params)).status);
    send(MARKDOWN, "oa", example(MARKDOWN));
    verify(http, times(20)).json(eq("POST"), eq(WEBHOOK), anyMap(), any(), anyDouble());
    verify(http).json(eq("POST"), eq(ENDPOINT + "other"), anyMap(), any(), anyDouble());
  }
}
