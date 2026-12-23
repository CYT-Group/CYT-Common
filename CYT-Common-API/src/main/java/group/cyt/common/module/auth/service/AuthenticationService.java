package group.cyt.common.module.auth.service;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.MACVerifier;
import com.nimbusds.jose.jwk.source.RemoteJWKSet;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayCache;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import java.net.MalformedURLException;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 网关身份认证服务。
 *
 * 负责业务调用方的 API Key、Google OIDC ID Token 与本地开发身份校验，以及管理后台的 JWT、Portal 代理签名与登录防爆破认证。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@Service
public class AuthenticationService {
  private static final Logger log = LoggerFactory.getLogger(AuthenticationService.class);
  private static final String API_KEY_ID = AuthenticationService.class.getName() + ".apiKeyId";
  private static final String DEV_IDENTITY = AuthenticationService.class.getName() + ".devIdentity";
  private static final String VERIFIED_SYSTEM =
      AuthenticationService.class.getName() + ".verifiedSystem";
  private static final long DEFAULT_TOUCH_INTERVAL_MS = 60_000L;
  private static final int MAX_TRACKED_KEYS = 2048;
  private static final int MAX_LOGIN_FAILURE_IPS = 2048;
  private static final Set<String> GOOGLE_ISSUERS =
      Set.of("https://accounts.google.com", "accounts.google.com");

  private final GatewaySettings settings;
  private final GatewayStore store;
  private final GatewayCache cache;
  private final long touchIntervalMillis;
  private final Map<String, Deque<Long>> failures = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Long, Long> lastUsedTouchAt = new ConcurrentHashMap<>();
  private final ThreadPoolExecutor touchExecutor =
      new ThreadPoolExecutor(
          1,
          1,
          0L,
          TimeUnit.MILLISECONDS,
          new ArrayBlockingQueue<>(1024),
          Thread.ofPlatform().daemon(true).name("gateway-apikey-touch-", 0).factory(),
          new ThreadPoolExecutor.DiscardPolicy());
  private final RemoteJWKSet<SecurityContext> googleKeys = createGoogleKeys();

  /**
   * 构造认证服务（禁用本地配置缓存，供独立单元测试使用）。
   *
   * @param settings 网关配置
   * @param store JDBC 持久化仓库
   */
  public AuthenticationService(GatewaySettings settings, GatewayStore store) {
    this(settings, store, GatewayCache.disabled());
  }

  /**
   * Spring 注入构造函数，启用短期配置缓存与 API Key 异步节流更新。
   *
   * @param settings 网关配置
   * @param store JDBC 持久化仓库
   * @param cache 网关短期配置缓存
   */
  @Autowired
  public AuthenticationService(GatewaySettings settings, GatewayStore store, GatewayCache cache) {
    this.settings = settings;
    this.store = store;
    this.cache = cache == null ? GatewayCache.disabled() : cache;
    this.touchIntervalMillis = parseTouchInterval(settings.get("GATEWAY_APIKEY_TOUCH_INTERVAL_MS"));
  }

  /**
   * 认证业务调用方身份，返回已启用的系统标识并在请求属性中记录调用凭据上下文。
   *
   * @param request 当前 HTTP 请求
   * @return 已认证且启用中的系统标识
   * @throws GatewayException 凭据缺失、无效或系统已停用时抛出 401/403
   */
  public String system(HttpServletRequest request) {
    request.removeAttribute(API_KEY_ID);
    request.removeAttribute(DEV_IDENTITY);
    request.removeAttribute(VERIFIED_SYSTEM);
    if (settings.dev() && !header(request, "X-System-Id").isBlank()) {
      String system = enabled(header(request, "X-System-Id").trim().toLowerCase(Locale.ROOT));
      request.setAttribute(DEV_IDENTITY, true);
      request.setAttribute(VERIFIED_SYSTEM, system);
      return system;
    }
    String token = bearer(request);
    if (token.startsWith("cyt_") && settings.flag("GATEWAY_APIKEY_ENABLED", true)) {
      return authenticateApiKey(request, token);
    }
    return authenticateGoogleIdToken(request, token);
  }

