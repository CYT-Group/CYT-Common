package group.cyt.common.module.adapter.shopify;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.support.OperationRedisCache;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.grant.service.AuthorizationService;
import group.cyt.common.module.registry.service.OperationRegistry;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.web.bind.annotation.*;

/** Read-only directory for the CS consumer, covered by its existing order-read grant. */
@RestController
public class ShopifyStoreDirectory {
  private static final int MAX_STORES = 250;
  private static final Duration METADATA_TTL = Duration.ofMinutes(10);
  private static final String OPERATION = OperationRedisCache.SHOPIFY_STORES;
  private static final String QUERY = """
      query CSShopifyStore($includeMetadata: Boolean!) {
        shop {
          id
          myshopifyDomain
          plan { publicDisplayName shopifyPlus }
          name @include(if: $includeMetadata)
          currencyCode @include(if: $includeMetadata)
          ianaTimezone @include(if: $includeMetadata)
        }
        currentAppInstallation { accessScopes { handle } }
      }
      """;
  private final AuthenticationService authentication;
  private final AuthorizationService authorization;
  private final OperationRegistry operations;
  private final GatewayStore store;
  private final GatewaySettings settings;
  private final CredentialService credentials;
  private final UpstreamHttp http;
  private final OperationRedisCache cache;
  private final ExecutorService checks = Executors.newFixedThreadPool(16,
      Thread.ofPlatform().daemon(true).name("shopify-store-check-", 0).factory());

  private record ShopMetadata(String id, String name, String currency, String timezone) {}

  public ShopifyStoreDirectory(AuthenticationService authentication, AuthorizationService authorization,
      OperationRegistry operations, GatewayStore store, GatewaySettings settings,
      CredentialService credentials, UpstreamHttp http, OperationRedisCache cache) {
    this.authentication = authentication;
    this.authorization = authorization;
    this.operations = operations;
    this.store = store;
    this.settings = settings;
    this.credentials = credentials;
    this.http = http;
    this.cache = cache;
  }

