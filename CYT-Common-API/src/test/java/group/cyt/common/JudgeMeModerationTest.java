package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.MockAdapter;
import group.cyt.common.module.adapter.source.CustomerSourcesAdapter;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.model.OperationDefinition;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JudgeMeModerationTest {
  final OperationRegistry registry = new OperationRegistry(mock(GatewayStore.class));
  final OperationDefinition operation = registry.get("judgeme.reviews.moderate");
  final CredentialService credentials = mock(CredentialService.class);
  final UpstreamHttp http = mock(UpstreamHttp.class);
  final CustomerSourcesAdapter adapter = new CustomerSourcesAdapter(credentials, http);

  Map<String, Object> request(String curated) {
    when(credentials.resolve(anyString(), anyString())).thenReturn("");
    when(credentials.resolve("JUDGEME_FIXTURE_API_TOKEN", "cs")).thenReturn("fixture-private");
    when(credentials.resolve("JUDGEME_FIXTURE_SHOP_DOMAIN", "cs")).thenReturn("fixture.myshopify.com");
    return registry.validate(operation,
        Map.of("account", "fixture", "review_id", 456, "curated", curated, "confirm", true));
  }

  void respond(int status, String json) {
    when(http.exchange(anyString(), anyString(), anyMap(), any(), anyDouble(), isNull()))
        .thenReturn(new UpstreamHttp.ResponseData(status, Map.of(), json.getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void writesOnlyCuratedAndReturnsBoundAcknowledgement() {
    assertTrue(operation.sensitive() && operation.idempotent() && !operation.readOnly());
    assertTrue(operation.tags().contains("idempotency_required"));
    assertEquals(1, operation.retryMax());
    respond(200, "{\"message\":\"Action performed successful\"}");
    for (String value : new String[]{"ok", "spam"}) {
      var response = adapter.invoke(operation, request(value), "cs");
      assertEquals(Map.of("ok", true, "account", "fixture", "review_id", 456, "curated", value), response);
      verify(http).exchange(eq("PUT"),
          eq("https://api.judge.me/api/v1/reviews/456?shop_domain=fixture.myshopify.com"),
          eq(Map.of("X-Api-Token", "fixture-private", "Content-Type", "application/json")),
          argThat(bytes -> JsonUtils.parse(new String(bytes, StandardCharsets.UTF_8)).equals(Map.of("curated", value))),
          eq(12.0), isNull());
    }
  }

  @Test
  void validatesAndNeverFallsBackOrSimulatesSuccess() {
    var params = request("spam");
    assertEquals(false, JsonUtils.map(new MockAdapter().invoke(operation, params, "cs")).get("ok"));
    params.put("confirm", false);
    assertThrows(GatewayException.class, () -> adapter.invoke(operation, params, "cs"));
    params.put("confirm", true);
    params.put("account", "another");
    assertThrows(GatewayException.class, () -> adapter.invoke(operation, params, "cs"));
    params.put("hidden", true);
    assertThrows(GatewayException.class, () -> registry.validate(operation, params));
    assertThrows(GatewayException.class, () -> request("archived"));
    verifyNoInteractions(http);
  }

  @Test
  void rejectsMalformedNegativeAndAmbiguousReceipts() {
    var params = request("ok");
    for (String body : new String[]{"", "{}", "[]", "{\"message\":\"Not authorized\"}",
        "{\"message\":\"Action performed successful\",\"success\":false}"}) {
      respond(200, body);
      assertThrows(GatewayException.class, () -> adapter.invoke(operation, params, "cs"));
    }
    respond(422, "{}");
    assertEquals("moderation_rejected", assertThrows(GatewayException.class,
        () -> adapter.invoke(operation, params, "cs")).type);
    respond(502, "{}");
    assertThrows(GatewayException.class, () -> adapter.invoke(operation, params, "cs"));
  }
}
