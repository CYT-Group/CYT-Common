package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.module.adapter.shopify.ShopifyAdapter;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.model.OperationDefinition;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.env.MockEnvironment;

class ShopifyOrderWritebackPolicyTest {
  private static final String STORE = "fixture.myshopify.com";

  @Test
  void requiresTheConfiguredTestEnvironmentStoreAndAuthenticatedKey() {
    var settings = new GatewaySettings(
        new MockEnvironment()
            .withProperty("ENV", "test")
            .withProperty("GATEWAY_CS_SHOPIFY_ORDER_WRITEBACK_STORES", STORE)
            .withProperty("GATEWAY_CS_SHOPIFY_ORDER_WRITEBACK_KEY_ID", "12"));
    var policy = new TestWritePolicy(settings);
    assertTrue(policy.authorizeCsOrderUpdate("cs", STORE, "12"));
    assertFalse(policy.authorizeCsOrderUpdate("cs", "other.myshopify.com", "12"));
    assertThrows(GatewayException.class, () -> policy.authorizeCsOrderUpdate("cs", STORE, ""));
    assertThrows(GatewayException.class, () -> policy.authorizeCsOrderUpdate("cs", STORE, "13"));
    assertThrows(GatewayException.class, () -> policy.authorizeCsOrderUpdate("other", STORE, "12"));
    settings.markProductionEnvironment();
    assertFalse(policy.authorizeCsOrderUpdate("cs", STORE, "12"));
  }

  @Test
  void productionUpdatesUseTheCsWritebackKeyAndManagedStoreCredentials() {
    var env = new MockEnvironment()
        .withProperty("ENV", "production")
        .withProperty("GATEWAY_CS_SHOPIFY_ORDER_WRITEBACK_KEY_ID", "12");
    var policy = new TestWritePolicy(new GatewaySettings(env));
    assertTrue(policy.authorizeCsOrderUpdate("cs", STORE, "12"));
    assertTrue(policy.authorizeCsOrderUpdate("cs", "another-store.myshopify.com", "12"));
    assertFalse(policy.authorizeCsOrderUpdate("sales", STORE, "12"));
    assertThrows(GatewayException.class, () -> policy.authorizeCsOrderUpdate("cs", STORE, ""));
    assertThrows(GatewayException.class, () -> policy.authorizeCsOrderUpdate("cs", STORE, "13"));
    for (String invalid : List.of("", "not-a-store", STORE + ".invalid", "https://" + STORE))
      assertThrows(GatewayException.class, () -> policy.authorizeCsOrderUpdate("cs", invalid, "12"));
    assertThrows(GatewayException.class, () -> policy.authorizeCsOrderCancel("cs", STORE, "12"));
    assertFalse(policy.authorizeCsDraftOrder("cs", STORE, "12"));
  }

  @Test
  void requiresProductionAndAnExactStoreAndKeyForCancellation() {
    var env = new MockEnvironment()
        .withProperty("ENV", "production")
        .withProperty("GATEWAY_CS_SHOPIFY_ORDER_CANCEL_STORES", STORE)
        .withProperty("GATEWAY_CS_SHOPIFY_ORDER_CANCEL_KEY_ID", "12");
    var policy = new TestWritePolicy(new GatewaySettings(env));
    assertTrue(policy.authorizeCsOrderCancel("cs", STORE.toUpperCase(java.util.Locale.ROOT), "12"));
    assertThrows(GatewayException.class, () -> policy.authorizeCsOrderUpdate("cs", STORE, "12"));
    assertThrows(GatewayException.class, () -> policy.authorizeCsOrderCancel("cs", "other.myshopify.com", "12"));
    assertThrows(GatewayException.class, () -> policy.authorizeCsOrderCancel("cs", STORE, ""));
    assertThrows(GatewayException.class, () -> policy.authorizeCsOrderCancel("cs", STORE, "13"));
    assertThrows(GatewayException.class, () -> policy.authorizeCsOrderCancel("other", STORE, "12"));
    env.setProperty("GATEWAY_CS_SHOPIFY_ORDER_CANCEL_STORES", "");
    assertThrows(GatewayException.class, () -> policy.authorizeCsOrderCancel("cs", STORE, "12"));
    env.setProperty("ENV", "test");
    assertFalse(policy.authorizeCsOrderCancel("cs", STORE, "12"));
  }

