package group.cyt.common;

import static group.cyt.common.core.util.JsonUtils.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.module.adapter.MockAdapter;
import group.cyt.common.module.adapter.aliexpress.AliexpressReviewsAdapter;
import group.cyt.common.module.adapter.lingxing.LingxingAdapter;
import group.cyt.common.module.adapter.support.*;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Only the product review read adapters are invoked. The transport never leaves the JVM. */
class ProductReviewsGatewayTest {
  private final CredentialService credentials = mock(CredentialService.class);
  private final UpstreamHttp http = mock(UpstreamHttp.class);
  private final OperationRegistry registry = new OperationRegistry(mock(GatewayStore.class));

  ProductReviewsGatewayTest() throws Exception {
    Map<String, String> fixtures = Map.of(
        "LINGXING_DEMO_APP_ID", "0123456789abcdef", "LINGXING_DEMO_APP_SECRET", "sample",
        "ALIEXPRESS_DEMO_APP_KEY", "fixture-key", "ALIEXPRESS_DEMO_APP_SECRET", "fixture-secret",
        "ALIEXPRESS_DEMO_ACCESS_TOKEN", "fixture-token");
    when(credentials.resolve(anyString(), eq("cs")))
        .thenAnswer(call -> fixtures.getOrDefault(call.getArgument(0), ""));
  }

  @Test
  void defaultEnterpriseCredentialsAreRecognizedOnlyForDefaultAndSecretsStayMasked() {
    var env = new MockEnvironment().withProperty("ENV", "test")
        .withProperty("CREDENTIAL_MASTER_KEY", "mock-key")
        .withProperty("LINGXING_ACCOUNTS", "default,second");
    var store = mock(GatewayStore.class);
    when(store.one(anyString(), anyString(), anyString())).thenReturn(null);
    var scoped = mock(OperationRegistry.class);
    var contract = MAPPER.createObjectNode();
    var specs = contract.putArray("credentials");
    for (var spec : registry.contract().path("credentials"))
      if ("lingxing".equals(spec.path("platform").asText())) specs.add(spec);
    when(scoped.contract()).thenReturn(contract);
    var service = new CredentialService(store, new GatewaySettings(env), scoped);
    for (String suffix : List.of("APP_ID", "APP_SECRET")) {
      when(store.one("SELECT ciphertext FROM gateway_secret WHERE env=? AND name=?",
                     "test", "LINGXING_" + suffix))
          .thenReturn(obj("ciphertext", service.encrypt("fixture-" + suffix)));
    }
    var status = service.inventory(List.of()).stream().map(v -> map(v))
        .filter(v -> "lingxing".equals(v.get("platform"))).findFirst().orElseThrow();
    var fields = new HashMap<String, Map<String, Object>>();
    for (var entry : list(status.get("vars"))) fields.put(str(map(entry), "name"), map(entry));
    for (String suffix : List.of("APP_ID", "APP_SECRET")) {
      var field = fields.get("LINGXING_DEFAULT_" + suffix);
      assertEquals(true, field.get("set"));
      assertEquals("db", field.get("source"));
      assertTrue(str(field, "hint").contains("LINGXING_" + suffix));
      assertEquals(false, fields.get("LINGXING_SECOND_" + suffix).get("set"));
    }
    assertFalse(write(status).contains("fixture-APP_SECRET"));
  }

