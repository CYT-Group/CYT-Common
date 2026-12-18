package group.cyt.common.module.adapter.tiktok;

import static group.cyt.common.core.util.JsonUtils.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import java.time.Instant;
import java.util.*;
import java.util.zip.CRC32C;

/** CS's verified OAuth bundles stay in Secret Manager. Only lease metadata is public to readers. */
final class TikTokGrantStore {
  private static final String ROOT = "https://secretmanager.googleapis.com/v1/";
  private static final String METADATA =
      "http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token";
  private static final String OWNER = "cs-refresh-owner";
  private static final String UNTIL = "cs-refresh-until";
  private static final String VERSION = "cs-refresh-version";
  private static final int LEASE_SECONDS = 120;
  private final UpstreamHttp http;
  private final String directory;

  TikTokGrantStore(UpstreamHttp http, String project) {
    if (!project.matches("[a-z][a-z0-9-]{4,61}[a-z0-9]")) throw failure("project");
    this.http = http;
    this.directory = "projects/" + project + "/secrets/CYT_CS_TIKTOK_";
  }

  static final class Grant {
    final String version;
    final Map<String, Object> fields;

    Grant(String version, Map<String, Object> fields) {
      this.version = version;
      this.fields = fields;
    }
  }

  private String resource(String account) {
    if (!account.matches("[a-z0-9]+(-[a-z0-9]+)*")) throw failure("account");
    return directory + account.toUpperCase(Locale.ROOT).replace('-', '_') + "_OAUTH";
  }

  // Idle Cloud Run instances can lose a pooled connection. Only these two Google GETs
  // are safe to replay. Never apply this policy to OAuth rotation or a secret write.
  private UpstreamHttp.ResponseData get(String url, Map<String, String> headers, double timeout) {
    try {
      var response = http.quietExchange("GET", url, headers, null, timeout);
      if (response.status() != 502 && response.status() != 503 && response.status() != 504)
        return response;
    } catch (GatewayException ex) {
      if (!ex.retryable || Thread.currentThread().isInterrupted()) throw ex;
    }
    return http.quietExchange("GET", url, headers, null, timeout);
  }

  private String identity() {
    var response = get(METADATA, Map.of("Metadata-Flavor", "Google"), 2);
    if (response.status() != 200) throw failure("identity");
    var token = str(read(new String(response.body(), UTF_8)), "access_token");
    if (token.isBlank()) throw failure("identity");
    return token;
  }

  private Map<String, Object> request(String method, String path, Object payload) {
    try {
      var headers =
          Map.of("Authorization", "Bearer " + identity(), "Content-Type", "application/json");
      var response =
          "GET".equals(method)
              ? get(ROOT + path, headers, 4)
              : http.quietExchange(
                  method,
                  ROOT + path,
                  headers,
                  payload == null ? null : write(payload).getBytes(UTF_8),
                  4);
      if (response.status() == 409 || response.status() == 412) throw failure("busy");
      if (response.status() != 200) throw failure("secret_" + response.status());
      return read(new String(response.body(), UTF_8));
    } catch (GatewayException ex) {
      if ("tiktok_credential".equals(ex.type)) throw ex;
      throw failure("secret_transport");
    } catch (RuntimeException ex) {
      throw failure("secret_response");
    }
  }

  Grant load(String account) {
    return readVersion(resource(account), "latest");
  }

  private Grant readVersion(String path, String version) {
    var response = request("GET", path + "/versions/" + version + ":access", null);
    var payload = map(response.get("payload"));
    var data = Base64.getDecoder().decode(str(payload, "data"));
    var crc = new CRC32C();
    crc.update(data);
    if (!Long.toString(crc.getValue()).equals(str(payload, "dataCrc32c")))
      throw failure("checksum");
    return new Grant(number(response), read(new String(data, UTF_8)));
  }

  private static String number(Map<String, Object> response) {
    String name = str(response, "name");
    String value = name.substring(name.lastIndexOf('/') + 1);
    if (!value.matches("[1-9][0-9]*")) throw failure("version");
    return value;
  }

