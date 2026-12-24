package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.shopify.ShopifyAdapter;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.model.OperationDefinition;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/** Synthetic upstream only: stable full line snapshots for the CS order mirror. */
class ShopifyOrderReadContractTest {
  private static final String STORE = "fixture.myshopify.com";
  private static final String ID = "gid://shopify/Order/1";
  private static final String VERSION = "2026-11-17T08:00:00Z";

  private CredentialService credentials() {
    var result = mock(CredentialService.class);
    when(result.resolve(anyString(), anyString()))
        .thenAnswer(a -> a.getArgument(0).equals("SHOPIFY_STORE") ? STORE : "");
    when(result.required(anyString(), anyString()))
        .thenAnswer(a -> a.getArgument(0).equals("SHOPIFY_STORE") ? STORE : "fixture-token");
    return result;
  }

  private ShopifyAdapter adapter(UpstreamHttp http) {
    return new ShopifyAdapter(credentials(), http, mock(TestWritePolicy.class));
  }

  private OperationDefinition operation(String key) {
    return new OperationDefinition("shopify." + key, "shopify", "", "", "", false, false,
        60, 0, "", false, List.of("read"), "", 0, "", null);
  }

  private Map<String, Object> params() {
    return JsonUtils.obj("store", STORE, "order_id", ID, "limit", 100,
        "sort_key", "UPDATED_AT", "reverse", false);
  }

  private Map<String, Object> line(int identifier) {
    return JsonUtils.obj("node", JsonUtils.obj("id", "gid://shopify/LineItem/" + identifier,
        "title", "Synthetic product", "sku", "SKU-" + identifier, "quantity", 1,
        "originalUnitPriceSet", JsonUtils.obj("shopMoney", JsonUtils.obj("amount", "10.00", "currencyCode", "USD")),
        "variant", null));
  }

  private Map<String, Object> order(List<?> edges, boolean more, String cursor) {
    return JsonUtils.obj("id", ID, "updatedAt", VERSION,
        "totalPriceSet", JsonUtils.obj("shopMoney", JsonUtils.obj("amount", "20.00", "currencyCode", "USD")),
        "lineItems", JsonUtils.obj("edges", edges, "pageInfo",
            JsonUtils.obj("hasNextPage", more, "hasPreviousPage", false, "endCursor", cursor)));
  }

  private Map<String, Object> response(Object order) {
    return JsonUtils.obj("data", JsonUtils.obj("order", order));
  }

  private Map<String, Object> get(ShopifyAdapter adapter) {
    return JsonUtils.map(adapter.invoke(operation("orders.get"), params(), "fixture"));
  }

  private Map<String, Object> diagnostic(Map<String, Object> result) {
    return JsonUtils.map(JsonUtils.map(result.get("order")).get("line_snapshot"));
  }

  @Test
  void billingAddressIsAnOptInOnSingleOrderReads() {
    var http = mock(UpstreamHttp.class);
    var source = order(List.of(line(1)), false, null);
    source.put("billingAddress", Map.of("address1", "Unit 3"));
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(response(source));
    var request = params();
    request.put("include_billing_address", true);
    var result = JsonUtils.map(adapter(http).invoke(operation("orders.get"), request, "fixture"));
    assertEquals("Unit 3", JsonUtils.at(result, "order.billingAddress.address1"));
    get(adapter(http));
    var captor = ArgumentCaptor.forClass(Map.class);
    verify(http, times(2)).object(anyString(), anyString(), anyMap(), captor.capture());
    var reads = captor.getAllValues();
    String query = reads.getFirst().get("query").toString();
    assertTrue(query.contains("$withBilling: Boolean! = false"));
    assertTrue(query.contains("billingAddress @include(if: $withBilling)"));
    assertEquals(true, JsonUtils.map(reads.getFirst().get("variables")).get("withBilling"));
    assertFalse(JsonUtils.map(reads.getLast().get("variables")).containsKey("withBilling"));
  }

  @Test
  void invoiceUsesAuthorizedShopTimezoneAndPackageDetailsOnlyForCs() {
    var http = mock(UpstreamHttp.class);
    var source = order(List.of(line(1)), false, null);
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(
        Map.of("data", Map.of("order", source, "shop", Map.of("ianaTimezone", "Asia/Shanghai"))));
    var request = params();
    request.put("include_billing_address", true);
    var cs = adapter(http).invoke(operation("orders.get"), request, "cs");
    var other = adapter(http).invoke(operation("orders.get"), request, "fixture");
    assertEquals("Asia/Shanghai", JsonUtils.at(cs, "timezone"));
    assertNull(JsonUtils.at(other, "timezone"));
    var captor = ArgumentCaptor.forClass(Map.class);
    verify(http, times(2)).object(anyString(), anyString(), anyMap(), captor.capture());
    var reads = captor.getAllValues();
    assertEquals(true, JsonUtils.at(reads.getFirst(), "variables.withInvoice"));
    assertEquals(true, JsonUtils.at(reads.getFirst(), "variables.withInvoiceZone"));
    assertNull(JsonUtils.at(reads.getLast(), "variables.withInvoice"));
    assertNull(JsonUtils.at(reads.getLast(), "variables.withInvoiceZone"));
  }