  @Test
  void dynamicLiveRefundsStillRequireDedicatedProductionKeyAndCanonicalStore() {
    var system = TestWritePolicy.CS_LIVE_REFUND_SYSTEM;
    var refund = TestWritePolicy.SHOPIFY_REFUND_CREATE;
    var other = "another-shop.myshopify.com";
    var env = new MockEnvironment()
        .withProperty("ENV", "production")
        .withProperty("GATEWAY_CS_SHOPIFY_LIVE_REFUND_STORES", STORE)
        .withProperty("GATEWAY_CS_SHOPIFY_LIVE_REFUND_KEY_ID", "12")
        .withProperty("GATEWAY_CS_SHOPIFY_LIVE_REFUND_LEGACY_KEY_ID", "17");
    var policy = new TestWritePolicy(new GatewaySettings(env));
    assertTrue(policy.authorizeCsLiveRefund(system, refund, STORE, "12"));
    assertFalse(policy.authorizeCsLiveRefund("cs", refund, other, "11"));
    assertThrows(GatewayException.class,
        () -> policy.authorizeCsLiveRefund(system, refund, other, "12"));
    assertThrows(GatewayException.class,
        () -> policy.authorizeCsLiveRefund(system, refund, STORE, "17"));

    env.setProperty("GATEWAY_CS_SHOPIFY_LIVE_REFUND_DYNAMIC_STORES", "true");
    assertTrue(policy.authorizeCsLiveRefund(system, refund, other, "12"));
    assertTrue(policy.authorizeCsLiveRefund(system, refund, STORE, "17"));
    assertThrows(GatewayException.class,
        () -> policy.authorizeCsLiveRefund(system, refund, other, "17"));
    assertThrows(GatewayException.class,
        () -> policy.authorizeCsLiveRefund(system, "shopify.orders.list", STORE, "17"));
    assertThrows(GatewayException.class,
        () -> policy.authorizeCsLiveRefund("cs", refund, other, "11"));
    assertThrows(GatewayException.class,
        () -> policy.authorizeCsLiveRefund(system, refund, other, "11"));
    for (var invalid : List.of("", "https://" + other, other + ":443", other + "/admin",
        other + ".invalid", "-brand.myshopify.com", "a.b.myshopify.com")) {
      assertThrows(GatewayException.class,
          () -> policy.authorizeCsLiveRefund(system, refund, invalid, "12"));
      assertThrows(GatewayException.class,
          () -> policy.authorizeCsLiveRefund("cs", refund, invalid, "11"));
    }
    assertThrows(GatewayException.class,
        () -> policy.authorizeCsLiveRefund(system, "shopify.orders.list", other, "12"));
    assertFalse(policy.authorizeCsLiveRefund("cs", "shopify.orders.list", other, "11"));

    env.setProperty("ENV", "test");
    env.setProperty("GATEWAY_ENABLE_TEST_WRITES", "true");
    env.setProperty("GATEWAY_TEST_SHOPIFY_STORES", other);
    assertFalse(policy.authorizeCsLiveRefund("cs", refund, other, "11"));
    assertDoesNotThrow(() -> policy.requireTarget("shopify", other));
    assertThrows(GatewayException.class,
        () -> policy.authorizeCsLiveRefund(system, refund, other, "12"));
  }

  @ParameterizedTest
  @CsvSource({"true,true", "false,true", "true,false"})
  void checksShopIdentityAndWriteScopeBeforeSendingAnOrderMutation(boolean writeScope, boolean sameShop) {
    var credentials = mock(CredentialService.class);
    var http = mock(UpstreamHttp.class);
    when(credentials.resolve("SHOPIFY_STORE", "cs")).thenReturn(STORE);
    when(credentials.resolve("SHOPIFY_API_VERSION", "cs")).thenReturn("2026-07");
    when(credentials.required("SHOPIFY_STORE", "cs")).thenReturn(STORE);
    when(credentials.required("SHOPIFY_ACCESS_TOKEN", "cs")).thenReturn("fixture");
    when(http.object(eq("POST"), anyString(), anyMap(), anyMap()))
        .thenReturn(Map.of("data", Map.of("shop", Map.of("myshopifyDomain", sameShop ? STORE : "other.myshopify.com"),
            "currentAppInstallation", Map.of("accessScopes",
            List.of(Map.of("handle", writeScope ? "write_orders" : "read_orders"))))))
        .thenReturn(Map.of("data", Map.of("orderUpdate", Map.of(
            "order", Map.of("note", "test"), "userErrors", List.of()))));
    var op = new OperationDefinition("shopify.orders.update", "shopify", "", "", "", true, true,
        30, 0, "", false, List.of("write"), "", 0, "", null);
    var shopify = new ShopifyAdapter(credentials, http, mock(TestWritePolicy.class));
    var params = Map.<String, Object>of("store", STORE, "order_id", "gid://shopify/Order/1", "note", "test");
    if (writeScope && sameShop) {
      shopify.invokeCsOrderWriteback(op, params, "cs");
    } else {
      var error = assertThrows(GatewayException.class,
          () -> shopify.invokeCsOrderWriteback(op, params, "cs"));
      assertEquals(403, error.status);
      assertTrue(error.getMessage().contains(sameShop ? "write_orders" : "店铺不一致"));
    }
    var calls = inOrder(http);
    calls.verify(http).object(eq("POST"), anyString(), anyMap(),
        argThat(body -> body.toString().contains("currentAppInstallation")
            && body.toString().contains("myshopifyDomain")));
    if (writeScope && sameShop) calls.verify(http).object(eq("POST"), anyString(), anyMap(),
        argThat(body -> body.toString().contains("orderUpdate")));
    verifyNoMoreInteractions(http);
  }

