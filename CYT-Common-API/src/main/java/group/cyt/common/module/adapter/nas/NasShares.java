package group.cyt.common.module.adapter.nas;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.credential.service.CredentialService;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.http.ContentDisposition;

/** Lists and reads a caller's File Station share directly. */
final class NasShares {
  private static final int MAX_VIDEO_BYTES = 64 * 1024 * 1024;
  private static final int MAX_PATH_BYTES = 4096;
  private final UpstreamHttp http;
  private final CredentialService credentials;
  private final Semaphore previewSlots = new Semaphore(4);

  private record Share(Map<String, Object> config, String root) {
    String path(String relative) {
      return relative.isEmpty() ? root : root + "/" + relative;
    }
  }

  NasShares(UpstreamHttp http, CredentialService credentials) {
    this.http = http;
    this.credentials = credentials;
  }

  void checkConfiguration(String system) {
    configuration(system);
  }

  private Map<String, Object> configuration(String system) {
    String value = credentials.raw("NAS_FILESTATION_" + CredentialService.accountKey(system) + "_SHARES");
    if (value == null || value.isBlank()) throw GatewayException.config("当前调用方未配置群晖共享目录");
    try {
      return JsonUtils.read(value);
    } catch (RuntimeException e) {
      throw GatewayException.config("群晖共享目录配置无效");
    }
  }

  private Share share(String system, String alias) {
    var config = configuration(system);
    var aliases = JsonUtils.map(config.get("shares"));
    if (!aliases.containsKey(alias)) throw GatewayException.forbidden("调用方无权访问该群晖共享目录");
    String root = JsonUtils.str(aliases, alias);
    if (!root.startsWith("/") || !NasFileStation.safePath(root.substring(1)))
      throw GatewayException.config("群晖共享目录根路径无效");
    return new Share(config, root);
  }

  Object list(Map<String, Object> params, String system) {
    String alias = JsonUtils.str(params, "share");
    String relative = relativePath(params.get("path"), true);
    var share = share(system, alias);
    int offset = JsonUtils.integer(params.get("offset"), 0);
    int limit = JsonUtils.integer(params.get("page_size"), 50);
    String folder = share.path(relative);
    try (var station = NasFileStation.configuredConnection(share.config(), http)) {
      var page = station.list(folder, offset, limit, deadline(10));
      if (!(page.get("files") instanceof List<?> rows) || rows.size() > limit
          || !(page.get("total") instanceof Number total) || total.longValue() < 0
          || !(page.get("offset") instanceof Number actualOffset) || actualOffset.longValue() != offset)
        throw invalidListing();
      var entries = new ArrayList<Map<String, Object>>();
      for (Object row : rows) {
        var file = JsonUtils.map(row);
        String name = JsonUtils.str(file, "name");
        if (name.contains("/") || !JsonUtils.str(file, "path").equals(folder + "/" + name)
            || !(file.get("isdir") instanceof Boolean directory)) throw invalidListing();
        String child = relative.isEmpty() ? name : relative + "/" + name;
        // Keep the upstream offset even when an entry has a name the API cannot address.
        if (!validRelative(child)) continue;
        var details = JsonUtils.map(file.get("additional"));
        entries.add(JsonUtils.obj("name", name, "path", child, "type", directory ? "directory" : "file",
            "size_bytes", !directory && details.get("size") instanceof Number bytes ? bytes.longValue() : null,
            "last_modified", date(JsonUtils.at(details, "time.mtime"))));
      }
      long next = (long) offset + rows.size();
      return listing(alias, relative, offset, total.longValue(), rows.isEmpty() || next >= total.longValue()
          || next > Integer.MAX_VALUE ? null : next, entries);
    }
  }

  private static Object listing(String share, String path, int offset, long total, Long next,
      List<Map<String, Object>> entries) {
    return JsonUtils.obj("share", share, "path", path, "items", entries, "page",
        JsonUtils.obj("offset", offset, "total", total, "has_more", next != null, "next_offset", next));
  }

