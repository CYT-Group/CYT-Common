package group.cyt.common.module.adapter.nas;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.gateway.service.CallLogService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NasThumbnailsTest {
  private static final String OPERATION = "nas.objects.thumbnails";
  private static final String BUCKET = "fixture-bucket";

  @Test
  void resizesOneBatchInOrderAndRevalidatesCachedObjectsBeforeReuse() throws Exception {
    var image = new BufferedImage(640, 320, BufferedImage.TYPE_INT_RGB);
    var graphics = image.createGraphics();
    graphics.setColor(Color.BLUE);
    graphics.fillRect(0, 0, 640, 320);
    graphics.dispose();
    var png = new ByteArrayOutputStream();
    ImageIO.write(image, "png", png);
    byte[] body = png.toByteArray();
    AtomicInteger downloads = new AtomicInteger();
    AtomicInteger version = new AtomicInteger(1);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/storage/" + BUCKET + "/",
        exchange -> {
          try (exchange) {
            String key = exchange.getRequestURI().getPath();
            String etag = "\"" + version.get() + "\"";
            if (key.endsWith("missing.png")) {
              exchange.sendResponseHeaders(404, -1);
              return;
            }
            if (exchange.getRequestMethod().equals("HEAD")) {
              exchange.getResponseHeaders().set("ETag", etag);
              exchange.getResponseHeaders().set("Content-Type", key.endsWith("pdf")
                  ? "application/pdf" : "application/octet-stream");
              int size = key.endsWith("big.mp4") ? NasThumbnails.MAX_SOURCE_BYTES + 1 : body.length;
              exchange.getResponseHeaders().set("Content-Length", Integer.toString(size));
              exchange.sendResponseHeaders(200, -1);
              return;
            }
            downloads.incrementAndGet();
            if (!key.endsWith("白底 图.jpg")
                || !etag.equals(exchange.getRequestHeaders().getFirst("If-Match"))
                || !("bytes=0-" + (body.length - 1)).equals(exchange.getRequestHeaders().getFirst("Range"))) {
              exchange.sendResponseHeaders(412, -1);
              return;
            }
            exchange.sendResponseHeaders(206, body.length);
            exchange.getResponseBody().write(body);
          }
        });
    server.start();
    try {
      var credentials = mock(CredentialService.class);
      when(credentials.required("NAS_MINIO_ENDPOINT", "assets"))
          .thenReturn("http://127.0.0.1:" + server.getAddress().getPort() + "/storage");
      when(credentials.required("NAS_MINIO_ACCESS_KEY", "assets")).thenReturn("test-access");
      when(credentials.required("NAS_MINIO_SECRET_KEY", "assets")).thenReturn("test-secret");
      when(credentials.resolve("NAS_MINIO_REGION", "assets")).thenReturn("");
      var adapter = new NasAdapter(credentials, new UpstreamHttp());
      var op = new OperationRegistry(mock(GatewayStore.class)).get(OPERATION);
      var keys = List.of("sku/白底 图.jpg", "sku/missing.png", "sku/plan.pdf", "sku/big.mp4", "sku/白底 图.jpg");
      var params = Map.<String, Object>of("bucket", BUCKET, "keys", keys, "size", 160);
      var result = JsonUtils.tree(adapter.invoke(op, params, "assets"));
      var items = result.path("items");
      assertEquals(keys, JsonUtils.list(JsonUtils.parse(items.toString())).stream()
          .map(item -> JsonUtils.str(JsonUtils.map(item), "key")).toList());
      assertEquals("1", items.get(0).path("source_etag").asText());
      assertTrue(items.get(1).path("source_etag").isNull());
      assertEquals(5, result.path("total").asInt());
      assertEquals(2, result.path("ready").asInt());
      assertEquals(3, result.path("unavailable").asInt());
      assertEquals("not_found", items.get(1).path("status").asText());
      assertEquals("unsupported", items.get(2).path("status").asText());
      assertEquals("too_large", items.get(3).path("status").asText());
      assertEquals("video", items.get(3).path("media_type").asText());
      assertEquals(items.get(0), items.get(4));
      assertEquals(1, downloads.get());
      String url = items.get(0).path("thumbnail_url").asText();
      assertTrue(url.startsWith("data:image/jpeg;base64,"));
      var thumbnail = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(url.split(",", 2)[1])));
      assertEquals(160, thumbnail.getWidth());
      assertEquals(80, thumbnail.getHeight());
      var logs = new CallLogService(mock(GatewayStore.class));
      assertEquals("[redacted]", JsonUtils.tree(logs.redact(JsonUtils.parse(result.toString())))
          .at("/items/0/thumbnail_url").asText());

      assertEquals(result, JsonUtils.tree(adapter.invoke(op, params, "assets")));
      assertEquals(1, downloads.get());
      version.incrementAndGet();
      var newer = JsonUtils.tree(adapter.invoke(op, params, "assets")).path("items");
      assertEquals("2", newer.get(0).path("source_etag").asText());
      assertEquals("2", newer.get(4).path("source_etag").asText());
      assertEquals(2, downloads.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void decodesWebpAndPreservesTheImageAspectRatio() throws Exception {
    byte[] webp = Base64.getDecoder().decode(
        "UklGRmQAAABXRUJQVlA4IFgAAADQBQCdASqgAFAAPpFIoUylpCMiIKgAsBIJaW7hc+AAZKpiL/7J9HF4i/+WNiLywDXU3uIvK7gAAP7+1av//3OB//s4H/+zgfx1/+vVLXJ1QN5fAoAAAAAA");
    var preview = NasThumbnailRenderer.image(webp, 80);
    assertEquals(80, preview.width());
    assertEquals(40, preview.height());
    var jpeg = ImageIO.read(new ByteArrayInputStream(preview.jpeg()));
    assertTrue(new Color(jpeg.getRGB(10, 10)).getBlue() >= 220);
  }

  @Test
  void extractsVideoFirstFrameWhenFfmpegIsInstalled(@TempDir Path temp) throws Exception {
    Path source = temp.resolve("cover.mp4");
    Process process;
    try {
      process = new ProcessBuilder("ffmpeg", "-v", "error", "-nostdin", "-y",
          "-f", "lavfi", "-i", "color=c=blue:s=320x180:r=1",
          "-frames:v", "1", "-threads", "1", "-c:v", "mpeg4", source.toString())
          .redirectOutput(ProcessBuilder.Redirect.DISCARD)
          .redirectError(ProcessBuilder.Redirect.DISCARD)
          .start();
    } catch (IOException e) {
      assumeTrue(false, "FFmpeg is not installed");
      return;
    }
    try {
      assertTrue(process.waitFor(10, TimeUnit.SECONDS));
      assertEquals(0, process.exitValue());
      var preview = NasThumbnailRenderer.video(
          Files.readAllBytes(source), 160, System.nanoTime() + TimeUnit.SECONDS.toNanos(8));
      assertEquals(160, preview.width());
      assertEquals(90, preview.height());
      var image = ImageIO.read(new ByteArrayInputStream(preview.jpeg()));
      assertEquals(160, image.getWidth());
      assertTrue(new Color(image.getRGB(40, 40)).getBlue() >= 220);
    } finally {
      if (process.isAlive()) process.destroyForcibly();
    }
  }
}