  @Test
  void amazonIncludesPositiveReviewsWithoutChangingHistoricalFilter() {
    var filters = new ArrayList<String>();
    when(http.raw(anyString(), anyString(), anyMap(), any(), anyDouble(), isNull()))
        .thenAnswer(call -> {
          String url = call.getArgument(1);
          if (url.endsWith("/access-token"))
            return write(obj("code", "200", "data", obj("access_token", "demo", "expires_in", 3600)))
                .getBytes(StandardCharsets.UTF_8);
          assertTrue(url.contains("/service/v3/data/mws/reviews?"));
          var body = read(new String((byte[]) call.getArgument(3), StandardCharsets.UTF_8));
          assertEquals("2026-12-01", body.get("start_date"));
          filters.add(str(body, "star"));
          int stars = filters.size() == 1 ? 5 : 2;
          return write(obj("code", 0, "total", 1, "data", List.of(obj(
              "review_id", "R1", "last_star", stars, "last_content", "Fixture review",
              "local_info", List.of(obj("local_sku", "DEMO-A")), "review_date", "2026-12-02"))))
              .getBytes(StandardCharsets.UTF_8);
        });
    var adapter = new LingxingAdapter(credentials, http, mock(ErpProxy.class),
                                      mock(TestWritePolicy.class), new TokenCache());
    for (String key : List.of("lingxing.product_reviews.list", "lingxing.reviews.list")) {
      var op = registry.get(key);
      var params = registry.validate(op, obj("account", "demo", "start_date", "2026-12-01",
                                               "end_date", "2026-12-14", "cursor", obj("page", 1)));
      var page = map(adapter.invoke(op, params, "cs"));
      if (key.equals("lingxing.product_reviews.list"))
        assertEquals(false, page.get("uses_default_account"));
      else assertFalse(page.containsKey("uses_default_account"));
      var row = map(list(page.get("items")).getFirst());
      assertEquals("DEMO-A", row.get("sku"));
      assertEquals(filters.size() == 1 ? 5 : 2, row.get("rating"));
      assertEquals(false, page.get("has_more"));
    }
    assertEquals(List.of("1,2,3,4,5", "1,2,3"), filters);
    when(credentials.resolve("LINGXING_ACCOUNT", "cs")).thenReturn("DEMO");
    var product = registry.get("lingxing.product_reviews.list");
    var same = registry.validate(product, obj("account", "demo", "start_date", "2026-12-01",
                                             "end_date", "2026-12-14"));
    assertEquals(true, map(adapter.invoke(product, same, "cs")).get("uses_default_account"));
  }

  private static Map<String, Object> orders() {
    var product = obj("child_id", 201, "product_id", 501, "sku_code", "DEMO-B",
                      "product_name", "Demo product");
    var order = obj("order_id", 101, "product_list", obj("simple_order_product_vo", List.of(product)));
    return obj("aliexpress_trade_redefining_findorderlistsimplequery_response",
               obj("result", obj("total_item", 2, "order_list", obj("simple_order_item_vo", List.of(order)))));
  }

  private static Map<String, Object> buyer() {
    return obj("parent_order_id", 101, "order_id", 201, "product_id", 501, "buyer_evaluation", "4",
               "buyer_fb_date", "2026-12-12 00:01:00", "buyer_feedback", "Demo text",
               "seller_reply", "Reply", "buyer_login_id", "PRIVATE");
  }

  private static Map<String, Object> feedback(List<?> values) {
    return obj("aliexpress_evaluation_listorderevaluation_get_response",
               obj("target_list", obj("trade_evaluation_open_dto", values)));
  }

  private Map<String, Object> invokeAli() {
    var op = registry.get("aliexpress.reviews.list");
    var params = registry.validate(op, obj("cursor", obj("page", 1), "account", "demo", "limit", 1));
    return map(new AliexpressReviewsAdapter(credentials, http).invoke(op, params, "cs"));
  }

  @Test
  void aliProjectsOnlyMatchingBuyerFeedback() {
    var methods = new ArrayList<String>();
    when(http.form(eq("https://api-sg.aliexpress.com/sync"), anyMap(), anyMap())).thenAnswer(call -> {
      Map<String, String> form = call.getArgument(1);
      assertEquals("fixture-token", form.get("session"));
      assertTrue(form.get("sign").matches("[A-F0-9]{64}"));
      assertFalse(form.containsValue("fixture-secret"));
      methods.add(form.get("method"));
      if (methods.size() == 1) {
        assertEquals("FINISH", read(form.get("param1")).get("order_status"));
        return orders();
      }
      assertEquals(List.of(101), read(form.get("trade_evaluation_request")).get("parent_order_ids"));
      return feedback(List.of(buyer()));
    });
    var page = invokeAli();
    assertEquals(List.of("aliexpress.trade.redefining.findorderlistsimplequery",
                         "aliexpress.evaluation.listorderevaluation.get"), methods);
    assertEquals(true, page.get("has_more"));
    assertEquals(2, map(page.get("cursor")).get("page"));
    var item = map(list(page.get("items")).getFirst());
    assertEquals("201", item.get("id"));
    assertEquals("101", item.get("order_no"));
    assertEquals("DEMO-B", item.get("sku"));
    assertEquals(4, item.get("rating"));
    assertEquals("Demo text", item.get("content"));
    assertEquals("2026-12-12", item.get("review_date"));
    assertEquals("2026-12-12 00:01:00", map(item.get("raw")).get("buyer_fb_date"));
    assertEquals(true, item.get("platform_replied"));
    assertFalse(write(page).contains("PRIVATE"));
    verify(credentials).requireAccount("aliexpress", "demo", "cs");
  }

