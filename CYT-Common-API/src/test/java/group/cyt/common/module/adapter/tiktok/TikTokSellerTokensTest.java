package group.cyt.common.module.adapter.tiktok;

import static group.cyt.common.core.util.JsonUtils.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.http.UpstreamHttp.ResponseData;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.time.Instant;
import java.util.*;
import java.util.zip.CRC32C;
import okhttp3.HttpUrl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TikTokSellerTokensTest {
  private static final String ACCOUNT = "epomaker-usa";
  private static final String SYSTEM = "cs";
  private static final String PATH =
      "/v1/projects/test-proj/secrets/CYT_CS_TIKTOK_EPOMAKER_USA_OAUTH";
  private final long now = Instant.now().getEpochSecond();
  private final CredentialService credentials = mock(CredentialService.class);
  private final UpstreamHttp http = mock(UpstreamHttp.class);
  private final TikTokGrantStore store = new TikTokGrantStore(http, "test-proj");
  private final TikTokSellerTokens tokens =
      new TikTokSellerTokens(
          credentials, Set.of(ACCOUNT), store, new TikTokSellerOAuth(http), SYSTEM);
  private final List<Map<String, Object>> versions = new ArrayList<>();
  private final Map<String, Object> first =
      obj(
          "account",
          ACCOUNT,
          "app_key",
          "app",
          "shop_cipher",
          "cipher",
          "shop_id",
          "123",
          "status",
          "verified",
          "access_token",
          "expired",
          "refresh_token",
          "old",
          "access_token_expire_in",
          now - 30,
          "refresh_token_expire_in",
          now + 500000);
  private Map<String, Object> labels = obj("purpose", "oauth");
  private int etag = 1, rotations, verifications, providerCode, checkStatus = 200, calls;
  private boolean permission = true, wrongShop, racing, lag;
  private int identityFailures, readFailures, reads, readError = 503;

  private static ResponseData response(int status, Map<String, Object> data) {
    return new ResponseData(status, Map.of(), write(data).getBytes(UTF_8));
  }

  TikTokSellerTokensTest() {
    versions.add(first);
    when(credentials.required("TIKTOK_EPOMAKER_USA_APP_KEY", SYSTEM)).thenReturn("app");
    when(credentials.required("TIKTOK_EPOMAKER_USA_APP_SECRET", SYSTEM)).thenReturn("secret");
    when(credentials.required("TIKTOK_EPOMAKER_USA_SHOP_CIPHER", SYSTEM)).thenReturn("cipher");
    when(credentials.raw("TIKTOK_COMMERCE_ACCOUNTS")).thenReturn(ACCOUNT);
    when(http.quietExchange(anyString(), anyString(), anyMap(), any(), anyDouble()))
        .thenAnswer(
            call -> {
              String method = call.getArgument(0);
              var url = HttpUrl.get(call.getArgument(1, String.class));
              Map<String, String> headers = call.getArgument(2);
              byte[] raw = call.getArgument(3);
              var body = raw == null ? Map.<String, Object>of() : read(new String(raw, UTF_8));
              switch (url.host()) {
                case "metadata.google.internal":
                  assertEquals("Google", headers.get("Metadata-Flavor"));
                  if (identityFailures-- > 0)
                    throw new GatewayException(502, "upstream_error", "test", true);
                  return response(200, obj("access_token", "identity"));
                case "secretmanager.googleapis.com":
                  assertEquals("Bearer identity", headers.get("Authorization"));
                  if ("GET".equals(method)) {
                    reads++;
                    if (readFailures-- > 0) return response(readError, obj());
                  }
                  return secret(method, url, body);
                case "auth.tiktok-shops.com":
                  rotations++;
                  assertEquals("old", url.queryParameter("refresh_token"));
                  assertEquals("refresh_token", url.queryParameter("grant_type"));
                  return response(
                      200,
                      obj(
                          "code",
                          providerCode,
                          "data",
                          obj(
                              "open_id",
                              "seller",
                              "user_type",
                              "0",
                              "granted_scopes",
                              List.of("orders"),
                              "access_token",
                              "fresh",
                              "refresh_token",
                              "rotated",
                              "access_token_expire_in",
                              now + 604800,
                              "refresh_token_expire_in",
                              now + 3153600000L)));
                case "open-api.tiktokglobalshop.com":
                  if (url.encodedPath().equals("/authorization/202309/shops")) {
                    verifications++;
                    assertEquals("fresh", headers.get("x-tts-access-token"));
                    return response(
                        checkStatus,
                        obj(
                            "code",
                            0,
                            "data",
                            obj(
                                "shops",
                                List.of(
                                    obj("id", wrongShop ? "999" : "123", "cipher", "cipher")))));
                  }
                  calls++;
                  return response(401, obj("code", 105002, "message", "private"));
                default:
                  throw new AssertionError("Unexpected host");
              }
            });
  }

  private ResponseData secret(String method, HttpUrl url, Map<String, Object> body) {
    String path = url.encodedPath();
    assertTrue(path.startsWith(PATH));
    if (path.endsWith(":testIamPermissions")) return response(200, permission ? body : obj());
    if (path.endsWith(":access")) {
      var version = path.substring(path.lastIndexOf('/') + 1, path.indexOf(':'));
      int n = version.equals("latest") ? (lag ? 1 : versions.size()) : Integer.parseInt(version);
      byte[] bytes = write(versions.get(n - 1)).getBytes(UTF_8);
      var crc = new CRC32C();
      crc.update(bytes);
      return response(
          200,
          obj(
              "name",
              PATH + "/versions/" + n,
              "payload",
              obj(
                  "data",
                  Base64.getEncoder().encodeToString(bytes),
                  "dataCrc32c",
                  String.valueOf(crc.getValue()))));
    }
    if (path.endsWith(":addVersion")) {
      assertTrue(labels.containsKey("cs-refresh-owner"));
      versions.add(
          read(
              new String(
                  Base64.getDecoder().decode(str(map(body.get("payload")), "data")), UTF_8)));
      return response(200, obj("name", PATH + "/versions/" + versions.size()));
    }
    assertEquals(PATH, path);
    if (method.equals("PATCH")) {
      assertEquals("labels", url.queryParameter("updateMask"));
      assertEquals("v" + etag, body.get("etag"));
      if (racing) return response(409, obj());
      labels = map(body.get("labels"));
      etag++;
    }
    return response(200, obj("name", PATH, "labels", labels, "etag", "v" + etag));
  }

  private String get() {
    return tokens.token(ACCOUNT, SYSTEM, null);
  }

  @Test
  void lostCredentialConnectionsRetryReadOnlyOnce() {
    first.put("access_token_expire_in", now + 3600);
    identityFailures = 1;
    readFailures = 1;
    assertEquals("expired", get());
    assertEquals(2, reads);
    readFailures = 2;
    assertThrows(GatewayException.class, this::get);
    assertEquals(4, reads);
    readFailures = 1;
    readError = 403;
    assertThrows(GatewayException.class, this::get);
    assertEquals(5, reads);
    assertEquals(0, rotations);
    assertEquals(1, versions.size());
  }

  @Test
  void verifiesAndSavesBothTokensBeforeUse() {
    assertEquals("fresh", get());
    assertEquals("fresh", get());
    assertEquals(1, rotations);
    assertEquals(1, verifications);
    assertEquals("refresh_pending_verification", versions.get(1).get("status"));
    assertEquals("rotated", versions.get(2).get("refresh_token"));
    assertEquals("verified", versions.get(2).get("status"));
    assertEquals(obj("purpose", "oauth", "cs-refresh-version", "3"), labels);
  }

  @Test
  void rechecksNumberedGrantWhenLatestIsStale() {
    lag = true;
    assertEquals("fresh", get());
    assertEquals("fresh", get());
    assertEquals(1, rotations);
  }

  @Test
  void verificationOutageDoesNotReplayRotatedToken() {
    checkStatus = 503;
    assertThrows(GatewayException.class, this::get);
    assertEquals("refresh_pending_verification", versions.getLast().get("status"));
    checkStatus = 200;
    assertEquals("fresh", get());
    assertEquals(1, rotations);
    assertEquals(2, verifications);
  }

  @ParameterizedTest
  @ValueSource(strings = {"access_token_expire_in", "refresh_token_expire_in"})
  void maintenanceUsesEitherDeadline(String field) {
    first.put("access_token_expire_in", now + 500000);
    tokens.maintain();
    assertEquals(0, rotations);
    first.put(field, now + 3600);
    assertEquals("expired", get());
    tokens.maintain();
    assertEquals(1, rotations);
  }

  @Test
  void expiredRefreshRequiresNewConsent() {
    first.put("refresh_token_expire_in", now - 1);
    assertThrows(GatewayException.class, this::get);
    assertEquals("reauthorize", versions.getLast().get("status"));
    assertEquals(0, rotations);
  }

  @Test
  void distinguishesTemporaryErrorsFromInvalidGrant() {
    providerCode = 999;
    assertThrows(GatewayException.class, this::get);
    assertEquals(1, versions.size());
    providerCode = 36004001;
    assertThrows(GatewayException.class, this::get);
    assertEquals("reauthorize", versions.getLast().get("status"));
    assertThrows(GatewayException.class, this::get);
    assertEquals(2, rotations);
  }

  @Test
  void refusesWrongShop() {
    wrongShop = true;
    assertThrows(GatewayException.class, this::get);
    assertEquals("reauthorize", versions.getLast().get("status"));
  }

  @Test
  void noRefreshWithoutCorrectBindingPermissionAndLease() {
    first.put("account", "other");
    assertThrows(GatewayException.class, this::get);
    first.put("account", ACCOUNT);
    permission = false;
    assertThrows(GatewayException.class, this::get);
    permission = true;
    racing = true;
    assertThrows(GatewayException.class, this::get);
    racing = false;
    labels.put("cs-refresh-until", String.valueOf(now + 100));
    assertThrows(GatewayException.class, this::get);
    assertEquals(0, rotations);
  }

  @Test
  void retriesOnlyReadsOnRejectedAccessToken() throws Exception {
    first.put("access_token_expire_in", now + 60000);
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var adapter = new TikTokAdapter(credentials, http, tokens);
    var send = registry.get("tiktok.messages.send");
    var message =
        obj("account", ACCOUNT, "conversation_id", "123", "content", "reply", "confirm", true);
    assertThrows(
        GatewayException.class,
        () -> adapter.invoke(send, registry.validate(send, message), SYSTEM));
    assertEquals(1, calls);
    assertEquals(0, rotations);
    var orders = registry.get("tiktok.orders.list");
    var query = obj("account", ACCOUNT, "updated_from", 200, "updated_until", 400);
    assertThrows(
        GatewayException.class,
        () -> adapter.invoke(orders, registry.validate(orders, query), SYSTEM));
    assertEquals(3, calls);
    assertEquals(1, rotations);
    assertEquals("fresh", tokens.token(ACCOUNT, SYSTEM, "expired"));
    assertEquals(1, rotations);
  }
}
