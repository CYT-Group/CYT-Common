package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.MockAdapter;
import group.cyt.common.module.adapter.shopify.ShopifyAdapter;
import group.cyt.common.module.adapter.shopify.ShopifyRefundMethods;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class ShopifyRefundMethodsTest {
  @Test
  void emptyGatewayLabelsUseTheSameFallbackAsPython() throws Exception {
    var o = order();
    JsonUtils.map(JsonUtils.at(o, "full.suggestedTransactions.0")).put("formattedGateway", "");
    JsonUtils.map(JsonUtils.at(o, "transactions.0")).put("formattedGateway", "");
    var q = ShopifyRefundMethods.buildQuote(o, params());
    assertEquals("shopify_payments", JsonUtils.at(q, "allocations.0.label"));
    assertEquals("shopify_payments", JsonUtils.at(q, "payments.0.label"));
  }

  static List<Map<String, Object>> fixtures() throws Exception {
    try (var input =
        ShopifyRefundMethodsTest.class.getResourceAsStream("/shopify-refund-parity.json")) {
      return JsonUtils.MAPPER.readValue(
          input, new com.fasterxml.jackson.core.type.TypeReference<>() {});
    }
  }

  static Stream<Arguments> parityCases() throws Exception {
    return fixtures().stream().map(f -> Arguments.of(f.get("name"), f));
  }

  private static Map<String, Object> copy(Object value) {
    return JsonUtils.read(JsonUtils.write(value));
  }

  private Map<String, Object> order() throws Exception {
    return copy(fixtures().getFirst().get("order"));
  }

  private Map<String, Object> params() throws Exception {
    return copy(fixtures().getFirst().get("params"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("parityCases")
  void pythonAndJavaReturnTheSamePlanAndApprovalHash(String name, Map<String, Object> fixture)
      throws Exception {
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var p = registry.validate(registry.get("shopify.refunds.quote"), copy(fixture.get("params")));
    var actual = ShopifyRefundMethods.buildQuote(copy(fixture.get("order")), p);
    assertEquals(
        JsonUtils.write(JsonUtils.sorted(fixture.get("expected"))),
        JsonUtils.write(JsonUtils.sorted(actual)),
        name);
  }

  @Test
  void contractsUseTheSamePathsAndRejectUnconfirmedAndMalformedMoneyWrites() throws Exception {
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var op = registry.get("shopify.store_credit.credit");
    assertEquals("/integrations/shopify/store-credit/credit", op.path());
    assertTrue(op.sensitive());
    assertTrue(op.idempotent());
    assertEquals(0, op.retryMax());
    assertTrue(op.tags().contains("idempotency_required"));
    var p =
        JsonUtils.obj(
            "store",
            "fixture.myshopify.com",
            "order_id",
            "gid://shopify/Order/1",
            "customer_id",
            "gid://shopify/Customer/2",
            "amount",
            "20.00",
            "currency",
            "EUR",
            "confirm",
            true);
    registry.validate(op, p);
    for (Object confirm : List.of(false, "true", 1)) {
      var invalid = new LinkedHashMap<>(p);
      invalid.put("confirm", confirm);
      assertThrows(GatewayException.class, () -> registry.validate(op, invalid));
    }
    for (String amount : List.of("NaN", "Infinity", "-1", "0")) {
      var invalid = new LinkedHashMap<>(p);
      invalid.put("amount", amount);
      assertThrows(GatewayException.class, () -> registry.validate(op, invalid));
    }
    var invalid = new LinkedHashMap<>(p);
    invalid.put("arbitrary_graphql", "mutation { anything }");
    assertThrows(GatewayException.class, () -> registry.validate(op, invalid));
  }

  @Test
  void mixedPartialRefundRequiresAValidExplicitAllocation() throws Exception {
    var p = params();
    p.put("amount", "20.00");
    var o = order();
    assertThrows(GatewayException.class, () -> ShopifyRefundMethods.buildQuote(o, p));
    for (var parts :
        List.of(
            List.of(JsonUtils.obj("parent_id", "gid://shopify/OrderTransaction/1", "amount", "80")),
            List.of(
                JsonUtils.obj("parent_id", "gid://shopify/OrderTransaction/99", "amount", "20")),
            List.of(
                JsonUtils.obj("parent_id", "gid://shopify/OrderTransaction/2", "amount", "10"),
                JsonUtils.obj("parent_id", "gid://shopify/OrderTransaction/2", "amount", "10")))) {
      p.put("allocations", parts);
      assertThrows(GatewayException.class, () -> ShopifyRefundMethods.buildQuote(o, p));
    }
  }

  @Test
  void unknownCurrenciesIncompleteTransactionsAndMissingTaxesFailClosed() throws Exception {
    var p = params();
    var o = order();
    p.put("currency", "USD");
    assertThrows(GatewayException.class, () -> ShopifyRefundMethods.buildQuote(o, p));
    p.put("currency", null);
    JsonUtils.map(o.get("transactionsCount")).put("count", 3);
    assertThrows(GatewayException.class, () -> ShopifyRefundMethods.buildQuote(o, p));
    var missing = order();
    JsonUtils.map(missing.get("full")).remove("totalTaxSet");
    assertThrows(GatewayException.class, () -> ShopifyRefundMethods.buildQuote(missing, p));
  }

  private ShopifyAdapter adapter(UpstreamHttp http, TestWritePolicy policy) throws Exception {
    var credentials = mock(CredentialService.class);
    when(credentials.resolve(anyString(), anyString())).thenReturn("");
    when(credentials.resolve("SHOPIFY_STORE", "cs")).thenReturn("fixture.myshopify.com");
    when(credentials.required("SHOPIFY_STORE", "cs")).thenReturn("fixture.myshopify.com");
    when(credentials.required("SHOPIFY_ACCESS_TOKEN", "cs")).thenReturn("fixture-private-token");
    return new ShopifyAdapter(credentials, http, policy);
  }

  private static Map<String, Object> usd(String amount) {
    var money = Map.of("amount", amount, "currencyCode", "USD");
    return JsonUtils.obj("presentmentMoney", money, "shopMoney", money);
  }

  private Map<String, Object> directRefundOrder() throws Exception {
    var order = order();
    order.put("presentmentCurrencyCode", "USD");
    order.put("totalPriceSet", usd("93.97"));
    order.put("totalReceivedSet", usd("93.97"));
    order.put("totalRefundedSet", usd("0.00"));
    var sale = JsonUtils.map(JsonUtils.at(order, "transactions.0"));
    sale.put("kind", "SALE");
    sale.put("amountSet", usd("82.11"));
    var capture = JsonUtils.map(JsonUtils.at(order, "transactions.1"));
    capture.put("kind", "CAPTURE");
    capture.put("gateway", "shop_cash");
    capture.put("amountSet", usd("11.86"));
    var full = JsonUtils.map(order.get("full"));
    full.replaceAll((field, value) -> field.endsWith("Set") ? usd("0.00") : value);
    full.put("amountSet", usd("93.97"));
    full.put("maximumRefundableSet", usd("93.97"));
    JsonUtils.map(full.get("shipping")).replaceAll((field, value) -> usd("0.00"));
    for (int index = 0; index < 2; index++) {
      var payment = JsonUtils.map(JsonUtils.at(order, "transactions." + index));
      var suggested = JsonUtils.map(JsonUtils.at(full, "suggestedTransactions." + index));
      suggested.put("gateway", payment.get("gateway"));
      suggested.put("parentTransaction", payment);
      suggested.put("amountSet", payment.get("amountSet"));
      suggested.put("maximumRefundableSet", payment.get("amountSet"));
    }
    return order;
  }

  @Test
  void dedicatedOrderRefundUsesBothOriginalSameCurrencyPaymentParents() throws Exception {
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var op = registry.get("shopify.refunds.create");
    var http = mock(UpstreamHttp.class);
    var order = directRefundOrder();
    var input = new AtomicReference<Map<String, Object>>();
    when(http.object(eq("POST"), anyString(), anyMap(), anyMap()))
        .thenAnswer(call -> {
          var body = JsonUtils.map(call.getArgument(3));
          var query = JsonUtils.str(body, "query");
          if (query.contains("currentAppInstallation"))
            return JsonUtils.obj("data", JsonUtils.obj(
                "shop", Map.of("myshopifyDomain", "fixture.myshopify.com"),
                "currentAppInstallation", Map.of("accessScopes", List.of(Map.of("handle", "write_orders")))));
          if (query.contains("query RefundPaymentContext")) return Map.of("data", Map.of("order", order));
          assertTrue(query.contains("@idempotent(key: \"fixture-live\")"));
          input.set(JsonUtils.map(JsonUtils.at(body, "variables.input")));
          return JsonUtils.obj("data", JsonUtils.obj("refundCreate", JsonUtils.obj(
              "order", Map.of("id", order.get("id")),
              "refund", JsonUtils.obj("id", "gid://shopify/Refund/8", "totalRefundedSet", usd("93.97"),
                  "transactions", Map.of("nodes", List.of(
                      refundTransaction("shopify_payments", "gid://shopify/OrderTransaction/1", usd("82.11")),
                      refundTransaction("shop_cash", "gid://shopify/OrderTransaction/2", usd("11.86"))))),
              "userErrors", List.of())));
        });
    var params = JsonUtils.obj("store", "fixture.myshopify.com", "order_id", order.get("id"),
        "amount", "93.97", "currency", "USD", "confirm", true, "idempotency_key", "fixture-live");
    var shopify = adapter(http, mock(TestWritePolicy.class));
    shopify.invokeCsOrderWriteback(op, registry.validate(op, params), TestWritePolicy.CS_LIVE_REFUND_SYSTEM);
    assertEquals("USD", input.get().get("currency"));
    assertEquals("82.11", JsonUtils.at(input.get(), "transactions.0.amount"));
    assertEquals("11.86", JsonUtils.at(input.get(), "transactions.1.amount"));
    assertEquals("shop_cash", JsonUtils.at(input.get(), "transactions.1.gateway"));

    input.set(null);
    var extraParameters = Map.of("target", "store_credit", "allocations", List.of(),
        "items", List.of(), "refund_shipping", true);
    extraParameters.forEach((name, value) -> {
      var invalid = new LinkedHashMap<>(params);
      invalid.put(name, value);
      assertThrows(GatewayException.class, () -> registry.validate(op, invalid));
    });
    params.put("currency", "EUR");
    assertThrows(GatewayException.class,
        () -> shopify.invokeCsOrderWriteback(op, registry.validate(op, params), TestWritePolicy.CS_LIVE_REFUND_SYSTEM));
    assertNull(input.get());
    params.put("currency", "USD");
    params.put("amount", "50.00");
    assertThrows(GatewayException.class,
        () -> shopify.invokeCsOrderWriteback(op, registry.validate(op, params), TestWritePolicy.CS_LIVE_REFUND_SYSTEM));
    assertNull(input.get());
  }

  private static Map<String, Object> refundTransaction(String gateway, String parent, Object money) {
    return JsonUtils.obj("id", "gid://shopify/OrderTransaction/" + (parent.endsWith("/2") ? "12" : "11"),
        "gateway", gateway, "kind", "REFUND", "status", "SUCCESS",
        "parentTransaction", parent.isEmpty() ? null : Map.of("id", parent), "amountSet", money);
  }

  @ParameterizedTest
  @ValueSource(strings = {"original", "store_credit"})
  void dedicatedOrderRefundUsesCustomerCadWithUsdShopMoney(String target) throws Exception {
    var encoded = JsonUtils.write(directRefundOrder());
    var order = JsonUtils.read(encoded
        .replace("\"presentmentCurrencyCode\":\"USD\"", "\"presentmentCurrencyCode\":\"CAD\"")
        .replaceAll("(\"presentmentMoney\":\\{[^}]*\"currencyCode\":)\"USD\"", "$1\"CAD\""));
    var full = JsonUtils.map(order.get("full"));
    var suggested = JsonUtils.list(full.get("suggestedTransactions"));
    full.put("suggestedTransactions", List.of(suggested.getFirst()));
    var parent = JsonUtils.str(JsonUtils.map(JsonUtils.at(suggested.getFirst(), "parentTransaction")), "id");
    var money = Map.of("presentmentMoney", Map.of("amount", "50.89", "currencyCode", "CAD"),
        "shopMoney", Map.of("amount", "36.65", "currencyCode", "USD"));
    boolean credit = "store_credit".equals(target);
    var receipt = JsonUtils.obj(
        "order", Map.of("id", order.get("id"), "totalRefundedSet", money),
        "refund", JsonUtils.obj("id", "gid://shopify/Refund/8", "totalRefundedSet", money,
            "transactions", Map.of("nodes", List.of(credit
                ? refundTransaction("shopify_store_credit", "", money)
                : refundTransaction("shopify_payments", parent, money)))),
        "userErrors", List.of());
    var input = new AtomicReference<Map<String, Object>>();
    var http = liveCreditHttp(order, receipt, input);
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var op = registry.get("shopify.refunds.create");
    var shopify = adapter(http, mock(TestWritePolicy.class));
    var params = creditParams(order, "50.89");
    params.put("currency", "CAD");
    params.put("refund_target", target);
    var result = shopify.invokeCsOrderWriteback(op, registry.validate(op, params), TestWritePolicy.CS_LIVE_REFUND_SYSTEM);
    assertEquals(target, JsonUtils.at(result, "refund_target"));
    assertEquals("CAD", input.get().get("currency"));
    if (credit) {
      assertEquals("50.89", JsonUtils.at(input.get(), "refundMethods.0.storeCreditRefund.amount.amount"));
      assertEquals("CAD", JsonUtils.at(input.get(), "refundMethods.0.storeCreditRefund.amount.currencyCode"));
      assertFalse(input.get().containsKey("transactions"));
    } else {
      assertEquals("50.89", JsonUtils.at(input.get(), "transactions.0.amount"));
      assertEquals(parent, JsonUtils.at(input.get(), "transactions.0.parentId"));
      assertFalse(input.get().containsKey("refundMethods"));
    }
    input.set(null);
    for (String incorrectCurrency : Arrays.asList("USD", null)) {
      if (incorrectCurrency == null) params.remove("currency");
      else params.put("currency", incorrectCurrency);
      assertEquals(422, assertThrows(GatewayException.class, () -> shopify.invokeCsOrderWriteback(
          op, registry.validate(op, params), TestWritePolicy.CS_LIVE_REFUND_SYSTEM)).status);
      assertNull(input.get());
    }
  }

  @Test
  void batchRefundTotalsCountOnlySuccessfulTransactionsAttachedToRefunds() throws Exception {
    var ids = List.of("gid://shopify/Order/1", "gid://shopify/Order/2");
    var success = Map.of("id", "gid://shopify/OrderTransaction/3", "kind", "REFUND",
        "status", "SUCCESS", "amountSet", usd("15.00"));
    var pending = Map.of("id", "gid://shopify/OrderTransaction/4", "kind", "REFUND",
        "status", "PENDING", "amountSet", usd("10.00"));
    var transactions = Map.of("edges", List.of(Map.of("node", success), Map.of("node", pending)),
        "pageInfo", Map.of("hasNextPage", false));
    var first = Map.of("id", ids.getFirst(), "updatedAt", "2026-12-09T09:00:00Z",
        "totalRefundedSet", usd("120.00"), "refunds", List.of());
    var second = Map.of("id", ids.getLast(), "updatedAt", "2026-12-09T09:00:00Z",
        "totalRefundedSet", usd("25.00"), "refunds",
        List.of(Map.of("id", "gid://shopify/Refund/7", "transactions", transactions)));
    var http = mock(UpstreamHttp.class);
    when(http.object(eq("POST"), anyString(), anyMap(), anyMap()))
        .thenReturn(Map.of("data", Map.of("nodes", List.of(first, second))));
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var op = registry.get("shopify.refunds.list");
    var result = adapter(http, mock(TestWritePolicy.class)).invoke(op,
        registry.validate(op, Map.of("store", "fixture.myshopify.com", "order_ids", ids)), "cs");
    assertEquals("120.00", JsonUtils.at(result, "orders.0.gross_refunded"));
    assertEquals("0", JsonUtils.at(result, "orders.0.refunded"));
    assertEquals("15.00", JsonUtils.at(result, "orders.1.refunded"));
    verify(http).object(eq("POST"), anyString(), anyMap(),
        argThat(body -> ids.equals(JsonUtils.at(body, "variables.ids"))));
  }

  @Test
  void exactOrderRefundListCompletesTransactionsInBothCurrencies() throws Exception {
    String orderId = "gid://shopify/Order/1";
    String refundId = "gid://shopify/Refund/8";
    var amount = Map.of("presentmentMoney", Map.of("amount", "20.00", "currencyCode", "CAD"),
        "shopMoney", Map.of("amount", "14.40", "currencyCode", "USD"));
    var transaction = Map.of("id", "gid://shopify/OrderTransaction/7", "kind", "REFUND",
        "status", "SUCCESS", "gateway", "shopify_store_credit", "amountSet", amount);
    var first = Map.of("id", refundId, "transactions", Map.of(
        "edges", List.of(Map.of("node", transaction)),
        "pageInfo", Map.of("hasNextPage", true, "endCursor", "next-refund-transaction")));
    var http = mock(UpstreamHttp.class);
    when(http.object(eq("POST"), anyString(), anyMap(), anyMap())).thenAnswer(invocation -> {
      Map<?, ?> body = invocation.getArgument(3);
      if (body.get("query").toString().contains("query RefundOrders")) {
        var variables = JsonUtils.map(body.get("variables"));
        assertEquals(true, variables.get("complete"));
        assertTrue(variables.containsKey("refundLimit"));
        assertNull(variables.get("refundLimit"));
        return Map.of("data", Map.of("orders", Map.of(
            "edges", List.of(Map.of("node", Map.of("id", orderId, "refunds", List.of(first)))),
            "pageInfo", Map.of("hasNextPage", false))));
      }
      assertEquals(Map.of("id", refundId, "after", "next-refund-transaction"), body.get("variables"));
      return Map.of("data", Map.of("node", Map.of("id", refundId, "transactions", Map.of(
          "edges", List.of(Map.of("node", Map.of("id", "gid://shopify/OrderTransaction/8"))),
          "pageInfo", Map.of("hasNextPage", false)))));
    });
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var op = registry.get("shopify.refunds.list");
    var result = adapter(http, mock(TestWritePolicy.class)).invoke(op,
        registry.validate(op, Map.of("store", "fixture.myshopify.com", "query", "id:1", "limit", 1)), "cs");
    assertEquals(orderId, JsonUtils.at(result, "complete_order_id"));
    assertEquals(amount, JsonUtils.at(result, "items.0.transactions.0.amountSet"));
    assertEquals("gid://shopify/OrderTransaction/8", JsonUtils.at(result, "items.0.transactions.1.id"));
    verify(http, times(2)).object(eq("POST"), anyString(), anyMap(), anyMap());
  }

  @Test
  void dedicatedRefundChecksTheUpstreamStoreBeforeReadingPayments() throws Exception {
    var http = mock(UpstreamHttp.class);
    when(http.object(eq("POST"), anyString(), anyMap(), anyMap())).thenReturn(
        Map.of("data", Map.of("shop", Map.of("myshopifyDomain", "other.myshopify.com"),
            "currentAppInstallation", Map.of("accessScopes", List.of(Map.of("handle", "write_orders"))))));
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var op = registry.get("shopify.refunds.create");
    var params = JsonUtils.obj("store", "fixture.myshopify.com", "order_id", "gid://shopify/Order/1",
        "amount", "93.97", "currency", "USD", "confirm", true, "idempotency_key", "fixture-live");
    var shopify = adapter(http, mock(TestWritePolicy.class));
    assertEquals(403, assertThrows(GatewayException.class,
        () -> shopify.invokeCsOrderWriteback(op, registry.validate(op, params), TestWritePolicy.CS_LIVE_REFUND_SYSTEM)).status);
    verify(http).object(eq("POST"), anyString(), anyMap(),
        argThat(body -> body.toString().contains("currentAppInstallation")));
    verifyNoMoreInteractions(http);
  }

  @Test
  void dedicatedRefundCannotUseASharedTokenForAnotherConfiguredStore() {
    var http = mock(UpstreamHttp.class);
    var credentials = mock(CredentialService.class);
    var store = "second.myshopify.com";
    when(credentials.resolve("SHOPIFY_STORE", "cs")).thenReturn("first.myshopify.com");
    when(credentials.systemForStore("SHOPIFY_STORE", store)).thenReturn("second");
    when(credentials.required("SHOPIFY_STORE", "second")).thenReturn(store);
    when(credentials.resolve("SHOPIFY_API_VERSION", "second")).thenReturn("2026-07");
    when(credentials.raw("SHOPIFY_SECOND_ACCESS_TOKEN")).thenReturn("");

    var registry = new OperationRegistry(mock(GatewayStore.class));
    var op = registry.get("shopify.refunds.create");
    var params = JsonUtils.obj("store", store, "order_id", "gid://shopify/Order/1",
        "amount", "93.97", "currency", "USD", "confirm", true, "idempotency_key", "fixture-live");
    var shopify = new ShopifyAdapter(credentials, http, mock(TestWritePolicy.class));
    var failure = assertThrows(GatewayException.class, () -> shopify.invokeCsOrderWriteback(
        op, registry.validate(op, params), TestWritePolicy.CS_LIVE_REFUND_SYSTEM));
    assertEquals("not_configured", failure.type);
    verify(credentials, never()).required(eq("SHOPIFY_ACCESS_TOKEN"), anyString());
    verifyNoInteractions(http);
  }

  @ParameterizedTest
  @CsvSource({
      "54.48, shopify_store_credit, SUCCESS, 54.48, true",
      "93.97, shopify_store_credit, SUCCESS, 93.97, true",
      "54.48, shopify_store_credit, PENDING, 54.48, true",
      "54.48, shopify_store_credit, PENDING, 54.47, false",
      "54.48, shopify_store_credit, FAILURE, 54.48, false",
      "54.48, shopify_payments, SUCCESS, 54.48, false",
      "54.48, shopify_store_credit, SUCCESS, 54.47, false"
  })
  void dedicatedOrderCreditSendsOnlyTheCreditMethodAndConfirmsTheActualOutcome(
      String amount, String gateway, String status, String observed, boolean confirmed) throws Exception {
    var order = directRefundOrder();
    var receipt = JsonUtils.obj(
        "order", Map.of("id", order.get("id")),
        "refund", JsonUtils.obj("id", "gid://shopify/Refund/8", "totalRefundedSet", usd(observed),
            "transactions", Map.of("nodes", List.of(JsonUtils.obj(
                "id", "gid://shopify/OrderTransaction/10", "gateway", gateway,
                "kind", "REFUND", "status", status, "amountSet", usd(observed))))),
        "userErrors", List.of());
    var input = new AtomicReference<Map<String, Object>>();
    var http = liveCreditHttp(order, receipt, input);
    var shopify = adapter(http, mock(TestWritePolicy.class));
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var op = registry.get("shopify.refunds.create");
    var params = registry.validate(op, creditParams(order, amount));
    if (confirmed) {
      var result = JsonUtils.map(shopify.invokeCsOrderWriteback(
          op, params, TestWritePolicy.CS_LIVE_REFUND_SYSTEM));
      assertEquals("store_credit", result.get("refund_target"));
      assertEquals(status, result.get("refund_status"));
      assertEquals("gid://shopify/Refund/8", JsonUtils.at(result, "refund.id"));
    } else {
      assertEquals(502, assertThrows(GatewayException.class, () -> shopify.invokeCsOrderWriteback(
          op, params, TestWritePolicy.CS_LIVE_REFUND_SYSTEM)).status);
    }
    var payload = input.get();
    assertEquals(order.get("id"), payload.get("orderId"));
    assertEquals("USD", JsonUtils.at(payload, "refundMethods.0.storeCreditRefund.amount.currencyCode"));
    assertEquals(amount, JsonUtils.at(payload, "refundMethods.0.storeCreditRefund.amount.amount"));
    assertFalse(payload.containsKey("transactions"));
    assertFalse(payload.containsKey("allowOverRefunding"));
    assertFalse(payload.containsKey("refundLineItems"));
    verify(http, times(4)).object(eq("POST"), anyString(), anyMap(), anyMap());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void dedicatedOrderCreditRejectsMissingCustomerOrAmountAboveRemaining(
      boolean missingCustomer) throws Exception {
    var order = directRefundOrder();
    if (missingCustomer) order.remove("customer");
    order.put("totalRefundedSet", usd("10.00"));
    var input = new AtomicReference<Map<String, Object>>();
    var http = liveCreditHttp(order, Map.of(), input);
    var shopify = adapter(http, mock(TestWritePolicy.class));
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var op = registry.get("shopify.refunds.create");
    var params = registry.validate(op, creditParams(order, missingCustomer ? "54.48" : "90.00"));
    assertEquals(422, assertThrows(GatewayException.class, () -> shopify.invokeCsOrderWriteback(
        op, params, TestWritePolicy.CS_LIVE_REFUND_SYSTEM)).status);
    assertNull(input.get());
    verify(http, times(2)).object(eq("POST"), anyString(), anyMap(), anyMap());
  }

  private static Map<String, Object> creditParams(Map<String, Object> order, String amount) {
    return JsonUtils.obj("store", "fixture.myshopify.com", "order_id", order.get("id"),
        "amount", amount, "currency", "USD", "confirm", true, "refund_target", "store_credit",
        "idempotency_key", "fixture-credit-refund");
  }

  private static UpstreamHttp liveCreditHttp(Map<String, Object> order, Map<String, Object> receipt,
      AtomicReference<Map<String, Object>> input) {
    var http = mock(UpstreamHttp.class);
    when(http.object(eq("POST"), anyString(), anyMap(), anyMap()))
        .thenAnswer(call -> {
          var body = JsonUtils.map(call.getArgument(3));
          var query = JsonUtils.str(body, "query");
          if (query.contains("currentAppInstallation"))
            return JsonUtils.obj("data", JsonUtils.obj(
                "shop", Map.of("myshopifyDomain", "fixture.myshopify.com"),
                "currentAppInstallation", Map.of("accessScopes", List.of(Map.of("handle", "write_orders")))));
          if (query.contains("query RefundPaymentContext")) return Map.of("data", Map.of("order", order));
          assertTrue(query.contains("@idempotent(key: \"fixture-credit-refund\")"));
          input.set(JsonUtils.map(JsonUtils.at(body, "variables.input")));
          return Map.of("data", Map.of("refundCreate", receipt));
        });
    return http;
  }

  @Test
  void adapterExecutesBothOriginalPaymentParentsInEURWithoutOverRefunding() throws Exception {
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var o = order();
    var p = params();
    var quote = ShopifyRefundMethods.buildQuote(o, p);
    p.putAll(
        JsonUtils.obj(
            "amount",
            "100.00",
            "currency",
            "EUR",
            "quote_hash",
            quote.get("quote_hash"),
            "confirm",
            true,
            "idempotency_key",
            "fixture-original"));
    var input = new AtomicReference<Map<String, Object>>();
    var http = mock(UpstreamHttp.class);
    when(http.object(
            eq("POST"),
            contains("fixture.myshopify.com/admin/api/2026-07/graphql.json"),
            anyMap(),
            any()))
        .thenAnswer(
            call -> {
              var body = JsonUtils.map(call.getArgument(3));
              String query = JsonUtils.str(body, "query");
              if (query.contains("query RefundPaymentContext"))
                return JsonUtils.obj("data", JsonUtils.obj("order", o));
              assertTrue(query.contains("@idempotent(key: \"fixture-original\")"));
              input.set(JsonUtils.map(JsonUtils.at(body, "variables.input")));
              return JsonUtils.obj(
                  "data",
                  JsonUtils.obj(
                      "refundCreate",
                      JsonUtils.obj(
                          "refund",
                          JsonUtils.obj("id", "gid://shopify/Refund/8"),
                          "order",
                          Map.of(),
                          "userErrors",
                          List.of())));
            });
    var policy = mock(TestWritePolicy.class);
    var adapter = adapter(http, policy);
    var op = registry.get("shopify.refunds.execute_plan");
    var result = JsonUtils.map(adapter.invoke(op, registry.validate(op, p), "cs"));
    assertEquals(false, result.get("mock"));
    assertEquals("EUR", input.get().get("currency"));
    var txs = JsonUtils.list(input.get().get("transactions"));
    assertEquals(2, txs.size());
    assertEquals("gid://shopify/OrderTransaction/1", JsonUtils.map(txs.getFirst()).get("parentId"));
    assertEquals("70.00", JsonUtils.map(txs.getFirst()).get("amount"));
    assertEquals("shopify_store_credit", JsonUtils.map(txs.get(1)).get("gateway"));
    assertFalse(input.get().containsKey("allowOverRefunding"));
    verify(policy).requireTarget("shopify", "fixture.myshopify.com");
  }

  @Test
  void creditRefundIncludesApprovedShippingAndNoCashTransactions() throws Exception {
    var f =
        fixtures().stream()
            .filter(v -> v.get("name").equals("shipping with tax excluded"))
            .findFirst()
            .orElseThrow();
    var o = copy(f.get("order"));
    var p = copy(f.get("params"));
    p.put("target", "store_credit");
    var q = ShopifyRefundMethods.buildQuote(o, p);
    p.putAll(
        JsonUtils.obj(
            "amount",
            "100.00",
            "currency",
            "EUR",
            "quote_hash",
            q.get("quote_hash"),
            "confirm",
            true,
            "idempotency_key",
            "fixture-credit"));
    var sent = new AtomicReference<Map<String, Object>>();
    var service =
        new ShopifyRefundMethods(
            (document, variables) -> {
              if (document.startsWith("\nquery RefundPaymentContext")
                  || document.contains("query RefundPaymentContext"))
                return JsonUtils.obj("order", o);
              sent.set(JsonUtils.map(variables.get("input")));
              return JsonUtils.obj(
                  "refundCreate",
                  JsonUtils.obj(
                      "refund",
                      JsonUtils.obj("id", "gid://shopify/Refund/8"),
                      "userErrors",
                      List.of()));
            });
    service.execute(p);
    assertEquals(Map.of("amount", "9.00"), sent.get().get("shipping"));
    assertFalse(sent.get().containsKey("transactions"));
    assertEquals(
        "100.00", JsonUtils.at(sent.get(), "refundMethods.0.storeCreditRefund.amount.amount"));
    assertEquals(
        "EUR", JsonUtils.at(sent.get(), "refundMethods.0.storeCreditRefund.amount.currencyCode"));
  }

  @Test
  void changedHashUnsplitBonusAndManualPaymentsNeverReachMutation() throws Exception {
    for (String mode : List.of("changed", "bonus", "manual")) {
      var o = order();
      var p = params();
      if (mode.equals("bonus"))
        p.putAll(JsonUtils.obj("target", "store_credit", "amount", "120.00"));
      if (mode.equals("manual"))
        JsonUtils.map(JsonUtils.at(o, "full.suggestedTransactions.0.parentTransaction"))
            .put("manualPaymentGateway", true);
      var q = ShopifyRefundMethods.buildQuote(o, p);
      p.putAll(
          JsonUtils.obj(
              "amount",
              q.get("amount"),
              "currency",
              "EUR",
              "quote_hash",
              q.get("quote_hash"),
              "confirm",
              true,
              "idempotency_key",
              "fixture-blocked"));
      if (mode.equals("changed")) p.put("quote_hash", "0".repeat(64));
      int[] calls = {0};
      var service =
          new ShopifyRefundMethods(
              (document, variables) -> {
                calls[0]++;
                assertTrue(document.contains("query RefundPaymentContext"));
                return JsonUtils.obj("order", o);
              });
      assertThrows(GatewayException.class, () -> service.execute(p));
      assertEquals(1, calls[0]);
    }
  }

  @Test
  void extraCreditChecksOrderOwnerAndUsesAnIndependentCreditMutation() {
    var p =
        JsonUtils.obj(
            "order_id",
            "gid://shopify/Order/1",
            "customer_id",
            "gid://shopify/Customer/2",
            "currency",
            "EUR",
            "amount",
            "20.00",
            "confirm",
            true);
    var sent = new AtomicReference<Map<String, Object>>();
    var service =
        new ShopifyRefundMethods(
            (document, variables) -> {
              if (document.contains("query CreditOwner"))
                return JsonUtils.obj(
                    "order",
                    JsonUtils.obj(
                        "customer",
                        Map.of("id", p.get("customer_id")),
                        "presentmentCurrencyCode",
                        "EUR"));
              assertTrue(document.contains("storeCreditAccountCredit"));
              assertFalse(document.contains("refundCreate"));
              sent.set(variables);
              return JsonUtils.obj(
                  "storeCreditAccountCredit",
                  JsonUtils.obj(
                      "storeCreditAccountTransaction",
                      JsonUtils.obj(
                          "id",
                          "gid://shopify/StoreCreditAccountCreditTransaction/9",
                          "amount",
                          JsonUtils.obj("amount", "20.0", "currencyCode", "EUR")),
                      "userErrors",
                      List.of()));
            });
    service.credit(p);
    assertEquals("20.00", JsonUtils.at(sent.get(), "input.creditAmount.amount"));
    assertEquals("gid://shopify/Customer/2", sent.get().get("id"));
    var wrong =
        new ShopifyRefundMethods(
            (document, variables) -> {
              assertTrue(document.contains("query CreditOwner"));
              return JsonUtils.obj(
                  "order",
                  JsonUtils.obj(
                      "customer",
                      Map.of("id", "gid://shopify/Customer/3"),
                      "presentmentCurrencyCode",
                      "EUR"));
            });
    assertThrows(GatewayException.class, () -> wrong.credit(p));
  }

  @Test
  void simulationNeverInventsSuccessfulFinancialReceipts() throws Exception {
    var registry = new OperationRegistry(mock(GatewayStore.class));
    for (String key :
        List.of(
            "shopify.refunds.quote",
            "shopify.refunds.execute_plan",
            "shopify.store_credit.credit")) {
      var result = JsonUtils.map(new MockAdapter().invoke(registry.get(key), Map.of(), "cs"));
      assertEquals(false, result.get("ok"));
      assertEquals(true, result.get("mock"));
      assertFalse(result.containsKey("refund"));
    }
  }
}
