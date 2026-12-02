package group.cyt.common.module.adapter.shopify;

import static org.junit.jupiter.api.Assertions.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ShopifyOrderTagsTest {
  private static final String STORE = "fixture.myshopify.com";

  @Test
  void tagSearchIsAReadOperationLimitedToAShopifyStore() {
    var registry = new OperationRegistry(null);
    var operation = registry.get("shopify.orders.tags");
    assertTrue(operation.readOnly());
    assertEquals("订单", registry.validate(operation, Map.of("store", STORE, "tag_query", "订单")).get("tag_query"));
    assertThrows(GatewayException.class, () -> registry.validate(operation, Map.of("store", "untrusted.example")));
  }

  private Map<String, Object> directory(String store, List<?> nodes, boolean more) {
    return JsonUtils.obj("shop", JsonUtils.obj("myshopifyDomain", store,
        "popular", Map.of("nodes", nodes),
        "orderTags", JsonUtils.obj("nodes", nodes, "pageInfo", Map.of("hasNextPage", more))));
  }

  @Test
  void fullPageDoesNotProveAllTagsWereReturned() {
    var small = ShopifyOrderTags.read(STORE, "", (query, args) -> {
      assertTrue(query.contains("orderTags(first: $first, sort: POPULAR)"));
      assertEquals(250, args.get("first"));
      return directory(STORE, List.of("推广订单"), false);
    });
    assertEquals(List.of("推广订单"), small.get("tags"));
    assertEquals(true, small.get("complete"));
    assertEquals(false, ShopifyOrderTags.read(STORE, "",
        (q, a) -> directory(STORE, Collections.nCopies(250, "tag"), false)).get("complete"));
    var wide = directory(STORE, Collections.nCopies(250, "abc"), false);
    JsonUtils.map(wide.get("shop")).put("popular", Map.of("nodes", List.of("复制订单")));
    var combined = ShopifyOrderTags.read(STORE, "", (q, a) -> wide);
    assertEquals(false, combined.get("complete"));
    assertEquals(List.of("复制订单", "abc"), combined.get("tags"));
    assertThrows(GatewayException.class, () -> ShopifyOrderTags.read(STORE, "",
        (q, a) -> directory("elsewhere.myshopify.com", List.of(), false)));
    assertThrows(GatewayException.class, () -> ShopifyOrderTags.read(STORE, "",
        (q, a) -> directory(STORE, List.of(1), false)));
  }

  private Map<String, Object> lookup(boolean all, boolean more, List<?> orders) {
    return JsonUtils.obj("shop", Map.of("myshopifyDomain", STORE),
        "currentAppInstallation", Map.of("accessScopes", List.of(Map.of("handle", all ? "read_all_orders" : "read_orders"))),
        "exact", JsonUtils.obj("nodes", orders, "pageInfo", Map.of("hasNextPage", more)),
        "suggestions", Map.of("nodes", List.of(Map.of("tags", List.of("VIP-B", "ignored")))));
  }

  @Test
  void exactNameCanBeVerifiedFromOrdersAndIsReturnedWithCanonicalSpelling() {
    var hit = ShopifyOrderTags.read(STORE, "vip", (document, args) -> {
      assertEquals("tag:\"vip\"", args.get("exact"));
      assertEquals("tag:vip*", args.get("prefix"));
      return lookup(false, true, List.of(Map.of("tags", List.of("VIP", "other"))));
    });
    assertEquals(List.of("VIP", "VIP-B"), hit.get("tags"));
    assertEquals(true, hit.get("exact_match"));
    assertEquals(false, hit.get("complete"));
  }

  @Test
  void noMatchRequiresFullOrderAccessAndAnExhaustedExactSearch() {
    assertNull(ShopifyOrderTags.read(STORE, "new", (q, a) -> lookup(false, false, List.of())).get("exact_match"));
    assertNull(ShopifyOrderTags.read(STORE, "new", (q, a) -> lookup(true, true, List.of())).get("exact_match"));
    var absent = ShopifyOrderTags.read(STORE, "a\" b*", (q, args) -> {
      assertEquals("tag:\"a\\\" b\\*\"", args.get("exact"));
      assertEquals(false, args.get("usePrefix"));
      return lookup(true, false, List.of());
    });
    assertEquals(false, absent.get("exact_match"));
  }
}