  @Test
  void taxFieldsRequireCsBillingAndPermission() {
    var http = mock(UpstreamHttp.class);
    var denied = JsonUtils.obj("errors", List.of(JsonUtils.obj("path", List.of("order", "localizationExtensions"),
        "extensions", Map.of("code", "ACCESS_DENIED"))));
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(denied,
        response(order(List.of(line(1)), false, null)));
    var request = params();
    request.put("include_billing_address", true);
    adapter(http).invoke(operation("orders.get"), request, "cs");
    var captor = ArgumentCaptor.forClass(Map.class);
    verify(http, times(2)).object(anyString(), anyString(), anyMap(), captor.capture());
    var reads = captor.getAllValues();
    assertTrue(reads.getFirst().get("query").toString().contains("purposes: [TAX, SHIPPING]"));
    assertEquals(true, JsonUtils.at(reads.getFirst(), "variables.withTax"));
    assertEquals(false, JsonUtils.at(reads.getLast(), "variables.withTax"));
    assertEquals(true, JsonUtils.at(reads.getLast(), "variables.withBilling"));
  }

  @Test
  void timelineOnlyReadsOrderEventsWithCursor() {
    var http = mock(UpstreamHttp.class);
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(response(Map.of("id", ID)));
    var request = JsonUtils.obj("store", STORE, "order_id", ID, "events_only", true, "events_after", "cursor");
    var answer = JsonUtils.map(adapter(http).invoke(operation("orders.get"), request, "fixture"));
    var captor = ArgumentCaptor.forClass(Map.class);
    verify(http, only()).object(anyString(), anyString(), anyMap(), captor.capture());
    String query = captor.getValue().get("query").toString();
    assertTrue(query.contains("events(first: 50"));
    assertFalse(query.contains("transactions") || query.contains("mutation"));
    assertTrue(query.contains("BasicEvent { action message author @include(if: $withOperator) }"));
    assertTrue(query.contains("CommentEvent @include(if: $withCommentAuthor) { commentAuthor: author { name } }"));
    assertTrue(query.contains("appTitle @include(if: $withOperator)"));
    assertTrue(query.contains("attributeToApp @include(if: $withOperator)"));
    assertTrue(query.contains("attributeToUser @include(if: $withOperator)"));
    assertTrue(query.contains("shop @include(if: $withTimezone) { ianaTimezone }"));
    assertEquals(Map.of("id", ID, "after", "cursor"), captor.getValue().get("variables"));
    assertEquals(true, answer.get("events_only"));
  }

  @Test
  void activityOnlyReturnsStructuredOperatorOrAppForCs() {
    var http = mock(UpstreamHttp.class);
    var nodes = List.of(
        JsonUtils.obj("action", "note_created", "author", "  周宁  ", "message", "private note", "appTitle", "Admin",
            "attributeToApp", true, "attributeToUser", true),
        JsonUtils.obj("commentAuthor", Map.of("name", "Alex Lee", "email", "private email")),
        JsonUtils.obj("action", "closed", "author", " ", "appTitle", "Shopify Flow"),
        JsonUtils.obj("action", "mail_sent", "author", "Service", "appTitle", "Mailer",
            "attributeToApp", true, "attributeToUser", false),
        JsonUtils.obj("action", "changed", "author", Map.of("name", "private field"), "message", "private message"),
        JsonUtils.obj("action", "updated", "author", "Inventory", "attributeToApp", true, "attributeToUser", false));
    var order = JsonUtils.obj("id", ID, "events", Map.of("nodes", nodes));
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(JsonUtils.obj("data",
        Map.of("order", order, "shop", Map.of("ianaTimezone", "Asia/Shanghai", "name", "private"))));
    var request = JsonUtils.obj("store", STORE, "order_id", ID, "events_only", true);
    var result = adapter(http).invoke(operation("orders.get"), request, "cs");
    assertEquals("Asia/Shanghai", JsonUtils.at(result, "timezone"));
    var events = JsonUtils.list(JsonUtils.at(result, "order.events.nodes"));
    assertEquals("周宁", JsonUtils.at(events, "0.operator"));
    assertNull(JsonUtils.at(events, "0.appTitle"));
    assertEquals("Alex Lee", JsonUtils.at(events, "1.operator"));
    assertEquals("Shopify Flow", JsonUtils.at(events, "2.appTitle"));
    assertEquals("Mailer", JsonUtils.at(events, "3.appTitle"));
    assertNull(JsonUtils.at(events, "3.operator"));
    assertEquals("Inventory", JsonUtils.at(events, "5.appTitle"));
    assertFalse(result.toString().contains("private"));
    var other = adapter(http).invoke(operation("orders.get"), request, "fixture");
    assertNull(JsonUtils.at(other, "timezone"));
    for (Object row : JsonUtils.list(JsonUtils.at(other, "order.events.nodes")))
      assertEquals(Set.of("id", "action", "createdAt"), JsonUtils.map(row).keySet());
  }