  private void patch(String path, Map<String, Object> meta, Map<String, Object> labels) {
    if (str(meta, "etag").isBlank()) throw failure("etag");
    request(
        "PATCH",
        path + "?updateMask=labels",
        obj("name", meta.get("name"), "etag", meta.get("etag"), "labels", labels));
  }

  /**
   * An etag compare-and-set prevents two gateway instances from rotating the same refresh token.
   */
  String acquire(String account) {
    String path = resource(account);
    var meta = request("GET", path, null);
    var labels = new LinkedHashMap<>(map(meta.get("labels")));
    long now = Instant.now().getEpochSecond();
    if (Long.parseLong(str(labels, UNTIL, "0")) > now) throw failure("busy");
    var permitted =
        request(
            "POST",
            path + ":testIamPermissions",
            obj("permissions", List.of("secretmanager.versions.add")));
    if (!list(permitted.get("permissions")).contains("secretmanager.versions.add"))
      throw failure("secret_write_permission");
    String owner = UUID.randomUUID().toString();
    labels.put(OWNER, owner);
    labels.put(UNTIL, Long.toString(now + LEASE_SECONDS));
    patch(path, meta, labels);
    return owner;
  }

  Grant locked(String account, String owner) {
    String path = resource(account);
    var labels = owned(request("GET", path, null), owner);
    Grant grant = load(account);
    // 'latest' can briefly lag a newly added version. Numbered reads are strongly consistent.
    String last = str(labels, VERSION, "0");
    return Long.parseLong(last) > Long.parseLong(grant.version) ? readVersion(path, last) : grant;
  }

  private Map<String, Object> owned(Map<String, Object> meta, String owner) {
    var labels = new LinkedHashMap<>(map(meta.get("labels")));
    if (!owner.equals(labels.get(OWNER))
        || Long.parseLong(str(labels, UNTIL, "0")) <= Instant.now().getEpochSecond())
      throw failure("lease_lost");
    return labels;
  }

  String append(String account, String owner, Grant prior, Map<String, Object> fields) {
    // Once the provider has rotated a token, retry only the local save, never the OAuth call.
    try {
      return save(account, owner, prior, fields);
    } catch (GatewayException ex) {
      if (!Set.of(
              "TIKTOK_GRANT_SECRET_TRANSPORT",
              "TIKTOK_GRANT_SECRET_429",
              "TIKTOK_GRANT_SECRET_500",
              "TIKTOK_GRANT_SECRET_502",
              "TIKTOK_GRANT_SECRET_503",
              "TIKTOK_GRANT_SECRET_504")
          .contains(ex.code)) throw ex;
      try {
        Thread.sleep(1000);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw ex;
      }
      return save(account, owner, prior, fields);
    }
  }

  private String save(String account, String owner, Grant prior, Map<String, Object> fields) {
    var latest = locked(account, owner);
    if (Long.parseLong(latest.version) > Long.parseLong(prior.version)) {
      if (latest.fields.equals(fields)) return latest.version;
      throw failure("grant_changed");
    }
    if (!latest.version.equals(prior.version)
        && !readVersion(resource(account), prior.version).fields.equals(prior.fields))
      throw failure("grant_changed");
    byte[] bytes = write(fields).getBytes(UTF_8);
    var crc = new CRC32C();
    crc.update(bytes);
    var result =
        request(
            "POST",
            resource(account) + ":addVersion",
            obj(
                "payload",
                obj(
                    "data",
                    Base64.getEncoder().encodeToString(bytes),
                    "dataCrc32c",
                    Long.toString(crc.getValue()))));
    String version = number(result);
    var saved = readVersion(resource(account), version);
    if (!saved.fields.equals(read(new String(bytes, UTF_8)))) throw failure("write_check");
    return version;
  }

  void release(String account, String owner, String version) {
    String path = resource(account);
    var meta = request("GET", path, null);
    var labels = owned(meta, owner);
    labels.remove(OWNER);
    labels.remove(UNTIL);
    if (version != null) labels.put(VERSION, version);
    patch(path, meta, labels);
  }

  static GatewayException failure(String reason) {
    return new GatewayException(503, "tiktok_credential", "TikTok Shop 授权暂不可用，请核对续期记录", false)
        .code("TIKTOK_GRANT_" + reason.toUpperCase(Locale.ROOT));
  }
}