  @Test
  void draftInputErrorsIdentifyTheFieldWithoutEchoingPrivateDataOrRetryingPartialWrites() {
    var credentials = mock(CredentialService.class);
    var http = mock(UpstreamHttp.class);
    when(credentials.resolve("SHOPIFY_STORE", "cs")).thenReturn(STORE);
    when(credentials.resolve("SHOPIFY_API_VERSION", "cs")).thenReturn("2026-07");
    when(credentials.required("SHOPIFY_STORE", "cs")).thenReturn(STORE);
    when(credentials.required("SHOPIFY_ACCESS_TOKEN", "cs")).thenReturn("fixture");
    var errors = List.of(Map.of(
        "message", "Variable $input of type DraftOrderInput! was provided invalid value for shippingAddress.countryCode",
        "extensions", Map.of("value", Map.of("email", "private@example.invalid"),
            "problems", List.of(Map.of("path", List.of("shippingAddress", "countryCode"))))));
    Map<String, Object> scope = Map.of("data", Map.of("currentAppInstallation", Map.of(
        "accessScopes", List.of(Map.of("handle", "write_draft_orders")))));
    when(http.object(eq("POST"), anyString(), anyMap(), anyMap()))
        .thenReturn(scope).thenReturn(Map.of("errors", errors))
        .thenReturn(scope).thenReturn(Map.of("errors", errors, "data", Map.of("draftOrderCreate", Map.of())))
        .thenReturn(scope).thenReturn(Map.of("errors", List.of(Map.of("message", "internal error"))));
    var op = new OperationDefinition("shopify.draft_orders.create", "shopify", "", "", "", true,
        true, 30, 0, "", false, List.of("write"), "", 0, "", null);
    var adapter = new ShopifyAdapter(credentials, http, mock(TestWritePolicy.class));
    var input = Map.<String, Object>of("store", STORE, "address", Map.of("countryCodeV2", "UK"));
    var rejection = assertThrows(GatewayException.class, () -> adapter.invokeCsOrderWriteback(op, input, "cs"));
    assertEquals("invalid_params", rejection.type);
    assertTrue(rejection.getMessage().contains("GB"));
    assertFalse(rejection.payload().toString().contains("private@example.invalid"));
    for (int i = 0; i < 2; ++i) {
      var unknown = assertThrows(GatewayException.class, () -> adapter.invokeCsOrderWriteback(op, input, "cs"));
      assertEquals("upstream_error", unknown.type);
    }
  }

  @ParameterizedTest
  @CsvSource({"create, false, write_draft_orders", "update_items, false, write_draft_orders",
      "invoice, false, write_draft_orders",
      "complete, false, write_draft_orders", "delete, false, write_draft_orders",
      "inspect, true, read_draft_orders", "calculate, true, write_draft_orders"})
  void distinguishesDraftPermissionsFromAnExistingOrderWriteScope(
      String action, boolean readOnly, String requiredScope) {
    var credentials = mock(CredentialService.class);
    var http = mock(UpstreamHttp.class);
    var policy = mock(TestWritePolicy.class);
    when(credentials.resolve("SHOPIFY_STORE", "cs")).thenReturn(STORE);
    when(credentials.resolve("SHOPIFY_API_VERSION", "cs")).thenReturn("2026-07");
    when(credentials.required("SHOPIFY_STORE", "cs")).thenReturn(STORE);
    when(credentials.required("SHOPIFY_ACCESS_TOKEN", "cs")).thenReturn("fixture");
    when(http.object(eq("POST"), anyString(), anyMap(), anyMap()))
        .thenReturn(Map.of("data", Map.of("currentAppInstallation", Map.of(
            "accessScopes", List.of(Map.of("handle", "write_orders"))))));
    var operation = new OperationDefinition("shopify.draft_orders." + action, "shopify",
        "", "", "", true, !readOnly, 30, 0, "", false,
        List.of(readOnly ? "read" : "write"), "", 0, "", null);
    var shopify = new ShopifyAdapter(credentials, http, policy);
    var error = assertThrows(GatewayException.class,
        () -> shopify.invoke(operation, Map.of("store", STORE, "email", "qa@example.invalid"), "cs"));
    assertEquals(403, error.status);
    assertTrue(error.getMessage().contains(requiredScope));
    verify(http).object(eq("POST"), anyString(), anyMap(),
        argThat(body -> body.toString().contains("currentAppInstallation")));
    verifyNoMoreInteractions(http);
  }
}