  @Test
  void commentAuthorDenialRetriesSamePageWithoutLosingBasicAuthorOrMaskingOrderDenial() {
    var http = mock(UpstreamHttp.class);
    var denied = Map.of("code", "ACCESS_DENIED");
    var staffError = Map.of("extensions", denied, "path", List.of("order", "events", "nodes", 0, "commentAuthor", "name"));
    var orderError = Map.of("extensions", denied, "path", List.of("order"));
    var order = Map.of("id", ID, "events", Map.of("nodes", List.of(Map.of("author", "Alex"))));
    when(http.object(anyString(), anyString(), anyMap(), any()))
        .thenReturn(JsonUtils.obj("errors", List.of(staffError)))
        .thenReturn(response(order))
        .thenReturn(JsonUtils.obj("errors", List.of(staffError, orderError)));
    var request = JsonUtils.obj("store", STORE, "order_id", ID, "events_only", true, "events_after", "cursor");
    var result = adapter(http).invoke(operation("orders.get"), request, "cs");
    assertEquals("Alex", JsonUtils.at(result, "order.events.nodes.0.operator"));
    assertThrows(GatewayException.class, () -> adapter(http).invoke(operation("orders.get"), request, "cs"));
    var captor = ArgumentCaptor.forClass(Map.class);
    verify(http, times(3)).object(anyString(), anyString(), anyMap(), captor.capture());
    var attempts = captor.getAllValues();
    assertEquals(true, JsonUtils.at(attempts.getFirst(), "variables.withCommentAuthor"));
    assertEquals(Map.of("id", ID, "after", "cursor", "withOperator", true, "withCommentAuthor", false, "withTimezone", true),
        attempts.get(1).get("variables"));
  }

  @Test
  void deniedShopTimezoneRetainsEventTimeAndOperatorOnTheSamePage() {
    var http = mock(UpstreamHttp.class);
    var denied = Map.of("extensions", Map.of("code", "ACCESS_DENIED"), "path", List.of("shop", "ianaTimezone"));
    var event = Map.of("id", "e1", "action", "closed", "createdAt", "2026-12-22T10:31:10Z", "author", "Alex");
    when(http.object(anyString(), anyString(), anyMap(), any()))
        .thenReturn(JsonUtils.obj("errors", List.of(denied)))
        .thenReturn(response(Map.of("id", ID, "events", Map.of("nodes", List.of(event)))));
    var request = JsonUtils.obj("store", STORE, "order_id", ID, "events_only", true, "events_after", "cursor");
    var result = adapter(http).invoke(operation("orders.get"), request, "cs");
    assertNull(JsonUtils.at(result, "timezone"));
    assertEquals("Alex", JsonUtils.at(result, "order.events.nodes.0.operator"));
    assertEquals("2026-12-22T10:31:10Z", JsonUtils.at(result, "order.events.nodes.0.createdAt"));
    var captor = ArgumentCaptor.forClass(Map.class);
    verify(http, times(2)).object(anyString(), anyString(), anyMap(), captor.capture());
    assertEquals(Map.of("id", ID, "after", "cursor", "withOperator", true, "withCommentAuthor", true, "withTimezone", false),
        captor.getValue().get("variables"));
  }

  @Test
  void activityUsesOnlyVerifiedFieldLabelsAndDiscardsAllMessageText() {
    var http = mock(UpstreamHttp.class);
    var nodes = new ArrayList<Map<String, Object>>();
    for (var fields : List.of(
        List.of("changed", "Staff updated the email for this order from <b>old@example.org</b> to new@example.org."),
        List.of("edited", "You edited the shipping address of this order."),
        List.of("changed", "Staff changed a field on the order."),
        List.of("mail_sent", "An email was sent for this order."),
        List.of("note_created", "Staff updated the email for this order from private text"),
        List.of("updated", "Staff 更新了此订单的邮箱。"))) {
      nodes.add(JsonUtils.obj("id", "e" + nodes.size(), "createdAt", "2026-12-16T03:13:00Z",
          "action", fields.get(0), "message", fields.get(1)));
    }
    var page = Map.of("hasNextPage", false);
    var order = JsonUtils.obj("id", ID, "events", JsonUtils.obj("nodes", nodes, "pageInfo", page));
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(response(order));
    var request = JsonUtils.obj("store", STORE, "order_id", ID, "events_only", true);
    var answer = JsonUtils.map(adapter(http).invoke(operation("orders.get"), request, "fixture"));
    var result = JsonUtils.list(JsonUtils.at(answer, "order.events.nodes"));
    assertEquals(List.of("email", "address", "changed", "mail_sent", "note_created", "email"),
        result.stream().map(x -> JsonUtils.at(x, "action")).toList());
    for (Object row : result) assertEquals(Set.of("id", "action", "createdAt"), JsonUtils.map(row).keySet());
    assertEquals(page, JsonUtils.at(answer, "order.events.pageInfo"));
    assertFalse(answer.toString().contains("example.org"));
  }

