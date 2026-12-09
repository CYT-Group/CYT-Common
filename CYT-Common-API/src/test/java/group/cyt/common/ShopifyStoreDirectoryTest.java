package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.shopify.ShopifyStoreDirectory;
import group.cyt.common.module.adapter.support.OperationRedisCache;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.grant.service.AuthorizationService;
import group.cyt.common.module.registry.service.OperationRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class ShopifyStoreDirectoryTest {
  private final AuthenticationService auth = mock(AuthenticationService.class);
  private final AuthorizationService grant = mock(AuthorizationService.class);
  private final OperationRegistry operations = mock(OperationRegistry.class);
  private final CredentialService credentials = mock(CredentialService.class);
  private final UpstreamHttp http = mock(UpstreamHttp.class);
  private final OperationRedisCache cache = mock(OperationRedisCache.class);
  private final HttpServletRequest request = mock(HttpServletRequest.class);
  private final ShopifyStoreDirectory directory = new ShopifyStoreDirectory(auth, grant, operations,
      mock(GatewayStore.class), new GatewaySettings(new MockEnvironment()), credentials, http, cache);

  @AfterEach
  void closeDirectory() {
    directory.close();
  }

  @Test
  void reportsOnlyVerifiedShopMetadataAndDistinguishesMissingOrderScope() {
    String managed = "fixture.myshopify.com";
    String missing = "unconfigured.myshopify.com";
    String wrong = "wrong-identity.myshopify.com";
    String noScope = "no-scope.myshopify.com";
    when(auth.system(request)).thenReturn("cs");
    when(credentials.resolve(eq("SHOPIFY_API_VERSION"), anyString())).thenReturn("2026-07");
    when(credentials.resolve("SHOPIFY_STORE", "cs")).thenReturn("");
    when(credentials.raw(anyString())).thenReturn("");
    when(credentials.raw("SHOPIFY_CS_FIXTURE_CLIENT_ID")).thenReturn("fixture-id");
    when(credentials.raw("SHOPIFY_CS_FIXTURE_CLIENT_SECRET")).thenReturn("fixture-secret");
    when(credentials.raw("SHOPIFY_OTHER_ACCESS_TOKEN")).thenReturn("fixture-other-token");
    when(credentials.systemsForStores(eq("SHOPIFY_STORE"), anyCollection()))
        .thenReturn(Map.of(managed, "cs_fixture", wrong, "other", noScope, "other"));
    when(http.form(eq("https://" + managed + "/admin/oauth/access_token"), anyMap(), anyMap()))
        .thenReturn(Map.of("access_token", "fixture-app-token", "expires_in", 86400));
    when(http.object(eq("POST"), contains(managed), eq(Map.of("X-Shopify-Access-Token", "fixture-app-token")), any()))
        .thenReturn(shop(managed, List.of("read_orders", "read_all_orders")));
    when(http.object(eq("POST"), contains(wrong), anyMap(), any()))
        .thenReturn(shop(managed, List.of("read_orders")));
    when(http.object(eq("POST"), contains(noScope), anyMap(), any()))
        .thenReturn(shop(noScope, List.of("read_products")));

    var body = Map.<String, Object>of("stores", List.of(managed, missing, wrong, noScope));
    var result = JsonUtils.map(directory.list(body, request));
    var shops = JsonUtils.list(JsonUtils.map(result.get("data")).get("stores"));
    assertEquals(List.of("authorized", "pending", "unavailable", "pending"), shops.stream()
        .map(shop -> JsonUtils.str(JsonUtils.map(shop), "status")).toList());
    assertEquals(true, JsonUtils.map(shops.getFirst()).get("historical_orders"));
    assertFalse(result.toString().contains("fixture-app-token"));
    assertFalse(result.toString().contains("fixture-secret"));
    directory.list(body, request);
    verify(http, times(1)).form(anyString(), anyMap(), anyMap());
    verify(credentials, times(2)).systemsForStores(eq("SHOPIFY_STORE"), anyCollection());
  }

  @Test
  void rejectsOtherConsumersBeforeReadingUpstream() {
    when(auth.system(request)).thenReturn("portal");
    assertEquals(403, assertThrows(GatewayException.class,
        () -> directory.list(Map.of("stores", List.of()), request)).status);
    verifyNoInteractions(grant, credentials, http, cache);
  }

  @Test
  void aCacheHitSkipsOnlyDisplayFieldsAndRechecksShopifyScopes() {
    String domain = "cached.myshopify.com";
    when(auth.system(request)).thenReturn("cs");
    when(credentials.resolve("SHOPIFY_STORE", "cs")).thenReturn(domain);
    when(credentials.resolve("SHOPIFY_API_VERSION", "cs")).thenReturn("2026-07");
    when(credentials.required("SHOPIFY_ACCESS_TOKEN", "cs")).thenReturn("shop-token");
    var metadata = new AtomicReference<>();
    doAnswer(call -> {
      metadata.set(call.getArgument(4));
      return null;
    }).when(cache).saveFresh(eq(OperationRedisCache.SHOPIFY_STORES), anyString(), eq("cs"),
        anyString(), any(), any());
    when(cache.read(eq(OperationRedisCache.SHOPIFY_STORES), anyString(), eq("cs"), anyString(), any()))
        .thenAnswer(call -> metadata.get());
    when(http.object(eq("POST"), contains(domain), anyMap(), any()))
        .thenAnswer(call -> {
          var body = JsonUtils.map(call.getArgument(3));
          boolean full = JsonUtils.bool(JsonUtils.map(body.get("variables")).get("includeMetadata"));
          return full ? shop(domain, List.of("read_orders", "write_orders"))
              : Map.of("data", Map.of("shop", Map.of("id", "gid://shopify/Shop/1",
                  "myshopifyDomain", domain), "currentAppInstallation",
                  Map.of("accessScopes", List.of(Map.of("handle", "read_products")))));
        });

    var requestBody = Map.<String, Object>of("stores", List.of(domain));
    var first = firstShop(directory.list(requestBody, request));
    assertEquals("authorized", first.get("status"));
    assertEquals(true, first.get("write_orders"));
    assertNotNull(metadata.get());
    var second = firstShop(directory.list(requestBody, request));
    assertEquals("pending", second.get("status"));
    assertEquals(false, second.get("write_orders"));
    assertEquals(first.get("name"), second.get("name"));
    verify(http, times(2)).object(eq("POST"), contains(domain), anyMap(), any());
    verify(grant, times(2)).check(eq("cs"), any());
  }

  private static Map<String, Object> firstShop(Object response) {
    var data = JsonUtils.map(JsonUtils.map(response).get("data"));
    return JsonUtils.map(JsonUtils.list(data.get("stores")).getFirst());
  }

  private Map<String, Object> shop(String domain, List<String> scopes) {
    return Map.of("data", Map.of("shop", Map.of("id", "gid://shopify/Shop/1",
        "myshopifyDomain", domain, "name", "Fixture"), "currentAppInstallation",
        Map.of("accessScopes", scopes.stream().map(scope -> Map.of("handle", scope)).toList())));
  }
}
