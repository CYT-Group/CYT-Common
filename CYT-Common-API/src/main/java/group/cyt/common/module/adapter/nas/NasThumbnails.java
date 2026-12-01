package group.cyt.common.module.adapter.nas;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Generates small thumbnails after the gateway has authorized every requested object. */
final class NasThumbnails {
  static final int MAX_KEYS = 20;
  static final int MAX_SOURCE_BYTES = 12 * 1024 * 1024;
  private static final int CACHE_SIZE = 128;
  private static final Set<String> IMAGES = Set.of("png", "jpg", "jpeg", "webp", "gif", "bmp");
  private static final Set<String> VIDEOS = Set.of("mp4", "mov", "m4v", "webm", "mkv", "avi");

  record Source(long size, String contentType, String etag) {
    String version() {
      return normalizeEtag(etag);
    }
  }

  static String normalizeEtag(String value) {
    return value.replace("\"", "");
  }

  record Scope(String system, URI endpoint, String bucket, String accessKey) {}
  private record CacheKey(Scope scope, String key, Source source, int edge) {}
  private record Rendered(String kind, NasThumbnailRenderer.Preview preview) {}

  interface ObjectReader {
    Source head(String key, double timeout);

    byte[] get(String key, Source source, double timeout);
  }

  private final Semaphore slots = new Semaphore(4);
  private final Map<CacheKey, Rendered> cached =
      Collections.synchronizedMap(new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<CacheKey, Rendered> entry) {
          return size() > CACHE_SIZE;
        }
      });

  Object list(Map<String, Object> params, Scope scope, ObjectReader reader, NasFileStation fileStation) {
    List<String> keys = keys(params);
    int edge = edge(params);
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
    var byKey = new LinkedHashMap<String, Map<String, Object>>();
    var items = keys.stream()
        .map(key -> byKey.computeIfAbsent(key, name -> item(scope, name, edge, reader, fileStation, deadline)))
        .toList();
    return response(scope.bucket(), edge, items);
  }

  static Object mock(Map<String, Object> params) {
    List<String> keys = keys(params);
    int edge = edge(params);
    String bucket = JsonUtils.str(params, "bucket");
    if (bucket.isBlank()) bucket = "cyt-training";
    var preview = mockPreview(edge);
    var items = keys.stream().map(key -> {
      String kind = kind(key, "");
      return kind.equals("other")
          ? unavailable(key, kind, "unsupported", "unsupported_format", false)
          : ready(key, kind, preview, "");
    }).toList();
    return response(bucket, edge, items);
  }

  private Map<String, Object> item(Scope scope, String key, int edge, ObjectReader reader,
      NasFileStation fileStation, long deadline) {
    String kind = kind(key, "");
    if (!slots.tryAcquire()) return unavailable(key, kind, "failed", "preview_busy", true);
    try {
      Source source = reader.head(key, timeout(deadline));
      kind = kind(key, source.contentType());
      if (kind.equals("other")) return unavailable(key, kind, "unsupported", "unsupported_format", false);
      if (source.size() < 1) return unavailable(key, kind, "failed", "invalid_source_size", false);
      String nativePath = fileStation == null ? null : fileStation.path(key);
      var cacheKey = source.version().isBlank() || nativePath != null ? null : new CacheKey(scope, key, source, edge);
      var rendered = cacheKey == null ? null : cached.get(cacheKey);
      if (rendered == null) {
        byte[] bytes = null;
        if (nativePath != null && !source.version().isBlank()) {
          String digest = source.version();
          if (!digest.matches("(?i)[0-9a-f]{32}")) {
            if (source.size() <= MAX_SOURCE_BYTES) {
              bytes = read(key, source, reader, deadline);
              digest = md5(bytes);
            } else digest = "";
          }
          if (!digest.isEmpty()) {
            var nativePreview = fileStation.preview(nativePath, edge, digest, deadline);
            if (nativePreview != null) return ready(key, kind, nativePreview, source.version());
          }
        }
        if (source.size() > MAX_SOURCE_BYTES)
          return unavailable(key, kind, "too_large", "source_size_limit", false);
        if (bytes == null) bytes = read(key, source, reader, deadline);
        if (NasThumbnailRenderer.videoContainer(bytes)) {
          kind = "video";
          rendered = new Rendered(kind, NasThumbnailRenderer.video(bytes, edge, deadline));
        } else {
          rendered = new Rendered("image", NasThumbnailRenderer.image(bytes, edge));
        }
        if (cacheKey != null) cached.put(cacheKey, rendered);
      }
      return ready(key, rendered.kind(), rendered.preview(), source.version());
    } catch (NasThumbnailRenderer.Unavailable e) {
      return switch (e.reason) {
        case "unsupported_format", "invalid_or_unsupported_video" ->
            unavailable(key, kind, "unsupported", e.reason, false);
        case "pixel_limit", "preview_size_limit" ->
            unavailable(key, kind, "too_large", e.reason, false);
        default -> unavailable(key, kind, "failed", e.reason, e.reason.equals("preview_timeout"));
      };
    } catch (GatewayException e) {
      if ("UPSTREAM_HTTP_404".equals(e.code))
        return unavailable(key, kind, "not_found", "object_not_found", false);
      if ("UPSTREAM_HTTP_412".equals(e.code))
        return unavailable(key, kind, "failed", "object_changed", true);
      if ("UPSTREAM_RESPONSE_TOO_LARGE".equals(e.code))
        return unavailable(key, kind, "too_large", "source_size_limit", false);
      return unavailable(key, kind, "failed", e.code == null ? e.type : e.code, e.retryable);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return unavailable(key, kind, "failed", "preview_timeout", true);
    } catch (IOException | RuntimeException e) {
      return unavailable(key, kind, "failed", "invalid_media", false);
    } finally {
      slots.release();
    }
  }

  private static byte[] read(String key, Source source, ObjectReader reader, long deadline) {
    byte[] bytes = reader.get(key, source, timeout(deadline));
    if (bytes.length != source.size())
      throw new GatewayException(412, "object_changed", "读取缩略图时对象已更新", true).code("UPSTREAM_HTTP_412");
    return bytes;
  }

  private static String md5(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static double timeout(long deadline) {
    double remaining = (deadline - System.nanoTime()) / 1_000_000_000.0;
    if (remaining < 1 || Thread.currentThread().isInterrupted())
      throw new GatewayException(504, "upstream_timeout", "缩略图批次已到执行时限", true).code("preview_timeout");
    return Math.min(5, remaining);
  }

  private static String kind(String key, String contentType) {
    String type = contentType.toLowerCase(Locale.ROOT);
    String extension = key.substring(key.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    if (type.startsWith("video/") || VIDEOS.contains(extension)) return "video";
    if (type.startsWith("image/") || IMAGES.contains(extension)) return "image";
    return "other";
  }

  private static List<String> keys(Map<String, Object> params) {
    var keys = JsonUtils.list(params.get("keys"));
    if (keys.isEmpty() || keys.size() > MAX_KEYS)
      throw GatewayException.invalid("keys 必须包含 1–20 个文件键");
    return keys.stream().map(value -> {
      if (!(value instanceof String key)) throw GatewayException.invalid("keys 必须为字符串数组");
      return NasAdapter.validKey(key);
    }).toList();
  }

  private static int edge(Map<String, Object> params) {
    int edge = JsonUtils.integer(params.get("size"), 160);
    if (edge < 64 || edge > 320) throw GatewayException.invalid("size 必须为 64–320 像素");
    return edge;
  }

  private static Object response(String bucket, int edge, List<Map<String, Object>> items) {
    long ready = items.stream().filter(item -> "ready".equals(item.get("status"))).count();
    return JsonUtils.obj("bucket", bucket, "size", edge, "items", items,
        "total", items.size(), "ready", ready, "unavailable", items.size() - ready);
  }

  private static Map<String, Object> ready(String key, String kind, NasThumbnailRenderer.Preview preview,
      String etag) {
    return JsonUtils.obj("key", key, "media_type", kind, "status", "ready",
        "thumbnail_url", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(preview.jpeg()),
        "width", preview.width(), "height", preview.height(), "source_etag", etag.isBlank() ? null : etag);
  }

  private static Map<String, Object> unavailable(String key, String kind, String status, String reason,
      boolean retryable) {
    return JsonUtils.obj("key", key, "media_type", kind, "status", status,
        "thumbnail_url", null, "reason", reason, "retryable", retryable, "source_etag", null);
  }

  private static NasThumbnailRenderer.Preview mockPreview(int edge) {
    try {
      return NasThumbnailRenderer.resize(new BufferedImage(48, 32, BufferedImage.TYPE_INT_RGB), edge, 48, 32);
    } catch (IOException | NasThumbnailRenderer.Unavailable e) {
      throw new IllegalStateException("Could not create fixture thumbnail", e);
    }
  }
}