  @Test
  void onlyCsGetsTheTwoAddressesFromAnOrderEmailChange() {
    var http = mock(UpstreamHttp.class);
    String change = "CYT-CS updated the email for this order from "
        + "<a href=\"mailto:private@example.org\">Old+tag@Example.org</a> to <b>new@example.org</b>.";
    var nodes = List.of(
        JsonUtils.obj("action", "changed", "message", change, "appTitle", "CYT-CS"),
        JsonUtils.obj("action", "updated", "message",
            "Staff changed this order's contact email from a@example.org to b@example.org."),
        JsonUtils.obj("action", "edited", "message", "员工将此订单的联系邮箱从 a@example.org 修改为 b@example.org。"),
        JsonUtils.obj("action", "mail_sent", "message", change),
        JsonUtils.obj("action", "note_created", "message", change),
        JsonUtils.obj("action", "updated", "message",
            "Staff updated the email for this order from private text to private@example.org."),
        JsonUtils.obj("action", "changed", "message", change + " private@example.org"),
        JsonUtils.obj("action", "changed", "message", "Changed shipping method from a@example.org to b@example.org."));
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(
        response(JsonUtils.obj("id", ID, "events", Map.of("nodes", nodes))));
    var request = JsonUtils.obj("store", STORE, "order_id", ID, "events_only", true);
    var answer = adapter(http).invoke(operation("orders.get"), request, "cs");
    var events = JsonUtils.list(JsonUtils.at(answer, "order.events.nodes"));
    assertEquals("CYT-CS", JsonUtils.at(events, "0.appTitle"));
    assertEquals(Map.of("before", "Old+tag@Example.org", "after", "new@example.org"),
        JsonUtils.at(events, "0.emailChange"));
    for (var event : events.subList(1, 3)) {
      assertEquals("email", JsonUtils.at(event, "action"));
      assertEquals(Map.of("before", "a@example.org", "after", "b@example.org"), JsonUtils.at(event, "emailChange"));
    }
    for (var event : events.subList(3, events.size())) assertNull(JsonUtils.at(event, "emailChange"));
    assertFalse(answer.toString().contains("private"));
    assertFalse(answer.toString().contains("message"));
    var other = adapter(http).invoke(operation("orders.get"), request, "fixture");
    assertFalse(other.toString().contains("@"));
  }

  @Test
  void originOnlyUsesOneNarrowDocument() {
    var http = mock(UpstreamHttp.class);
    var data = JsonUtils.obj("id", ID, "name", "TEST-1", "fulfillments", List.of());
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(response(data));
    var request = JsonUtils.obj("store", STORE, "order_id", ID, "fulfillment_origin_only", true);
    var answer = JsonUtils.map(adapter(http).invoke(operation("orders.get"), request, "fixture"));
    var captor = ArgumentCaptor.forClass(Map.class);
    verify(http, only()).object(anyString(), anyString(), anyMap(), captor.capture());
    var document = captor.getValue().get("query").toString().replaceAll("\\s+", " ").trim();
    assertEquals("query FulfillmentOrigin($id: ID!) { order(id: $id) { id name "
        + "fulfillments(first: 10) { status location { id name address { countryCode } } "
        + "fulfillmentLineItems(first: 30) { nodes { quantity lineItem { sku } } "
        + "pageInfo { hasNextPage } } } } }", document);
    assertEquals(Map.of("id", ID), captor.getValue().get("variables"));
    assertEquals(data, answer.get("order"));
    assertEquals(STORE, answer.get("store"));
    assertEquals(true, answer.get("fulfillment_origin_only"));
  }

  @Test
  void originOnlyDiscardsPartialDataWhenShopifyDeniesLocation() {
    var http = mock(UpstreamHttp.class);
    var result = response(JsonUtils.obj("id", ID, "name", "TEST-1", "fulfillments", List.of()));
    result.put("errors", List.of(JsonUtils.obj("path", List.of("order", "fulfillments", 0, "location"),
        "extensions", JsonUtils.obj("code", "ACCESS_DENIED"), "message", "untrusted")));
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(result);
    var request = JsonUtils.obj("store", STORE, "order_id", ID, "fulfillment_origin_only", true);
    var answer = JsonUtils.map(adapter(http).invoke(operation("orders.get"), request, "fixture"));
    assertEquals(Map.of("store", STORE, "mock", false, "fulfillment_origin_only", true,
        "origin_unavailable", "location_access"), answer);
    verify(http, only()).object(anyString(), anyString(), anyMap(), any());
  }

  @Test
  void fulfillmentLocationAndShippedSkusAreOptionalOnSingleOrderReads() {
    var http = mock(UpstreamHttp.class);
    var data = order(List.of(line(1)), false, null);
    data.put("fulfillments", List.of(JsonUtils.obj("status", "SUCCESS", "location",
        JsonUtils.obj("name", "Fixture", "address", JsonUtils.obj("countryCode", "CN")))));
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(response(data));
    var adapter = adapter(http);
    get(adapter);
    var request = params();
    request.put("include_fulfillment_origin", true);
    var answer = JsonUtils.map(adapter.invoke(operation("orders.get"), request, "fixture"));
    var captor = ArgumentCaptor.forClass(Map.class);
    verify(http, times(2)).object(anyString(), anyString(), anyMap(), captor.capture());
    assertFalse(JsonUtils.map(captor.getAllValues().getFirst().get("variables")).containsKey("withOrigin"));
    assertEquals(true, JsonUtils.map(captor.getAllValues().getLast().get("variables")).get("withOrigin"));
    String query = captor.getValue().get("query").toString();
    assertTrue(query.contains("location @include(if: $withOrigin)"));
    assertTrue(query.contains("confirmationNumber"));
    assertTrue(query.contains("fulfillmentLineItems(first: 30) @include(if: $withOrigin)"));
    assertEquals(data.get("fulfillments"), JsonUtils.map(answer.get("order")).get("fulfillments"));
  }