  /**
   * 读取当前请求上下文中已认证的 API Key 主键。
   *
   * @return API Key 主键文本，非 API Key 调用时返回空串
   */
  public static String authenticatedApiKeyId() {
    if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
      return Objects.toString(attributes.getRequest().getAttribute(API_KEY_ID), "");
    }
    return "";
  }

  /**
   * 判断当前请求是否使用了本地开发免密身份头。
   *
   * @return 使用开发身份时返回 true
   */
  public static boolean usesDevIdentity() {
    return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
        && Boolean.TRUE.equals(attributes.getRequest().getAttribute(DEV_IDENTITY));
  }

  /**
   * 判断当前请求上下文中是否已经校验过该系统的启用状态，避免同一请求重复查库。
   *
   * @param system 系统标识
   * @return 已在当前请求校验通过时返回 true
   */
  public static boolean isVerifiedSystem(String system) {
    return system != null
        && RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
        && system.equals(attributes.getRequest().getAttribute(VERIFIED_SYSTEM));
  }

  /**
   * 校验指定调用方系统已注册且处于启用状态。
   *
   * @param system 系统标识
   * @return 原样返回已校验的系统标识
   * @throws GatewayException 系统未注册或已停用时抛出 403
   */
  public String enabled(String system) {
    Boolean active =
        cache.getSystemEnabled(
            system,
            () -> {
              var row = store.one("SELECT enabled FROM gateway_system WHERE key=?", system);
              return row != null && JsonUtils.bool(row.get("enabled"));
            });
    if (!Boolean.TRUE.equals(active)) {
      throw GatewayException.forbidden("系统未注册或已停用: " + system);
    }
    return system;
  }

  /**
   * 校验管理后台请求身份，支持 Portal 代理签名、管理员 JWT、Portal JWT 及本地静态令牌。
   *
   * @param request 当前 HTTP 请求
   * @return 已认证的管理员操作人标识
   * @throws GatewayException 未认证或签名失效时抛出 401
   */
  public String admin(HttpServletRequest request) {
    var modes = settings.modes();
    String authorizationHeader = header(request, "Authorization");
    String token =
        authorizationHeader.toLowerCase(Locale.ROOT).startsWith("bearer ")
            ? authorizationHeader.substring(7).trim()
            : "";
    if (modes.contains("portal_proxy") && !header(request, "X-Portal-Signature").isBlank()) {
      return verifyPortalProxy(request);
    }
    if (!token.isBlank()) {
      if (modes.contains("admin_jwt")) {
        var claims = verify(token, settings.jwtKey(), "cyt-common-api-admin", null);
        if (claims != null) {
          return claims.getSubject();
        }
      }
      if (modes.contains("portal_jwt")) {
        var claims =
            verify(
                token,
                settings.get("PORTAL_JWT_SECRET"),
                null,
                settings.get("PORTAL_JWT_AUDIENCE", "common-api-admin"));
        if (claims != null) {
          try {
            if (!Set.of("admin", "ops", "owner").contains(claims.getStringClaim("role"))) {
              throw GatewayException.unauth("角色无管理权限");
            }
          } catch (java.text.ParseException error) {
            throw GatewayException.unauth("角色无效");
          }
          return "portal:" + claims.getSubject();
        }
      }
    }
    String staticToken = settings.get("ADMIN_TOKEN");
    if (modes.contains("static")
        && !staticToken.isBlank()
        && JsonUtils.equal(staticToken, header(request, "X-Admin-Token"))) {
      return "admin";
    }
    throw GatewayException.unauth("请登录管理后台");
  }

  /**
   * 为已认证管理员签发 HS256 会话令牌。
   *
   * @param actor 管理员标识
   * @return 包含 token、expires_at 与 actor 的会话响应
   * @throws GatewayException 签名密钥长度不足 32 字节时抛出 503
   */
  public Map<String, Object> session(String actor) {
    try {
      Instant now = Instant.now();
      long hours = JsonUtils.integer(settings.get("ADMIN_SESSION_HOURS", "8"), 8);
      Instant expiresAt = now.plusSeconds(Math.max(1L, Math.min(24L, hours)) * 3600L);
      var claims =
          new JWTClaimsSet.Builder()
              .issuer("cyt-common-api-admin")
              .subject(actor)
              .claim("role", "admin")
              .issueTime(Date.from(now))
              .expirationTime(Date.from(expiresAt))
              .build();
      SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
      jwt.sign(new MACSigner(settings.jwtKey()));
      return JsonUtils.obj(
          "token", jwt.serialize(), "expires_at", expiresAt.getEpochSecond(), "actor", actor);
    } catch (JOSEException error) {
      throw GatewayException.config("后台会话密钥必须至少 32 字节");
    }
  }

  /**
   * 校验管理员账号密码并签发会话，按来源 IP 在 5 分钟窗口内限制最多 8 次失败。
   *
   * @param username 管理员用户名
   * @param password 管理员明文密码
   * @param clientIp 客户端来源 IP
   * @return 登录成功后的会话数据
   * @throws GatewayException 频控触发时抛出 429，凭据错误时抛出 401
   */
  public Map<String, Object> login(String username, String password, String clientIp) {
    evictExpiredLoginFailuresIfNeeded(clientIp);
    Deque<Long> bucket = failures.computeIfAbsent(clientIp, key -> new ArrayDeque<>());
    synchronized (bucket) {
      long now = System.currentTimeMillis();
      while (!bucket.isEmpty() && bucket.peekFirst() < now - 300_000L) {
        bucket.removeFirst();
      }
      if (bucket.size() >= 8) {
        log.warn("Admin login rate limited, ip={}", sanitizeLogToken(clientIp));
        var error = new GatewayException(429, "rate_limited", "登录失败次数过多，请稍后重试", true);
        error.retryAfter = 300;
        throw error;
      }
      String expectedPassword = settings.get("ADMIN_PASSWORD");
      String expectedHash = settings.get("ADMIN_PASSWORD_HASH");
      boolean valid =
          JsonUtils.equal(username.trim(), settings.get("ADMIN_USERNAME", "admin"))
              && (!expectedHash.isBlank()
                  ? JsonUtils.equal(
                      expectedHash.toLowerCase(Locale.ROOT), JsonUtils.sha(password))
                  : !expectedPassword.isBlank() && JsonUtils.equal(password, expectedPassword));
      if (!valid) {
        bucket.addLast(now);
        throw GatewayException.unauth("账号或密码不正确");
      }
      bucket.clear();
      return session(username.trim());
    }
  }

  /**
   * 关闭 API Key 异步更新时间执行器。
   */
  @PreDestroy
  public void close() {
    touchExecutor.shutdown();
    try {
      if (!touchExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
        touchExecutor.shutdownNow();
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      touchExecutor.shutdownNow();
    }
  }

  /**
   * 获取当前请求中记录的管理后台操作人标识。
   *
   * @param request 当前 HTTP 请求
   * @return 操作人标识，缺省为 admin
   */
  public static String actor(HttpServletRequest request) {
    return Objects.toString(request.getAttribute("admin.actor"), "admin");
  }

  /**
   * 安全读取指定 HTTP 请求头。
   *
   * @param request 当前 HTTP 请求
   * @param name 请求头名称
   * @return 请求头值，缺失时返回空串
   */
  public static String header(HttpServletRequest request, String name) {
    return Objects.toString(request.getHeader(name), "");
  }

  private String authenticateApiKey(HttpServletRequest request, String token) {
    String[] parts = token.split("_", 3);
    if (parts.length != 3) {
      throw GatewayException.unauth("API Key 格式无效");
    }
    var keyRow =
        cache
            .getApiKey(
                parts[1],
                () ->
                    Optional.ofNullable(
                        store.one(
                            "SELECT * FROM gateway_system_apikey WHERE prefix=? AND revoked=false",
                            parts[1])))
            .orElse(null);
    if (keyRow == null
        || !JsonUtils.equal(JsonUtils.sha(parts[2]), JsonUtils.str(keyRow, "secret_hash"))) {
      throw GatewayException.unauth("API Key 无效或已吊销");
    }
    String system = enabled(JsonUtils.str(keyRow, "system"));
    touchApiKey(((Number) keyRow.get("id")).longValue());
    request.setAttribute(API_KEY_ID, keyRow.get("id"));
    request.setAttribute(VERIFIED_SYSTEM, system);
    return system;
  }

  private String authenticateGoogleIdToken(HttpServletRequest request, String token) {
    try {
      var processor = new DefaultJWTProcessor<SecurityContext>();
      processor.setJWSKeySelector(
          new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, googleKeys));
      var claims = processor.process(token, null);
      if (claims.getExpirationTime() == null
          || claims.getExpirationTime().before(new Date())
          || claims.getIssueTime() == null
          || claims.getAudience() == null
          || settings.get("GATEWAY_AUDIENCE").isBlank()
          || !claims.getAudience().contains(settings.get("GATEWAY_AUDIENCE"))
          || !GOOGLE_ISSUERS.contains(claims.getIssuer())) {
        throw GatewayException.unauth("Google ID token 声明无效");
      }
      String email = Objects.toString(claims.getStringClaim("email"), "").toLowerCase(Locale.ROOT);
      var allowed = settings.csv("GATEWAY_ALLOWED_SA_EMAILS", "");
      if (email.isBlank() || (!allowed.isEmpty() && !allowed.contains(email))) {
        throw GatewayException.forbidden("该服务账号未获准调用网关");
      }
      Map<String, Object> mapping = parseServiceAccountMap(settings.get("GATEWAY_SA_SYSTEM_MAP"));
      String system = JsonUtils.str(mapping, email);
      if (system.isBlank()) {
        throw GatewayException.forbidden("未配置服务账号到系统的显式映射");
      }
      String verified = enabled(system);
      request.setAttribute(VERIFIED_SYSTEM, verified);
      return verified;
    } catch (GatewayException error) {
      throw error;
    } catch (Exception error) {
      throw GatewayException.unauth("调用方身份凭证无效");
    }
  }

  private static Map<String, Object> parseServiceAccountMap(String rawMapping) {
    if (rawMapping.startsWith("{")) {
      return JsonUtils.read(rawMapping);
    }
    Map<String, Object> result = new HashMap<>();
    for (String pair : rawMapping.split(",")) {
      String[] segments = pair.split("[:=]", 2);
      if (segments.length == 2) {
        result.put(segments[0].trim(), segments[1].trim());
      }
    }
    return result;
  }

  private String verifyPortalProxy(HttpServletRequest request) {
    String user = header(request, "X-Portal-User");
    String timestampText = header(request, "X-Portal-Ts");
    String secret = settings.get("PORTAL_PROXY_SECRET");
    long seconds;
    try {
      seconds = Long.parseLong(timestampText);
    } catch (Exception error) {
      throw GatewayException.unauth("代理签名时间无效");
    }
    if (secret.isBlank()) {
      throw GatewayException.unauth("未配置 Portal 代理密钥");
    }
    String expected =
        JsonUtils.hmac(
            secret,
            user
                + "\n"
                + timestampText
                + "\n"
                + request.getMethod()
                + "\n"
                + request.getRequestURI());
    if (user.isBlank()
        || Math.abs(Instant.now().getEpochSecond() - seconds) > 60L
        || !JsonUtils.equal(expected, header(request, "X-Portal-Signature"))) {
      throw GatewayException.unauth("代理签名无效或已过期");
    }
    return "portal:" + user;
  }

  /** 节流异步更新 API Key 最近使用时间，避免高并发同 Key 竞争 PostgreSQL 单行排他锁。 */
  private void touchApiKey(long keyId) {
    if (touchIntervalMillis == 0L) {
      store.update(
          "UPDATE gateway_system_apikey SET last_used_at=? WHERE id=?",
          GatewayStore.now(),
          keyId);
      return;
    }
    long now = System.currentTimeMillis();
    Long previous = lastUsedTouchAt.get(keyId);
    if (previous != null && now - previous < touchIntervalMillis) {
      return;
    }
    if (lastUsedTouchAt.size() >= MAX_TRACKED_KEYS && !lastUsedTouchAt.containsKey(keyId)) {
      lastUsedTouchAt.entrySet().removeIf(entry -> now - entry.getValue() >= touchIntervalMillis);
      if (lastUsedTouchAt.size() >= MAX_TRACKED_KEYS) {
        lastUsedTouchAt.clear();
      }
    }
    boolean claimed =
        previous == null
            ? lastUsedTouchAt.putIfAbsent(keyId, now) == null
            : lastUsedTouchAt.replace(keyId, previous, now);
    if (!claimed) {
      return;
    }
    Timestamp touchedAt = Timestamp.from(Instant.ofEpochMilli(now));
    touchExecutor.execute(
        () -> {
          try {
            store.update(
                "UPDATE gateway_system_apikey SET last_used_at=? WHERE id=?", touchedAt, keyId);
          } catch (Exception error) {
            log.warn(
                "Failed to update API key last_used_at, keyId={} type={}",
                keyId,
                error.getClass().getSimpleName());
          }
        });
  }

  private void evictExpiredLoginFailuresIfNeeded(String clientIp) {
    if (failures.size() < MAX_LOGIN_FAILURE_IPS || failures.containsKey(clientIp)) {
      return;
    }
    long cutoff = System.currentTimeMillis() - 300_000L;
    failures
        .entrySet()
        .removeIf(
            entry -> {
              synchronized (entry.getValue()) {
                while (!entry.getValue().isEmpty() && entry.getValue().peekFirst() < cutoff) {
                  entry.getValue().removeFirst();
                }
                return entry.getValue().isEmpty();
              }
            });
  }

  private JWTClaimsSet verify(String token, String secret, String issuer, String audience) {
    try {
      if (secret.isBlank()) {
        return null;
      }
      SignedJWT jwt = SignedJWT.parse(token);
      if (!JWSAlgorithm.HS256.equals(jwt.getHeader().getAlgorithm())
          || !jwt.verify(new MACVerifier(secret))) {
        return null;
      }
      var claims = jwt.getJWTClaimsSet();
      long now = System.currentTimeMillis();
      if (claims.getSubject() == null
          || claims.getSubject().isBlank()
          || claims.getExpirationTime() == null
          || claims.getExpirationTime().getTime() <= now) {
        return null;
      }
      if (claims.getNotBeforeTime() != null && claims.getNotBeforeTime().getTime() > now + 60_000L) {
        return null;
      }
      if (claims.getIssueTime() != null && claims.getIssueTime().getTime() > now + 60_000L) {
        return null;
      }
      if (issuer != null && !issuer.equals(claims.getIssuer())) {
        return null;
      }
      if (audience != null && !claims.getAudience().contains(audience)) {
        return null;
      }
      return claims;
    } catch (Exception error) {
      return null;
    }
  }

  private static long parseTouchInterval(String raw) {
    if (raw == null || raw.isBlank()) {
      return DEFAULT_TOUCH_INTERVAL_MS;
    }
    try {
      return Math.max(0L, Long.parseLong(raw.trim()));
    } catch (NumberFormatException error) {
      log.warn(
          "Invalid GATEWAY_APIKEY_TOUCH_INTERVAL_MS, using defaultMs={}",
          DEFAULT_TOUCH_INTERVAL_MS);
      return DEFAULT_TOUCH_INTERVAL_MS;
    }
  }

  private static RemoteJWKSet<SecurityContext> createGoogleKeys() {
    try {
      return new RemoteJWKSet<>(URI.create("https://www.googleapis.com/oauth2/v3/certs").toURL());
    } catch (MalformedURLException error) {
      throw new IllegalStateException(error);
    }
  }

  private static String bearer(HttpServletRequest request) {
    String authorizationHeader = header(request, "Authorization");
    if (!authorizationHeader.toLowerCase(Locale.ROOT).startsWith("bearer ")) {
      throw GatewayException.unauth("缺少调用方凭证");
    }
    return authorizationHeader.substring(7).trim();
  }

  private static String sanitizeLogToken(String value) {
    if (value == null || value.isBlank()) {
      return "-";
    }
    return value.replaceAll("[\\r\\n\\t]+", " ").trim();
  }
}
