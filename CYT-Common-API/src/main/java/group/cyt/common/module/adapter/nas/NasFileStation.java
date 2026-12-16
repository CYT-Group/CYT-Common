package group.cyt.common.module.adapter.nas;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.util.JsonUtils;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** A scoped File Station session shared by the operations in a request. */
final class NasFileStation implements AutoCloseable {
  private static final String INFO = "SYNO.API.Info";
  private static final String AUTH = "SYNO.API.Auth";
  private static final String THUMB = "SYNO.FileStation.Thumb";
  private static final String MD5 = "SYNO.FileStation.MD5";
  static final String LIST = "SYNO.FileStation.List";
  static final String DOWNLOAD = "SYNO.FileStation.Download";
  private static final Map<String, String> FILE_HEADERS = Map.of(
      "Content-Type", "application/x-www-form-urlencoded", "Accept-Encoding", "identity",
      "Cache-Control", "no-cache");
  private static final Map<String, String> HEADERS = Map.of(
      "Content-Type", "application/x-www-form-urlencoded", "Cache-Control", "no-cache");

  private record Mount(String prefix, String root) {}
  private record Api(String path, int version) {}

  private final UpstreamHttp http;
  private final String origin;
  private final String account;
  private final String password;
  private final List<Mount> mounts;
  private Api auth;
  private final Map<String, Api> operations = new LinkedHashMap<>();
  private String sid = "";
  private String token = "";

  static NasFileStation configured(String value, String bucket, UpstreamHttp http) {
    if (value == null || value.isBlank()) return null;
    try {
      var config = JsonUtils.read(value);
      var mounts = new ArrayList<Mount>();
      for (Object entry : JsonUtils.list(config.get("mounts"))) {
        var mount = JsonUtils.map(entry);
        if (!bucket.equals(JsonUtils.str(mount, "bucket"))) continue;
        String prefix = JsonUtils.str(mount, "prefix");
        String root = JsonUtils.str(mount, "root");
        if ((!prefix.isEmpty() && (!prefix.endsWith("/") || !safePath(prefix.substring(0, prefix.length() - 1))))
            || !root.startsWith("/") || !safePath(root.substring(1)))
          throw new IllegalArgumentException();
        if (mounts.stream().anyMatch(item -> item.prefix().equals(prefix))) throw new IllegalArgumentException();
        mounts.add(new Mount(prefix, root));
      }
      if (mounts.isEmpty()) return null;
      mounts.sort(Comparator.comparingInt((Mount mount) -> mount.prefix().length()).reversed());

      return configuredConnection(config, http, mounts);
    } catch (RuntimeException e) {
      throw GatewayException.config("群晖原生缩略图配置无效");
    }
  }

  static NasFileStation configuredConnection(Map<String, Object> config, UpstreamHttp http) {
    try {
      return configuredConnection(config, http, List.of());
    } catch (RuntimeException e) {
      throw GatewayException.config("群晖共享目录连接配置无效");
    }
  }

  private static NasFileStation configuredConnection(
      Map<String, Object> config, UpstreamHttp http, List<Mount> mounts) {
    URI endpoint = URI.create(JsonUtils.str(config, "endpoint"));
    if (!"https".equals(endpoint.getScheme()) || endpoint.getHost() == null
        || endpoint.getRawUserInfo() != null || endpoint.getRawQuery() != null
        || endpoint.getRawFragment() != null || !List.of("", "/").contains(endpoint.getRawPath()))
      throw new IllegalArgumentException();
    String account = JsonUtils.str(config, "account");
    String password = JsonUtils.str(config, "password");
    if (account.isBlank() || password.isBlank()) throw new IllegalArgumentException();
    return new NasFileStation(http, "https://" + endpoint.getRawAuthority(), account, password, mounts);
  }

  private NasFileStation(UpstreamHttp http, String origin, String account, String password, List<Mount> mounts) {
    this.http = http;
    this.origin = origin;
    this.account = account;
    this.password = password;
    this.mounts = mounts;
  }

  String path(String key) {
    for (Mount mount : mounts) {
      if (!key.startsWith(mount.prefix())) continue;
      String relative = key.substring(mount.prefix().length());
      return safePath(relative) ? mount.root() + "/" + relative : null;
    }
    return null;
  }

  static boolean safePath(String value) {
    if (value.isBlank() || value.indexOf('\\') >= 0 || value.indexOf('%') >= 0
        || value.chars().anyMatch(Character::isISOControl)) return false;
    for (String part : value.split("/", -1))
      if (part.isBlank() || part.equals(".") || part.equals("..")) return false;
    return true;
  }