  private static String date(Object value) {
    if (value instanceof Number timestamp && timestamp.longValue() >= 0 && timestamp.longValue() <= 253402300799L)
      return Instant.ofEpochSecond(timestamp.longValue()).toString();
    return null;
  }

  private static GatewayException invalidListing() {
    return new GatewayException(502, "upstream_error", "群晖返回了无效的目录列表", true)
        .code("FILE_STATION_INVALID_LIST");
  }

  Object thumbnails(Map<String, Object> params, String system) {
    String alias = JsonUtils.str(params, "share");
    List<String> paths = JsonUtils.list(params.get("paths")).stream().map(path -> relativePath(path, false)).toList();
    int size = JsonUtils.integer(params.get("size"), 160);
    var share = share(system, alias);
    var items = new LinkedHashMap<String, Map<String, Object>>();
    long end = deadline(25);
    try (var station = NasFileStation.configuredConnection(share.config(), http)) {
      return JsonUtils.obj("share", alias, "size", size, "items", paths.stream().map(path ->
          items.computeIfAbsent(path, key -> thumbnail(station, share.path(key), key, size, end))).toList());
    }
  }

  private Map<String, Object> thumbnail(NasFileStation station, String source, String path, int size, long end) {
    String kind = NasThumbnails.kind(path, "");
    boolean video = kind.equals("video");
    if (kind.equals("other")) return unavailable(path, "unsupported", "unsupported_format", false);
    if (!previewSlots.tryAcquire()) return unavailable(path, "failed", "preview_busy", true);
    Path temp = null;
    try {
      double remaining = (end - System.nanoTime()) / 1_000_000_000.0;
      if (remaining < 1 || Thread.currentThread().isInterrupted())
        return unavailable(path, "failed", "preview_timeout", true);
      int limit = video ? MAX_VIDEO_BYTES : NasThumbnails.MAX_SOURCE_BYTES;
      var digest = sha256();
      NasThumbnailRenderer.Preview preview;
      try (var response = station.openFile(source, end, Math.min(10, remaining))) {
        long length = response.body().contentLength();
        if (length > limit) return unavailable(path, "too_large", "source_size_limit", false);
        var input = new DigestInputStream(response.body().byteStream(), digest);
        if (video) {
          temp = Files.createTempFile("common-share-video-", ".mp4");
          long received = 0;
          try (var out = Files.newOutputStream(temp)) {
            byte[] buffer = new byte[8192];
            for (int n; (n = input.read(buffer)) != -1; ) {
              received += n;
              if (received > limit) return unavailable(path, "too_large", "source_size_limit", false);
              out.write(buffer, 0, n);
            }
          }
          if (length >= 0 && length != received) return unavailable(path, "failed", "incomplete_source", true);
          preview = NasThumbnailRenderer.video(temp, size, end);
        } else {
          byte[] bytes = input.readNBytes(limit + 1);
          if (bytes.length > limit) return unavailable(path, "too_large", "source_size_limit", false);
          if (length >= 0 && length != bytes.length) return unavailable(path, "failed", "incomplete_source", true);
          preview = NasThumbnailRenderer.image(bytes, size);
        }
      }
      return JsonUtils.obj("path", path, "status", "ready", "width", preview.width(), "height",
          preview.height(), "thumbnail_url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(preview.jpeg()),
          "source_version", "sha256:" + HexFormat.of().formatHex(digest.digest()));
    } catch (NasThumbnailRenderer.Unavailable e) {
      return unavailable(path, e.reason.equals("preview_timeout") ? "failed" : "unsupported", e.reason,
          e.reason.equals("preview_timeout"));
    } catch (GatewayException e) {
      if (e.status == 403) return unavailable(path, "forbidden", "FILE_STATION_FORBIDDEN", false);
      if (e.status == 404) return unavailable(path, "not_found", "file_not_found", false);
      return unavailable(path, "failed", e.code, e.retryable);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return unavailable(path, "failed", "preview_timeout", true);
    } catch (InterruptedIOException e) {
      return unavailable(path, "failed", "preview_timeout", true);
    } catch (IOException e) {
      return unavailable(path, "failed", "preview_read_failed", true);
    } finally {
      NasThumbnailRenderer.remove(temp);
      previewSlots.release();
    }
  }

