package group.cyt.common.module.adapter.tiktok;

import static group.cyt.common.core.util.JsonUtils.*;
import static group.cyt.common.module.adapter.tiktok.TikTokGrantStore.failure;
import static java.nio.charset.StandardCharsets.UTF_8;

import group.cyt.common.core.http.UpstreamHttp;
import java.time.Instant;
import java.util.*;
import okhttp3.HttpUrl;

/**
 * OAuth GETs carry credentials in the query string. No redirects, automatic retries or raw errors.
 */
final class TikTokSellerOAuth {
  private static final String SHOPS = "/authorization/202309/shops";
  private static final int REFRESH_EXPIRED = 36004001;
  private final UpstreamHttp http;

  TikTokSellerOAuth(UpstreamHttp http) {
    this.http = http;
  }

  private Map<String, Object> fetch(HttpUrl url, Map<String, String> headers, boolean refreshing) {
    UpstreamHttp.ResponseData response;
    Map<String, Object> payload;
    try {
      response = http.quietExchange("GET", url.toString(), headers, null, 5);
      payload = read(new String(response.body(), UTF_8));
    } catch (RuntimeException ignored) {
      throw failure("oauth_transport");
    }
    if (response.status() != 200 || !(payload.get("code") instanceof Integer code))
      throw failure("oauth_response");
    if (refreshing && code == REFRESH_EXPIRED) throw failure("reauthorize");
    if (code != 0) throw failure("provider_" + code);
    return map(payload.get("data"));
  }

  Map<String, Object> rotate(Map<String, Object> previous, String key, String secret) {
    var url =
        HttpUrl.get("https://auth.tiktok-shops.com/api/v2/token/refresh")
            .newBuilder()
            .addQueryParameter("app_key", key)
            .addQueryParameter("app_secret", secret)
            .addQueryParameter("grant_type", "refresh_token")
            .addQueryParameter("refresh_token", str(previous, "refresh_token"))
            .build();
    var data = fetch(url, Map.of(), true);
    if (!"0".equals(str(data, "user_type"))
        || str(data, "open_id").isBlank()
        || str(data, "access_token").isBlank()
        || str(data, "refresh_token").isBlank()
        || !(data.get("granted_scopes") instanceof List<?>)
        || expiry(data, "access_token_expire_in") <= Instant.now().getEpochSecond() + 60
        || expiry(data, "refresh_token_expire_in") <= Instant.now().getEpochSecond() + 60)
      throw failure("oauth_response");
    if (!str(previous, "open_id").isBlank()
        && !equal(str(previous, "open_id"), str(data, "open_id"))) throw failure("seller_mismatch");
    var changed = new LinkedHashMap<>(previous);
    for (String field :
        List.of(
            "open_id",
            "access_token",
            "refresh_token",
            "access_token_expire_in",
            "refresh_token_expire_in",
            "granted_scopes")) changed.put(field, data.get(field));
    changed.put("app_key", key);
    changed.put("status", "refresh_pending_verification");
    return changed;
  }

  static long expiry(Map<String, Object> data, String field) {
    String stamp = str(data, field);
    if (!stamp.matches("[0-9]{1,12}")) throw failure("expiry");
    return Long.parseLong(stamp);
  }

  /**
   * The original CS callback did not always record open_id. Always verify the immutable shop too.
   */
  void verify(Map<String, Object> bundle, String key, String secret) {
    String timestamp = Long.toString(Instant.now().getEpochSecond());
    String signature =
        hmac(secret, secret + SHOPS + "app_key" + key + "timestamp" + timestamp + secret);
    var url =
        HttpUrl.get("https://open-api.tiktokglobalshop.com" + SHOPS)
            .newBuilder()
            .addQueryParameter("app_key", key)
            .addQueryParameter("timestamp", timestamp)
            .addQueryParameter("sign", signature)
            .build();
    var data =
        fetch(
            url,
            Map.of(
                "x-tts-access-token",
                str(bundle, "access_token"),
                "Content-Type",
                "application/json"),
            false);
    if (!(data.get("shops") instanceof List<?> shops)) throw failure("shop_response");
    long count =
        shops.stream()
            .map(item -> map(item))
            .filter(
                shop ->
                    str(bundle, "shop_id").equals(str(shop, "id"))
                        && equal(str(bundle, "shop_cipher"), str(shop, "cipher")))
            .count();
    if (count != 1) throw failure("seller_mismatch");
  }
}