  NasThumbnailRenderer.Preview preview(String path, int edge, String digest, long deadline)
      throws InterruptedException, IOException {
    // Leave time for the existing MinIO renderer when the share has no matching preview.
    long attempt = Math.min(deadline - TimeUnit.SECONDS.toNanos(1),
        System.nanoTime() + TimeUnit.SECONDS.toNanos(8));
    try {
      connect(attempt, THUMB, MD5);
      if (!digest.equalsIgnoreCase(fileDigest(path, attempt))) return null;
      var image = request(operations.get(THUMB), THUMB, "get", Map.of("path", JsonUtils.write(path),
          "size", edge <= 128 ? "small" : edge <= 256 ? "medium" : "large"), timeout(attempt));
      checkStatus(image);
      if (image.headers().getOrDefault("Content-Type", "").contains("json") || startsWithObject(image.body())) {
        data(image);
        throw upstreamError();
      }
      if (image.body().length > 2 * 1024 * 1024) return null;
      var preview = NasThumbnailRenderer.image(image.body(), edge);
      return digest.equalsIgnoreCase(fileDigest(path, attempt)) ? preview : null;
    } catch (NasThumbnailRenderer.Unavailable e) {
      return null;
    } catch (GatewayException e) {
      if (e.status == 404 || e.status == 504) return null;
      throw e;
    }
  }

  Map<String, Object> list(String folder, int offset, int limit, long deadline) {
    connect(deadline, LIST);
    return data(request(operations.get(LIST), LIST, "list",
        Map.of("folder_path", JsonUtils.write(folder), "offset", Integer.toString(offset),
            "limit", Integer.toString(limit), "additional", JsonUtils.write(List.of("size", "time"))), timeout(deadline)));
  }

  void requireFile(String path, long deadline) {
    connect(deadline, LIST, DOWNLOAD);
    var info = data(request(operations.get(LIST), LIST, "getinfo",
        Map.of("path", JsonUtils.write(List.of(path))), timeout(deadline)));
    var files = JsonUtils.list(info.get("files"));
    var file = JsonUtils.map(files.size() == 1 ? files.getFirst() : null);
    if (file.get("code") instanceof Number error) throw fileStationError(error.intValue());
    if (!JsonUtils.str(file, "path").equals(path) || !(file.get("isdir") instanceof Boolean directory))
      throw upstreamError();
    if (directory) throw GatewayException.invalid("请选择文件，群晖原件接口按单文件下载");
  }

  okhttp3.Response openFile(String path, long deadline, double streamTimeout) throws IOException {
    connect(deadline, DOWNLOAD);
    var api = operations.get(DOWNLOAD);
    var response = http.openForm(origin + "/webapi/" + api.path(), FILE_HEADERS,
        form(api, DOWNLOAD, "download", Map.of("path", JsonUtils.write(List.of(path)),
            "mode", JsonUtils.write("download"))), streamTimeout);
    try {
      checkStatus(response.code());
      if (response.body() == null) throw upstreamError();
      String disposition = response.header("Content-Disposition", "").toLowerCase(java.util.Locale.ROOT);
      String contentType = response.header("Content-Type", "").toLowerCase(java.util.Locale.ROOT);
      if (contentType.contains("json") && !disposition.startsWith("attachment")
          && !disposition.contains("filename")) {
        data(new UpstreamHttp.ResponseData(response.code(), Map.of(), response.body().byteStream().readNBytes(16384)));
        throw upstreamError();
      }
      if (response.code() != 200) throw upstreamError();
      return response;
    } catch (IOException | RuntimeException e) {
      response.close();
      throw e;
    }
  }

  private void connect(long deadline, String... apiNames) {
    if (!sid.isEmpty()) return;
    String query = "?api=" + INFO + "&version=1&method=query&query="
        + URLEncoder.encode(AUTH + "," + String.join(",", apiNames), StandardCharsets.UTF_8);
    var response = http.quietExchange("GET", origin + "/webapi/query.cgi" + query, Map.of(), null, timeout(deadline));
    if (response.status() == 404)
      response = http.quietExchange("GET", origin + "/webapi/entry.cgi" + query, Map.of(), null, timeout(deadline));
    var discovered = data(response);
    var authApi = api(discovered, AUTH, 3, 7);
    for (String name : apiNames) operations.put(name, api(discovered, name, 2, 2));
    var session = data(request(authApi, AUTH, "login",
        Map.of("account", account, "passwd", password, "session", "FileStation",
            "format", "sid", "enable_syno_token", "yes"), timeout(deadline)));
    String sessionId = JsonUtils.str(session, "sid");
    if (sessionId.isBlank()) throw upstreamError();
    auth = authApi;
    sid = sessionId;
    token = JsonUtils.str(session, "synotoken");
  }