  @Test
  void locationDenialRetriesWithoutDetailsAndDiscardsPartialOrder() {
    var http = mock(UpstreamHttp.class);
    var denied = response(Map.of("id", "wrong-order"));
    denied.put("errors", List.of(
        accessDenied("order", "fulfillments", 0, "location", "name"),
        accessDenied("order", "fulfillments", 1, "location", "address")));
    var data = order(List.of(line(1)), false, null);
    data.put("fulfillments", List.of(Map.of("location", Map.of("id", "loc1"),
        "fulfillmentLineItems", Map.of("nodes", List.of(line(1))))));
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(denied, response(data));
    var request = params();
    request.put("include_fulfillment_origin", true);
    var answer = JsonUtils.map(adapter(http).invoke(operation("orders.get"), request, "cs"));
    assertEquals("location_access", answer.get("origin_unavailable"));
    assertEquals(data.get("fulfillments"), JsonUtils.at(answer, "order.fulfillments"));
    assertEquals(true, diagnostic(answer).get("complete"));
    var body = ArgumentCaptor.forClass(Map.class);
    verify(http, times(2)).object(anyString(), anyString(), anyMap(), body.capture());
    assertEquals(Map.of("id", ID, "withOrigin", true), body.getAllValues().getFirst().get("variables"));
    assertEquals(Map.of("id", ID, "withOrigin", true, "withLocationDetails", false),
        body.getValue().get("variables"));
    String document = body.getValue().get("query").toString();
    assertTrue(document.contains("name @include(if: $withLocationDetails)"));
    assertTrue(document.contains("address @include(if: $withLocationDetails)"));
  }

  private Map<String, Object> accessDenied(Object... path) {
    return JsonUtils.obj("path", List.of(path), "extensions", Map.of("code", "ACCESS_DENIED"));
  }

  @Test
  void locationAndPaymentsCanBeDeniedInSuccessiveResponses() {
    var http = mock(UpstreamHttp.class);
    var payment = accessDenied("order", "transactions", 0, "shopifyPaymentsSet");
    var location = accessDenied("order", "fulfillments", 0, "location", "address", "countryCode");
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(
        JsonUtils.obj("errors", List.of(payment)), JsonUtils.obj("errors", List.of(location)),
        response(order(List.of(line(1)), false, null)));
    var request = params();
    request.put("include_fulfillment_origin", true);
    var answer = JsonUtils.map(adapter(http).invoke(operation("orders.get"), request, "cs"));
    assertEquals("location_access", answer.get("origin_unavailable"));
    var body = ArgumentCaptor.forClass(Map.class);
    verify(http, times(3)).object(anyString(), anyString(), anyMap(), body.capture());
    assertEquals(Map.of("id", ID, "withOrigin", true, "withArn", false, "withLocationDetails", false),
        body.getValue().get("variables"));
  }

  @Test
  void originFallbackRejectsMixedUnexpectedOrRepeatedErrors() {
    var location = accessDenied("order", "fulfillments", 0, "location", "name");
    var lines = accessDenied("order", "fulfillments", 0, "fulfillmentLineItems");
    for (var errors : List.of(List.of(location, lines),
        List.of(accessDenied("order", "fulfillments", 0, "location", "id")),
        List.of(JsonUtils.obj("path", location.get("path"), "extensions", Map.of("code", "THROTTLED"))),
        List.of(location))) {
      var http = mock(UpstreamHttp.class);
      when(http.object(anyString(), anyString(), anyMap(), any()))
          .thenReturn(JsonUtils.obj("errors", errors, "data", Map.of("order", Map.of("id", ID))));
      var request = params();
      request.put("include_fulfillment_origin", true);
      assertThrows(GatewayException.class, () -> adapter(http).invoke(operation("orders.get"), request, "cs"));
      verify(http, times(errors.equals(List.of(location)) ? 2 : 1))
          .object(anyString(), anyString(), anyMap(), any());
    }
  }

  @Test
  void tagDeltaUsesNativeMutationsAndPreservesConcurrentTags() {
    var http = mock(UpstreamHttp.class);
    var retained = JsonUtils.obj("id", ID, "tags", List.of("from-another-app"), "updatedAt", VERSION);
    var updated = JsonUtils.obj("id", ID, "tags", List.of("from-another-app", "new"), "updatedAt", VERSION);
    var args = JsonUtils.obj("store", STORE, "order_id", ID, "tags_add", List.of("new"), "tags_remove", List.of("old"));
    when(http.object(anyString(), anyString(), anyMap(), any())).thenAnswer(a -> {
      var body = JsonUtils.map(a.getArgument(3));
      assertTrue(body.get("query").toString().contains("tagsAdd(id:"));
      assertTrue(body.get("query").toString().contains("tagsRemove(id:"));
      assertFalse(body.get("query").toString().contains("orderUpdate("));
      assertEquals(JsonUtils.obj("id", ID, "add", List.of("new"), "remove", List.of("old"), "adding", true,
          "removing", true), body.get("variables"));
      return JsonUtils.obj("data", JsonUtils.obj("tagsRemove", JsonUtils.obj("node", retained, "userErrors", List.of()),
          "tagsAdd", JsonUtils.obj("node", updated, "userErrors", List.of())));
    });
    var result = JsonUtils.map(adapter(http).invoke(operation("orders.update"), args, "fixture"));
    assertEquals(STORE, result.get("store"));
    assertEquals(updated, result.get("order"));
    reset(http);
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(JsonUtils.obj("data",
        JsonUtils.obj("tagsRemove", JsonUtils.obj("userErrors", List.of(JsonUtils.obj("message", "rejected"))),
            "tagsAdd", JsonUtils.obj("node", updated, "userErrors", List.of()))));
    assertThrows(GatewayException.class, () -> adapter(http).invoke(operation("orders.update"), args, "fixture"));
  }

