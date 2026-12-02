package group.cyt.common.module.adapter.shopify;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;

final class ShopifyOrderTags {
  private static final int CATALOG_LIMIT = 250;
  private static final String CATALOG = """
      query StoreOrderTags($first: Int!) {
        shop {
          myshopifyDomain
          popular: orderTags(first: $first, sort: POPULAR) { nodes }
          orderTags(first: $first, sort: ALPHABETICAL) { nodes pageInfo { hasNextPage } }
        }
      }
      """;
  private static final String LOOKUP = """
      query FindStoreOrderTags($exact: String!, $prefix: String!, $usePrefix: Boolean!) {
        shop { myshopifyDomain }
        currentAppInstallation { accessScopes { handle } }
        exact: orders(first: 12, query: $exact) { nodes { tags } pageInfo { hasNextPage } }
        suggestions: orders(first: 20, query: $prefix) @include(if: $usePrefix) { nodes { tags } }
      }
      """;

  private ShopifyOrderTags() {}

  static Map<String, Object> read(String store, String keyword,
      BiFunction<String, Map<String, Object>, Map<String, Object>> query) {
    String term = keyword.strip();
    if (term.isEmpty()) {
      var data = query.apply(CATALOG, Map.of("first", CATALOG_LIMIT));
      var shop = shop(data, store);
      var connection = JsonUtils.map(shop.get("orderTags"));
      var names = strings(connection.get("nodes"));
      var tags = new LinkedHashSet<>(strings(JsonUtils.map(shop.get("popular")).get("nodes")));
      tags.addAll(names);
      // Shopify does not accept an after cursor here. Even a full page can report hasNextPage=false.
      boolean more = morePages(connection);
      return JsonUtils.obj("store", store, "mock", false, "tags", List.copyOf(tags),
          "complete", names.size() < CATALOG_LIMIT && tags.size() == names.size() && !more);
    }

    String literal = term.replace("\\", "\\\\").replace("\"", "\\\"").replace("*", "\\*");
    boolean usePrefix = term.matches("[\\p{L}\\p{N}_-]+");
    var data = query.apply(LOOKUP, Map.of("exact", "tag:\"" + literal + "\"",
        "prefix", usePrefix ? "tag:" + term + "*" : "", "usePrefix", usePrefix));
    shop(data, store);
    var exact = JsonUtils.map(data.get("exact"));
    var tags = new LinkedHashSet<String>();
    collectTags(exact, term, tags);
    if (usePrefix) collectTags(JsonUtils.map(data.get("suggestions")), term, tags);
    boolean found = tags.stream().anyMatch(term::equalsIgnoreCase);
    boolean allOrders = ShopifyStoreAccess.hasScope(JsonUtils.map(data.get("currentAppInstallation")), "read_all_orders");
    boolean exhausted = !morePages(exact);
    Boolean match = found ? Boolean.TRUE : allOrders && exhausted ? Boolean.FALSE : null;
    return JsonUtils.obj("store", store, "mock", false, "tags", List.copyOf(tags),
        "complete", false, "exact_match", match);
  }

  private static Map<String, Object> shop(Map<String, Object> data, String store) {
    var shop = JsonUtils.map(data.get("shop"));
    if (!store.equalsIgnoreCase(JsonUtils.str(shop, "myshopifyDomain"))) throw malformed();
    return shop;
  }

  private static boolean morePages(Map<String, Object> connection) {
    if (JsonUtils.map(connection.get("pageInfo")).get("hasNextPage") instanceof Boolean more) return more;
    throw malformed();
  }

  private static List<String> strings(Object value) {
    if (!(value instanceof List<?> raw) || raw.stream().anyMatch(item -> !(item instanceof String))) throw malformed();
    return raw.stream().map(String.class::cast).toList();
  }

  private static void collectTags(Map<String, Object> orders, String term, LinkedHashSet<String> tags) {
    if (!(orders.get("nodes") instanceof List<?> nodes)) throw malformed();
    String needle = term.toLowerCase(Locale.ROOT);
    for (Object node : nodes) {
      for (String tag : strings(JsonUtils.map(node).get("tags"))) {
        if (tag.toLowerCase(Locale.ROOT).contains(needle)) tags.add(tag);
      }
    }
  }

  private static GatewayException malformed() {
    return new GatewayException(502, "upstream_error", "Shopify 返回的店铺标签数据不完整", false);
  }
}
