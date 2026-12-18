package group.cyt.common.module.adapter.tiktok;

import static group.cyt.common.core.util.JsonUtils.*;
import static group.cyt.common.module.adapter.tiktok.TikTokGrantStore.failure;
import static group.cyt.common.module.adapter.tiktok.TikTokSellerOAuth.expiry;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.module.adapter.tiktok.TikTokGrantStore.Grant;
import group.cyt.common.module.credential.service.CredentialService;
import java.time.*;
import java.util.*;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public final class TikTokSellerTokens {
  private static final Logger LOG = LoggerFactory.getLogger(TikTokSellerTokens.class);
  private static final Duration BEFORE_USE = Duration.ofMinutes(1);
  private static final Duration BEFORE_SCHEDULE = Duration.ofHours(48);
  private final CredentialService credentials;
  private final Set<String> accounts;
  private final TikTokGrantStore store;
  private final TikTokSellerOAuth oauth;
  private final String system;

  @Autowired
  public TikTokSellerTokens(
      CredentialService credentials, GatewaySettings settings, UpstreamHttp http) {
    this(
        credentials,
        Set.copyOf(settings.csv("TIKTOK_CS_OAUTH_ACCOUNTS", "")),
        settings.isSet("TIKTOK_CS_OAUTH_PROJECT")
            ? new TikTokGrantStore(http, settings.get("TIKTOK_CS_OAUTH_PROJECT"))
            : null,
        new TikTokSellerOAuth(http),
        settings.get("TIKTOK_CS_OAUTH_SYSTEM", "cs"));
  }

  TikTokSellerTokens(
      CredentialService credentials,
      Set<String> accounts,
      TikTokGrantStore store,
      TikTokSellerOAuth oauth,
      String system) {
    if (!accounts.isEmpty()
        && (store == null
            || system.isBlank()
            || accounts.stream().anyMatch(name -> !name.matches("[a-z0-9]+(-[a-z0-9]+)*"))))
      throw failure("configuration");
    this.credentials = credentials;
    this.accounts = accounts;
    this.store = store;
    this.oauth = oauth;
    this.system = system;
  }

  boolean manages(String account) {
    return accounts.contains(account);
  }

  String token(String account, String caller, String rejected) {
    return resolve(account, caller, BEFORE_USE, rejected);
  }

  @Scheduled(cron = "0 0 3,15 * * *", zone = "Asia/Shanghai")
  public void maintain() {
    int failed = 0;
    for (String account : accounts) {
      try {
        resolve(account, system, BEFORE_SCHEDULE, null);
      } catch (RuntimeException error) {
        failed++;
        LOG.error(
            "tiktok_token_maintenance account={} outcome=failed code={}", account, safeCode(error));
      }
    }
    if (!accounts.isEmpty())
      LOG.info("tiktok_token_maintenance checked={} failed={}", accounts.size(), failed);
  }

  private static String safeCode(RuntimeException error) {
    return error instanceof GatewayException gateway && gateway.code != null
        ? gateway.code
        : "internal";
  }

  private static boolean needsRefresh(
      Map<String, Object> fields, Duration horizon, String rejected) {
    long deadline = Instant.now().plus(horizon).getEpochSecond();
    return !"verified".equals(fields.get("status"))
        || expiry(fields, "access_token_expire_in") <= deadline
        || expiry(fields, "refresh_token_expire_in") <= deadline
        || (rejected != null && equal(rejected, str(fields, "access_token")));
  }

  private static void check(Map<String, Object> fields, String account, String key, String cipher) {
    if (!account.equals(fields.get("account"))
        || str(fields, "shop_id").isBlank()
        || !equal(str(fields, "shop_cipher"), cipher)
        || !equal(str(fields, "app_key", key), key)) throw failure("binding");
    if ("reauthorize".equals(fields.get("status"))) throw failure("reauthorize");
    if (!Set.of("verified", "refresh_pending_verification").contains(str(fields, "status"))
        || str(fields, "refresh_token").isBlank()
        || str(fields, "access_token").isBlank()) throw failure("unverified");
  }

  private String resolve(String account, String caller, Duration horizon, String rejected) {
    if (!manages(account)) throw failure("account");
    String prefix = "TIKTOK_" + CredentialService.accountKey(account) + "_";
    String key = credentials.required(prefix + "APP_KEY", caller);
    String cipher = credentials.required(prefix + "SHOP_CIPHER", caller);
    try {
      var prior = store.load(account);
      check(prior.fields, account, key, cipher);
      if (!needsRefresh(prior.fields, horizon, rejected)) return str(prior.fields, "access_token");
      return refresh(account, caller, prefix, key, cipher, horizon, rejected);
    } catch (RuntimeException error) {
      LOG.error("tiktok_token account={} outcome=failed code={}", account, safeCode(error));
      if (error instanceof GatewayException gateway && "tiktok_credential".equals(gateway.type))
        throw gateway;
      throw failure("invalid_response");
    }
  }

  private String refresh(
      String account,
      String caller,
      String prefix,
      String key,
      String cipher,
      Duration horizon,
      String rejected) {
    String owner = store.acquire(account);
    String version = null;
    try {
      Grant current = store.locked(account, owner);
      check(current.fields, account, key, cipher);
      if (!needsRefresh(current.fields, horizon, rejected))
        return str(current.fields, "access_token");
      String secret = credentials.required(prefix + "APP_SECRET", caller);
      try {
        long now = Instant.now().getEpochSecond();
        if (expiry(current.fields, "refresh_token_expire_in") <= now) throw failure("reauthorize");
        if ("verified".equals(current.fields.get("status"))
            || expiry(current.fields, "access_token_expire_in") <= now + 60) {
          var rotated = oauth.rotate(current.fields, key, secret);
          // Preserve the rotated refresh token before verifying the shop. Retry verification only
          // after a network outage, never send the old refresh token again.
          version = store.append(account, owner, current, rotated);
          current = new Grant(version, rotated);
        }
        oauth.verify(current.fields, key, secret);
        var ready = new LinkedHashMap<>(current.fields);
        ready.put("status", "verified");
        version = store.append(account, owner, current, ready);
        LOG.info(
            "tiktok_token account={} outcome=refreshed version={} expires={}",
            account,
            version,
            expiry(ready, "access_token_expire_in"));
        return str(ready, "access_token");
      } catch (GatewayException error) {
        if ("TIKTOK_GRANT_REAUTHORIZE".equals(error.code)
            || "TIKTOK_GRANT_SELLER_MISMATCH".equals(error.code)) {
          var invalid = new LinkedHashMap<>(current.fields);
          invalid.put("status", "reauthorize");
          invalid.put("reason", error.code);
          version = store.append(account, owner, current, invalid);
        }
        throw error;
      }
    } finally {
      store.release(account, owner, version);
    }
  }
}