  @Test
  void aliOrderPagesWithoutRatingsStillAdvance() {
    when(http.form(anyString(), anyMap(), anyMap())).thenReturn(orders(), feedback(List.of()));
    var page = invokeAli();
    assertTrue(list(page.get("items")).isEmpty());
    assertEquals(1, page.get("orders_read"));
    assertEquals(true, page.get("has_more"));
  }

  @Test
  void aliRejectsCrossAccountRowsAndInvalidResponses() {
    for (String field : List.of("parent_order_id", "product_id", "buyer_evaluation", "buyer_fb_date")) {
      var bad = buyer();
      bad.put(field, "777");
      when(http.form(anyString(), anyMap(), anyMap())).thenReturn(orders(), feedback(List.of(bad)));
      assertThrows(GatewayException.class, this::invokeAli);
    }
    when(http.form(anyString(), anyMap(), anyMap())).thenReturn(orders(), feedback(List.of(buyer(), buyer())));
    assertThrows(GatewayException.class, this::invokeAli);
    when(http.form(anyString(), anyMap(), anyMap())).thenReturn(obj("error_response", obj("msg", "PRIVATE")));
    assertFalse(assertThrows(GatewayException.class, this::invokeAli).getMessage().contains("PRIVATE"));
  }

  @Test
  void reviewContractsRequireAnAccountAndIdentifySimulatedResponses() {
    for (String key : List.of("lingxing.product_reviews.list", "aliexpress.reviews.list")) {
      var op = registry.get(key);
      assertTrue(op.readOnly(), key);
      assertEquals("30/min", op.quota(), key);
      assertEquals(key.startsWith("lingxing.") ? "/integrations/lingxing/product-reviews/list"
          : "/integrations/aliexpress/reviews/list", op.path(), key);
      var input = key.startsWith("lingxing.")
          ? obj("start_date", "2026-12-01", "end_date", "2026-12-14") : obj();
      assertThrows(GatewayException.class, () -> registry.validate(op, input));
      input.put("account", "demo");
      var page = map(new MockAdapter().invoke(op, registry.validate(op, input), "cs"));
      assertEquals(true, page.get("_mock"));
      assertEquals(false, page.get("has_more"));
      assertEquals(1, map(page.get("cursor")).get("page"));
      assertEquals(List.of(), page.get("items"));
    }
  }

  @Test
  void aliStopsOnAnEmptyOrderListAndRejectsIncompletePages() {
    String endpoint = "aliexpress_trade_redefining_findorderlistsimplequery_response";
    when(http.form(anyString(), anyMap(), anyMap())).thenReturn(
        obj(endpoint, obj("result", obj("total_item", 0))),
        obj(endpoint, obj("result", obj("total_item", 3, "order_list", List.of()))));
    var empty = invokeAli();
    assertEquals(false, empty.get("has_more"));
    assertEquals(0, empty.get("orders_read"));
    assertThrows(GatewayException.class, this::invokeAli);
    verify(http, times(2)).form(anyString(), anyMap(), anyMap());
  }

  @Test
  void aliRejectsAnUnknownAccountBeforeNetworkAccess() {
    when(credentials.resolve(anyString(), eq("cs"))).thenReturn("");
    assertThrows(GatewayException.class, this::invokeAli);
    verifyNoInteractions(http);
  }
}