  private static Api api(Map<String, Object> discovered, String name, int min, int max) {
    var info = JsonUtils.map(discovered.get(name));
    String path = JsonUtils.str(info, "path");
    int version = Math.min(max, JsonUtils.integer(info.get("maxVersion"), 0));
    if (version < Math.max(min, JsonUtils.integer(info.get("minVersion"), min))
        || !path.matches("(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_-]+\\.cgi"))
      throw GatewayException.config("群晖缺少兼容的 File Station 接口");
    return new Api(path, version);
  }

  private String fileDigest(String path, long deadline) throws InterruptedException {
    var md5 = operations.get(MD5);
    var started = data(request(md5, MD5, "start", Map.of("file_path", JsonUtils.write(path)), timeout(deadline)));
    String task = JsonUtils.str(started, "taskid");
    if (task.isBlank()) throw upstreamError();
    var params = Map.of("taskid", JsonUtils.write(task));
    boolean finished = false;
    try {
      while (true) {
        var state = data(request(md5, MD5, "status", params, timeout(deadline)));
        finished = Boolean.TRUE.equals(state.get("finished"));
        if (finished) return JsonUtils.str(state, "md5");
        Thread.sleep(100);
      }
    } finally {
      if (!finished) cleanup(md5, MD5, "stop", params);
    }
  }

  private UpstreamHttp.ResponseData request(Api api, String name, String method, Map<String, String> values,
                                            double timeout) {
    return http.quietExchange("POST", origin + "/webapi/" + api.path(), HEADERS,
        form(api, name, method, values), timeout);
  }

  private byte[] form(Api api, String name, String method, Map<String, String> values) {
    var form = new LinkedHashMap<>(values);
    form.put("api", name);
    form.put("version", Integer.toString(api.version()));
    form.put("method", method);
    if (!sid.isEmpty()) form.put("_sid", sid);
    if (!token.isEmpty()) form.put("SynoToken", token);
    String encoded = form.entrySet().stream().map(entry ->
        URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8) + "="
            + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
        .collect(Collectors.joining("&"));
    return encoded.getBytes(StandardCharsets.UTF_8);
  }

  private static boolean startsWithObject(byte[] body) {
    for (byte value : body)
      if (value != ' ' && value != '\n' && value != '\r' && value != '\t') return value == '{';
    return false;
  }

  private static Map<String, Object> data(UpstreamHttp.ResponseData response) {
    checkStatus(response);
    Map<String, Object> payload;
    try {
      payload = JsonUtils.read(new String(response.body(), StandardCharsets.UTF_8));
    } catch (RuntimeException e) {
      throw upstreamError();
    }
    if (Boolean.TRUE.equals(payload.get("success"))) return JsonUtils.map(payload.get("data"));
    throw fileStationError(JsonUtils.integer(JsonUtils.at(payload, "error.code"), -1));
  }

  private static GatewayException fileStationError(int code) {
    return switch (code) {
      case 105, 119, 407 -> forbidden();
      case 408 -> new GatewayException(404, "not_found", "群晖共享目录文件不存在", false);
      case 106, 107 -> new GatewayException(502, "upstream_error", "群晖会话失效，请重试", true)
          .code("FILE_STATION_SESSION_EXPIRED");
      default -> upstreamError();
    };
  }

  private static void checkStatus(UpstreamHttp.ResponseData response) {
    checkStatus(response.status());
  }

  private static void checkStatus(int status) {
    if (status == 401 || status == 403) throw forbidden();
    if (status == 404) throw new GatewayException(404, "not_found", "群晖资源不存在", false);
    if (status / 100 != 2) throw upstreamError();
  }

  private static GatewayException forbidden() {
    return GatewayException.forbidden("群晖 File Station 权限不足").code("FILE_STATION_FORBIDDEN");
  }

  private static GatewayException upstreamError() {
    return new GatewayException(502, "upstream_error", "群晖 File Station 响应无效", true)
        .code("FILE_STATION_UPSTREAM_ERROR");
  }

  private static double timeout(long deadline) {
    double seconds = (deadline - System.nanoTime()) / 1_000_000_000.0;
    if (seconds < 1 || Thread.currentThread().isInterrupted())
      throw new GatewayException(504, "upstream_timeout", "群晖 File Station 操作超时", true)
          .code("FILE_STATION_VERSION_TIMEOUT");
    return Math.min(5, seconds);
  }

  private void cleanup(Api api, String name, String method, Map<String, String> values) {
    try {
      request(api, name, method, values, 1);
    } catch (GatewayException ignored) {
      // The NAS expires abandoned sessions/tasks independently of the caller.
    }
  }

  @Override
  public void close() {
    if (!sid.isEmpty()) cleanup(auth, AUTH, "logout", Map.of("session", "FileStation"));
  }
}