  private static Map<String, Object> unavailable(String path, String status, String reason, boolean retryable) {
    return JsonUtils.obj("path", path, "status", status, "reason", reason, "retryable", retryable,
        "thumbnail_url", null, "source_version", null);
  }

  Map<String, Object> download(Map<String, Object> params, String system, HttpServletResponse output) {
    String alias = JsonUtils.str(params, "share");
    String path = relativePath(params.get("path"), false);
    var share = share(system, alias);
    try (var station = NasFileStation.configuredConnection(share.config(), http)) {
      long end = deadline(10);
      String source = share.path(path);
      station.requireFile(source, end);
      try (var response = station.openFile(source, end, 120)) {
        return deliver(path, output, response);
      }
    } catch (InterruptedIOException e) {
      throw new GatewayException(504, "upstream_timeout", "群晖文件下载超时", true);
    } catch (IOException e) {
      throw new GatewayException(502, "upstream_error", "群晖文件传输中断", true);
    }
  }

  private static Map<String, Object> deliver(String path, HttpServletResponse output,
      okhttp3.Response response) throws IOException {
    String name = path.substring(path.lastIndexOf('/') + 1);
    output.setContentType("application/octet-stream");
    output.setHeader("Content-Disposition",
        ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString());
    output.setHeader("Cache-Control", "private, no-store");
    output.setHeader("X-Content-Type-Options", "nosniff");
    long length = response.body().contentLength();
    if (length >= 0) output.setContentLengthLong(length);
    long bytes = response.body().byteStream().transferTo(output.getOutputStream());
    if (length >= 0 && length != bytes) throw new IOException("Incomplete File Station download");
    return JsonUtils.obj("size_bytes", bytes);
  }

  static Object mock(String operation, Map<String, Object> params) {
    String share = JsonUtils.str(params, "share");
    if (operation.equals("nas.shares.list")) {
      String path = relativePath(params.get("path"), true);
      int offset = JsonUtils.integer(params.get("offset"), 0);
      String name = "example.png";
      return listing(share, path, offset, 1, null, offset > 0 ? List.of() : List.of(
          JsonUtils.obj("path", path.isEmpty() ? name : path + "/" + name, "name", name, "type", "file",
              "size_bytes", 1024, "last_modified", "2026-12-01T08:00:00Z")));
    }
    int size = JsonUtils.integer(params.get("size"), 160);
    var paths = JsonUtils.list(params.get("paths")).stream().map(path -> relativePath(path, false)).toList();
    var preview = NasThumbnails.mockPreview(size);
    return JsonUtils.obj("share", share, "size", size, "items", paths.stream().map(path ->
        JsonUtils.obj("path", path, "status", "ready", "width", preview.width(), "height", preview.height(),
            "thumbnail_url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(preview.jpeg()),
            "source_version", null)).toList());
  }

  private static String relativePath(Object value, boolean allowRoot) {
    if (allowRoot && (value == null || value.equals(""))) return "";
    if (value instanceof String path && validRelative(path)) return path;
    throw GatewayException.invalid("目录或文件必须是共享目录内的相对路径");
  }

  private static boolean validRelative(String path) {
    return StandardCharsets.UTF_8.newEncoder().canEncode(path)
        && path.getBytes(StandardCharsets.UTF_8).length <= MAX_PATH_BYTES && NasFileStation.safePath(path);
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static long deadline(int seconds) {
    return System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
  }
}