  @PostMapping("/integrations/shopify/stores/list")
  public Object list(@RequestBody Map<String, Object> body, HttpServletRequest request) {
    String consumer = authentication.system(request);
    if (!consumer.equals("cs")) throw GatewayException.forbidden("此店铺目录仅供客服系统核对");
    authorization.check(consumer, operations.get("shopify.orders.list"));
    Object domains = body.get("stores");
    if (!Set.of("stores").containsAll(body.keySet()) || !(domains instanceof List<?> requested)
        || requested.size() > MAX_STORES) throw GatewayException.invalid("店铺清单格式无效");
    var candidates = new LinkedHashSet<String>();
    for (Object item : requested) {
      if (!(item instanceof String text) || ShopifyStoreAccess.domain(text).isEmpty())
        throw GatewayException.invalid("店铺必须为有效的 myshopify.com 域名");
      candidates.add(ShopifyStoreAccess.domain(text));
    }
    var names = new TreeSet<>(System.getenv().keySet());
    boolean dedicated = credentials.requiresDedicated("shopify", consumer);
    if (!dedicated && credentials.writable())
      for (var row : store.rows("SELECT name FROM gateway_secret WHERE env=? AND name LIKE ?",
          settings.current(), "SHOPIFY%STORE")) names.add(JsonUtils.str(row, "name"));
    for (String name : names) {
      if (dedicated || !name.matches("SHOPIFY_CS_[A-Z0-9_]+_STORE")) continue;
      String domain = ShopifyStoreAccess.domain(credentials.raw(name));
      if (!domain.isEmpty()) candidates.add(domain);
    }
    if (candidates.size() > MAX_STORES) throw GatewayException.invalid("单次最多核对 250 家店铺");
    String defaultShop = ShopifyStoreAccess.domain(credentials.resolve("SHOPIFY_STORE", consumer));
    var scopedStores = dedicated ? Map.<String, String>of() : credentials.systemsForStores(
        "SHOPIFY_STORE", candidates.stream().filter(domain -> !domain.equals(defaultShop)).toList());
    List<Map<String, Object>> items = new ArrayList<>();
    try {
      var tasks = candidates.stream().<Callable<Map<String, Object>>>map(domain -> {
        boolean own = domain.equals(defaultShop);
        String scope = own ? consumer : scopedStores.get(domain);
        return () -> describe(domain, scope, consumer, own);
      }).toList();
      var results = checks.invokeAll(tasks, 50, TimeUnit.SECONDS);
      int index = 0;
      for (String domain : candidates) {
        var result = results.get(index++);
        if (result.isCancelled()) items.add(status(domain, "unavailable"));
        else items.add(result.get());
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new GatewayException(503, "interrupted", "店铺核对被中断", true);
    } catch (ExecutionException e) {
      throw new GatewayException(502, "directory_unavailable", "店铺核对暂不可用", true);
    }
    return JsonUtils.obj("ok", true, "meta", JsonUtils.obj("mock", false), "data",
        JsonUtils.obj("stores", items, "mock", false));
  }

  @PreDestroy
  public void close() {
    checks.shutdownNow();
  }

  private Map<String, Object> describe(
      String domain, String scope, String consumer, boolean own) {
    try {
      if (scope == null) return status(domain, "pending");
      String version = credentials.resolve("SHOPIFY_API_VERSION", scope);
      if (version.isBlank()) version = "2026-07";
      if (!version.matches("[0-9]{4}-[0-9]{2}")) return status(domain, "unavailable");
      String token = ShopifyStoreAccess.token(credentials, http, scope, domain, !own);
      String env = settings.current();
      String cacheKey = JsonUtils.sha(JsonUtils.write(List.of(domain, scope, version, JsonUtils.sha(token))));
      var metadata = cache.read(OPERATION, env, consumer, cacheKey, ShopMetadata.class);
      var data = query(domain, version, token, metadata == null);
      var shop = verifiedShop(data, domain);
      if (shop.isEmpty()) return status(domain, "unavailable");
      if (metadata != null && !JsonUtils.str(shop, "id").equals(metadata.id())) {
        metadata = null;
        data = query(domain, version, token, true);
        shop = verifiedShop(data, domain);
        if (shop.isEmpty()) return status(domain, "unavailable");
      }
      var installation = JsonUtils.map(data.get("currentAppInstallation"));
      if (!(installation.get("accessScopes") instanceof List<?> scopes))
        return status(domain, "unavailable");
      var handles = scopes.stream().map(scopeItem -> JsonUtils.str(JsonUtils.map(scopeItem), "handle")).toList();
      boolean authorized = handles.contains("read_orders") || handles.contains("write_orders");
      if (metadata == null) {
        metadata = new ShopMetadata(JsonUtils.str(shop, "id"), JsonUtils.str(shop, "name"),
            JsonUtils.str(shop, "currencyCode"), JsonUtils.str(shop, "ianaTimezone"));
        if (authorized) cache.saveFresh(OPERATION, env, consumer, cacheKey, metadata, Instant.now().plus(METADATA_TTL));
      }
      var result = status(domain, authorized ? "authorized" : "pending");
      result.put("shop_id", metadata.id());
      result.put("name", metadata.name());
      result.put("currency", metadata.currency());
      result.put("timezone", metadata.timezone());
      // 套餐和授权按本轮查询返回，不能从历史缓存推断是否可以停发客户通知。
      var plan = JsonUtils.map(shop.get("plan"));
      if (authorized && plan.get("shopifyPlus") instanceof Boolean plus
          && plan.get("publicDisplayName") instanceof String label && !label.isBlank()) {
        result.put("plan_name", label);
        result.put("shopify_plus", plus);
      }
      result.put("write_merchant_managed_fulfillment_orders",
          handles.contains("write_merchant_managed_fulfillment_orders"));
      result.put("write_third_party_fulfillment_orders",
          handles.contains("write_third_party_fulfillment_orders"));
      result.put("write_assigned_fulfillment_orders", handles.contains("write_assigned_fulfillment_orders"));
      result.put("historical_orders", handles.contains("read_all_orders"));
      result.put("read_locations", handles.contains("read_locations") || handles.contains("write_locations"));
      result.put("write_orders", ShopifyStoreAccess.hasOrderWriteScope(installation));
      result.put("read_draft_orders", handles.contains("read_draft_orders") || handles.contains("write_draft_orders"));
      result.put("write_draft_orders", handles.contains("write_draft_orders"));
      return result;
    } catch (GatewayException e) {
      boolean missing = e.status == 401 || e.status == 403 || e.type.equals("not_configured")
          || "UPSTREAM_HTTP_401".equals(e.code) || "UPSTREAM_HTTP_403".equals(e.code);
      return status(domain, missing ? "pending" : "unavailable");
    }
  }

  private Map<String, Object> query(String domain, String version, String token, boolean includeMetadata) {
    var response = http.object("POST", "https://" + domain + "/admin/api/" + version + "/graphql.json",
        Map.of("X-Shopify-Access-Token", token), JsonUtils.obj("query", QUERY,
            "variables", Map.of("includeMetadata", includeMetadata)));
    // 旧版本可能不提供套餐字段。保留既有核验，套餐缺失时交由 CS 展示为未知。
    if (JsonUtils.list(response.get("errors")).stream()
        .map(error -> JsonUtils.str(JsonUtils.map(error), "message"))
        .anyMatch(message -> message.contains("publicDisplayName") || message.contains("shopifyPlus")
            || message.contains("ShopPlan") || message.contains("plan field"))) {
      String original = QUERY.replace("plan { publicDisplayName shopifyPlus }", "");
      response = http.object("POST", "https://" + domain + "/admin/api/" + version + "/graphql.json",
          Map.of("X-Shopify-Access-Token", token), JsonUtils.obj("query", original,
              "variables", Map.of("includeMetadata", includeMetadata)));
    }
    return JsonUtils.list(response.get("errors")).isEmpty() ? JsonUtils.map(response.get("data")) : Map.of();
  }

  private static Map<String, Object> verifiedShop(Map<String, Object> data, String domain) {
    var shop = JsonUtils.map(data.get("shop"));
    return domain.equals(ShopifyStoreAccess.domain(JsonUtils.str(shop, "myshopifyDomain")))
        && JsonUtils.str(shop, "id").matches("gid://shopify/Shop/[0-9]+") ? shop : Map.of();
  }

  private static Map<String, Object> status(String domain, String status) {
    return JsonUtils.obj("domain", domain, "status", status);
  }
}