  @Test
  void orderUpdateSendsAndReturnsTheOrderContactEmail() {
    var http = mock(UpstreamHttp.class);
    var email = "new@example.invalid";
    var updatedOrder = JsonUtils.obj("id", ID, "email", email, "updatedAt", VERSION);
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(JsonUtils.obj("data",
        JsonUtils.obj("orderUpdate", JsonUtils.obj("order", updatedOrder, "userErrors", List.of()))));

    var result = JsonUtils.map(adapter(http).invoke(operation("orders.update"),
        JsonUtils.obj("store", STORE, "order_id", ID, "email", email), "fixture"));
    var body = ArgumentCaptor.forClass(Map.class);
    verify(http).object(anyString(), anyString(), anyMap(), body.capture());
    assertEquals(Map.of("id", ID, "email", email), JsonUtils.map(body.getValue().get("variables")).get("input"));
    assertTrue(body.getValue().get("query").toString().contains("email updatedAt"));
    assertEquals(updatedOrder, result.get("order"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"UNFULFILLED", "ON_HOLD"})
  void cancellationChecksSnapshotAndMapsEachRefundMode(String fulfillmentStatus) {
    var cancel = new OperationDefinition("shopify.orders.cancel", "shopify", "", "", "", true, true,
        30, 0, "", false, List.of("write"), "", 0, "", null);
    for (String method : List.of("original", "credit", "later")) {
      var http = mock(UpstreamHttp.class);
      var snapshot = JsonUtils.obj("data", JsonUtils.obj("shop", JsonUtils.obj("myshopifyDomain", STORE),
          "order", JsonUtils.obj("id", ID, "updatedAt", VERSION, "cancelledAt", null,
              "displayFulfillmentStatus", fulfillmentStatus, "displayFinancialStatus", "PAID",
              "fulfillments", List.of(), "customer", JsonUtils.obj("id", "customer-test"),
              "totalReceivedSet", JsonUtils.obj("presentmentMoney", JsonUtils.obj("amount", "25", "currencyCode", "USD")),
              "totalRefundedSet", JsonUtils.obj("presentmentMoney", JsonUtils.obj("amount", "0", "currencyCode", "USD")))));
      var accepted = JsonUtils.obj("data", JsonUtils.obj("orderCancel",
          JsonUtils.obj("job", JsonUtils.obj("id", "gid://shopify/Job/1", "done", false))));
      when(http.object(anyString(), anyString(), anyMap(), any()))
          .thenReturn(snapshot, snapshot, accepted);
      var params = JsonUtils.obj("store", STORE, "order_id", ID, "updated_at", "stale",
          "refund_method", method, "amount", "25.00", "currency", "USD", "reason", "CUSTOMER",
          "restock", false, "notify_customer", true, "staff_note", "fixture");
      assertEquals(false, JsonUtils.map(adapter(http).invoke(cancel, params, "fixture")).get("accepted"));
      verify(http, times(1)).object(anyString(), anyString(), anyMap(), any());

      params.put("updated_at", VERSION);
      assertEquals(true, JsonUtils.map(adapter(http).invoke(cancel, params, "fixture")).get("accepted"));
      var body = ArgumentCaptor.forClass(Map.class);
      verify(http, times(3)).object(anyString(), anyString(), anyMap(), body.capture());
      var variables = JsonUtils.map(body.getAllValues().getLast().get("variables"));
      var refund = JsonUtils.map(variables.get("refundMethod"));
      assertEquals(method.equals("credit") ? Map.of("storeCreditRefund", Map.of())
          : Map.of("originalPaymentMethodsRefund", method.equals("original")), refund);
      assertEquals("CUSTOMER", variables.get("reason"));
      assertEquals("fixture", variables.get("staffNote"));
      assertEquals(false, variables.get("restock"));
      assertEquals(true, variables.get("notifyCustomer"));
    }
  }

  @Test
  void getReturnsAuthorizedStoreAndVerifiedSingleOrEmptyPage() {
    for (List<?> edges : List.of(List.of(line(1)), List.of())) {
      var http = mock(UpstreamHttp.class);
      when(http.object(anyString(), anyString(), anyMap(), any()))
          .thenReturn(response(order(edges, false, "end")));
      var result = get(adapter(http));
      assertEquals(STORE, result.get("store"));
      assertEquals(false, result.get("mock"));
      assertEquals(true, diagnostic(result).get("complete"));
      assertEquals(edges.size(), diagnostic(result).get("count"));
      verify(http, times(1)).object(eq("POST"), contains(STORE), anyMap(), any());
      var body = ArgumentCaptor.forClass(Map.class);
      verify(http).object(anyString(), anyString(), anyMap(), body.capture());
      String document = Objects.toString(body.getValue().get("query"));
      for (String field : List.of("updatedAt", "originalUnitPriceSet", "variant", "id title quantity sku",
          "hasNextPage", "hasPreviousPage", "endCursor", "shippingAddress", "transactions", "totalRefundedSet",
          "totalTaxSet", "totalDiscountsSet", "discountCodes", "paymentDetails", "parentTransaction",
          "acquirerReferenceNumber", "presentmentMoney", "transactionsCount"))
        assertTrue(document.contains(field), field);
      assertFalse(document.contains("mutation"));
    }
  }

  @Test
  void orderWithoutPaymentsAccessCanStillReturnItsRefundAndTax() {
    var http = mock(UpstreamHttp.class);
    var denied = JsonUtils.obj("errors", List.of(JsonUtils.obj(
        "path", List.of("order", "transactions", 0, "shopifyPaymentsSet"),
        "extensions", JsonUtils.obj("code", "ACCESS_DENIED"))));
    when(http.object(anyString(), anyString(), anyMap(), any()))
        .thenReturn(denied, response(order(List.of(line(1)), false, "end")));
    assertEquals(true, diagnostic(get(adapter(http))).get("complete"));
    var body = ArgumentCaptor.forClass(Map.class);
    verify(http, times(2)).object(anyString(), anyString(), anyMap(), body.capture());
    assertEquals(false, JsonUtils.at(body.getValue(), "variables.withArn"));
  }

  @Test
  void cardSearchOnlyReturnsLastFourForCsOnRegularAndHistoryPages() {
    var http = mock(UpstreamHttp.class);
    var item = order(List.of(line(1)), false, null);
    item.put("transactions", List.of(
        JsonUtils.obj("id", "tx1", "kind", "SALE", "paymentDetails", Map.of("number", "•••• 0042 ")),
        JsonUtils.obj("id", "tx2", "paymentDetails", null)));
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(JsonUtils.obj("data",
        JsonUtils.obj("orders", JsonUtils.obj("edges", List.of(JsonUtils.obj("node", item)),
            "pageInfo", Map.of("hasNextPage", false)))));
    var gateway = adapter(http);
    var request = params();
    request.put("card_last4", "include");
    var operation = operation("orders.list");
    assertThrows(GatewayException.class, () -> gateway.invoke(operation, request, "fixture"));
    var regular = JsonUtils.map(gateway.invoke(operation, request, "cs"));
    assertEquals("0042", JsonUtils.at(regular, "items.0.transactions.0.card_last4"));
    assertEquals("SALE", JsonUtils.at(regular, "items.0.transactions.0.kind"));
    assertFalse(JsonUtils.write(regular).contains("paymentDetails"));
    request.put("card_last4", "only");
    var history = JsonUtils.map(gateway.invoke(operation, request, "cs"));
    assertEquals("only", history.get("card_last4"));
    assertEquals(List.of(Map.of("id", ID, "transactions", List.of(
        Map.of("id", "tx1", "card_last4", "0042"), Map.of("id", "tx2")))), history.get("items"));
    var body = ArgumentCaptor.forClass(Map.class);
    verify(http, times(2)).object(anyString(), anyString(), anyMap(), body.capture());
    assertEquals(true, JsonUtils.at(body.getAllValues().getFirst(), "variables.withCardLast4"));
    var query = body.getValue().get("query").toString();
    assertTrue(query.contains("CardPaymentDetails"));
    assertFalse(query.contains("customer") || query.contains("lineItems"));
  }

  @Test
  void onlyCardAccessErrorsPermitAnOrderRetryWithoutPaymentDetails() {
    var http = mock(UpstreamHttp.class);
    var gateway = adapter(http);
    var request = params();
    request.put("card_last4", "include");
    var denied = Map.of("path", List.of("orders", "transactions", 0, "paymentDetails"),
        "extensions", Map.of("code", "ACCESS_DENIED"));
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(
        JsonUtils.obj("errors", List.of(denied)),
        JsonUtils.obj("errors", List.of(denied, Map.of("path", List.of("orders", "lineItems")))));
    var operation = operation("orders.list");
    assertEquals(403, assertThrows(GatewayException.class, () -> gateway.invoke(operation, request, "cs")).status);
    assertEquals(502, assertThrows(GatewayException.class, () -> gateway.invoke(operation, request, "cs")).status);
  }

  @Test
  void confirmationsOnlyKeepsPaginationAndDoesNotLoadCustomerOrLineData() {
    var http = mock(UpstreamHttp.class);
    var page = JsonUtils.obj("hasNextPage", true, "endCursor", "next");
    var item = JsonUtils.obj("id", ID, "confirmationNumber", "U48FM07XQ");
    when(http.object(anyString(), anyString(), anyMap(), any()))
        .thenReturn(JsonUtils.obj("data", JsonUtils.obj("orders", JsonUtils.obj("edges",
            List.of(JsonUtils.obj("node", item)), "pageInfo", page))));
    var request = JsonUtils.obj("store", STORE, "confirmations_only", true, "after", "previous",
        "limit", 250, "sort_key", "ID", "reverse", true);
    var result = JsonUtils.map(adapter(http).invoke(operation("orders.list"), request, "fixture"));
    assertEquals(true, result.get("confirmations_only"));
    assertEquals(page, result.get("page_info"));
    assertEquals(STORE, result.get("store"));
    assertEquals(List.of(item), result.get("items"));
    var body = ArgumentCaptor.forClass(Map.class);
    verify(http).object(eq("POST"), contains(STORE), anyMap(), body.capture());
    String document = body.getValue().get("query").toString();
    assertTrue(document.contains("id confirmationNumber"));
    assertFalse(document.contains("customer") || document.contains("lineItems") || document.contains("transactions"));
    assertEquals("previous", JsonUtils.at(body.getValue(), "variables.after"));
  }

  @Test
  void listCollectsNestedPagesWithoutReplacingOuterPagination() {
    var http = mock(UpstreamHttp.class);
    var outer = JsonUtils.obj("hasNextPage", true, "endCursor", "outer-cursor");
    when(http.object(anyString(), anyString(), anyMap(), any()))
        .thenReturn(JsonUtils.obj("data", JsonUtils.obj("orders", JsonUtils.obj("edges",
            List.of(JsonUtils.obj("node", order(List.of(line(1)), true, "line-1"))), "pageInfo", outer))))
        .thenReturn(response(order(List.of(line(2)), false, "line-2")));
    var result = JsonUtils.map(adapter(http).invoke(operation("orders.list"), params(), "fixture"));
    assertEquals(outer, result.get("page_info"));
    assertEquals(STORE, result.get("store"));
    var item = JsonUtils.map(JsonUtils.list(result.get("items")).getFirst());
    assertEquals(2, JsonUtils.map(item.get("line_snapshot")).get("count"));
    assertEquals(false, JsonUtils.at(item, "lineItems.pageInfo.hasNextPage"));
    assertEquals(false, JsonUtils.at(item, "lineItems.pageInfo.hasPreviousPage"));
    var body = ArgumentCaptor.forClass(Map.class);
    verify(http, times(2)).object(eq("POST"), contains(STORE), anyMap(), body.capture());
    assertEquals(JsonUtils.obj("id", ID, "after", "line-1"), body.getAllValues().get(1).get("variables"));
    assertTrue(body.getAllValues().getFirst().get("query").toString().contains("confirmationNumber"));
    for (Map request : body.getAllValues()) {
      String document = Objects.toString(request.get("query"));
      assertTrue(document.contains("id title quantity sku"));
      assertTrue(document.contains("hasPreviousPage"));
      assertFalse(document.contains("mutation"));
    }
  }

  @Test
  void changedOrderOrVersionCannotClaimACompleteSnapshot() {
    for (String field : List.of("id", "updatedAt")) {
      var http = mock(UpstreamHttp.class);
      var changed = order(List.of(line(2)), false, "line-2");
      changed.put(field, field.equals("id") ? "gid://shopify/Order/2" : "2026-11-17T08:00:01Z");
      when(http.object(anyString(), anyString(), anyMap(), any()))
          .thenReturn(response(order(List.of(line(1)), true, "line-1")))
          .thenReturn(response(changed));
      var result = get(adapter(http));
      assertEquals(false, diagnostic(result).get("complete"));
      assertEquals(1, JsonUtils.list(JsonUtils.at(result, "order.lineItems.edges")).size());
    }
  }

  @Test
  void missingPaginationFieldsAndDuplicateIdsRemainExplicitlyIncomplete() {
    var invalid = new ArrayList<Map<String, Object>>();
    var missingPage = order(List.of(line(1)), false, "end");
    JsonUtils.map(missingPage.get("lineItems")).remove("pageInfo");
    invalid.add(missingPage);
    invalid.add(order(List.of(line(1), line(1)), false, "end"));
    var missingId = order(List.of(line(1)), false, "end");
    JsonUtils.map(JsonUtils.map(JsonUtils.list(JsonUtils.at(missingId, "lineItems.edges")).getFirst()).get("node")).remove("id");
    invalid.add(missingId);
    var missingVersion = order(List.of(line(1)), false, "end");
    missingVersion.remove("updatedAt");
    invalid.add(missingVersion);
    for (var item : invalid) {
      var http = mock(UpstreamHttp.class);
      when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(response(item));
      assertEquals(false, diagnostic(get(adapter(http))).get("complete"));
    }
  }

  @Test
  void repeatedCursorsAndPageBudgetCannotBecomeFalseCompletion() {
    var http = mock(UpstreamHttp.class);
    when(http.object(anyString(), anyString(), anyMap(), any()))
        .thenReturn(response(order(List.of(line(1)), true, "same")))
        .thenReturn(response(order(List.of(line(2)), true, "same")));
    var result = get(adapter(http));
    assertEquals("line_cursor_missing_or_repeated", diagnostic(result).get("reason"));
    verify(http, times(2)).object(anyString(), anyString(), anyMap(), any());

    var cappedHttp = mock(UpstreamHttp.class);
    var count = new AtomicInteger();
    when(cappedHttp.object(anyString(), anyString(), anyMap(), any())).thenAnswer(a -> {
      int page = count.incrementAndGet();
      return response(order(List.of(line(page)), true, "page-" + page));
    });
    assertEquals("line_pagination_limit", diagnostic(get(adapter(cappedHttp))).get("reason"));
    assertEquals(21, count.get());
  }

  @Test
  void wrongStoreOrOrderIsRejectedAndTransportErrorsPropagate() {
    var http = mock(UpstreamHttp.class);
    var wrong = params();
    wrong.put("store", "unauthorized.myshopify.com");
    assertEquals(403, assertThrows(GatewayException.class,
        () -> adapter(http).invoke(operation("orders.get"), wrong, "fixture")).status);
    verifyNoInteractions(http);
    var otherOrder = order(List.of(line(1)), false, "end");
    otherOrder.put("id", "gid://shopify/Order/2");
    when(http.object(anyString(), anyString(), anyMap(), any())).thenReturn(response(otherOrder));
    assertEquals(502, assertThrows(GatewayException.class, () -> get(adapter(http))).status);
    reset(http);
    when(http.object(anyString(), anyString(), anyMap(), any()))
        .thenReturn(response(order(List.of(line(1)), true, "next")))
        .thenThrow(new IllegalStateException("synthetic transport failure"));
    assertThrows(IllegalStateException.class, () -> get(adapter(http)));
  }
}
