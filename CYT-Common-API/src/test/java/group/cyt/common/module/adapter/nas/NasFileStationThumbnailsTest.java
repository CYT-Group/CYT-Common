package group.cyt.common.module.adapter.nas;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;

class NasFileStationThumbnailsTest {
  private static final String ETAG = "e776b54b312e5349af7cdf0c05d07edb";
  private static final String MP4_ETAG = "e776b54b312e5349af7cdf0c05d07eda-2";
  private static final String VIDEO_MD5 = "346ac1aa0deb0d7c2192def0e3c90a2a";
  private static final String HOST = "https://fixture-dsm.example";

  @Test
  void takesMappedThumbnailsAndReturnsTheMinioVersionWithoutSwitchingOnDenial() throws Exception {
    byte[] minio = png(Color.RED);
    byte[] nativeImage = png(Color.BLUE);
    String downloadedMd5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(minio));
    var credentials = mock(CredentialService.class);
    when(credentials.required("NAS_MINIO_ENDPOINT", "rd")).thenReturn("https://fixture-s3.example");
    when(credentials.required("NAS_MINIO_ACCESS_KEY", "rd")).thenReturn("s3-account");
    when(credentials.required("NAS_MINIO_SECRET_KEY", "rd")).thenReturn("s3-password");
    when(credentials.resolve("NAS_MINIO_REGION", "rd")).thenReturn("");
    when(credentials.raw("NAS_FILESTATION_RD_THUMBNAILS")).thenReturn("""
        {"endpoint":"https://fixture-dsm.example","account":"rd-read","password":"fixture",
         "mounts":[{"bucket":"materials","prefix":"rd/","root":"/photo/rd"}]}
        """);

    var http = mock(UpstreamHttp.class);
    var downloads = new HashSet<String>();
    when(http.exchange(anyString(), anyString(), anyMap(), nullable(byte[].class), anyDouble(), isNull()))
        .thenAnswer(call -> {
          String method = call.getArgument(0);
          String path = URI.create(call.getArgument(1)).getPath();
          boolean mp4 = path.endsWith(".mp4");
          String etag = path.endsWith("multipart.mp4") ? MP4_ETAG : mp4 ? VIDEO_MD5 : ETAG;
          String rawEtag = '"' + etag + '"';
          if ("HEAD".equals(method))
            return new UpstreamHttp.ResponseData(200, Map.of(
                "ETag", rawEtag, "Content-Length", Integer.toString(minio.length),
                "Content-Type", mp4 ? "video/mp4" : "image/png"), new byte[0]);
          downloads.add(path);
          Map<String, String> headers = call.getArgument(2);
          assertEquals(rawEtag, headers.get("if-match"));
          return new UpstreamHttp.ResponseData(206, Map.of("ETag", rawEtag), minio);
        });

    var thumbCalls = new HashSet<String>();
    var checks = new HashMap<String, Integer>();
    var logins = new AtomicInteger();
    var logouts = new AtomicInteger();
    when(http.quietExchange(eq("GET"), startsWith(HOST + "/webapi/query.cgi?api=SYNO.API.Info"),
        anyMap(), isNull(), anyDouble())).thenReturn(json(ok(Map.of(
            "SYNO.API.Auth", Map.of("path", "auth.cgi", "maxVersion", 7),
            "SYNO.FileStation.Thumb", Map.of("path", "entry.cgi", "maxVersion", 2),
            "SYNO.FileStation.MD5", Map.of("path", "entry.cgi", "maxVersion", 2)))));
    when(http.quietExchange(eq("POST"), startsWith(HOST + "/webapi/"), anyMap(), any(), anyDouble()))
        .thenAnswer(call -> {
          var params = form(call.getArgument(3));
          String api = params.get("api");
          String method = params.get("method");
          if (method.equals("login")) {
            logins.incrementAndGet();
            assertEquals("rd-read", params.get("account"));
            assertEquals("FileStation", params.get("session"));
            return json(ok(Map.of("sid", "fixture-sid")));
          }
          assertEquals("fixture-sid", params.get("_sid"));
          if (method.equals("logout")) {
            logouts.incrementAndGet();
            return json(ok(Map.of()));
          }
          if (method.equals("start")) {
            String path = (String) JsonUtils.parse(params.get("file_path"));
            if (path.endsWith("denied.png")) return json(Map.of("success", false, "error", Map.of("code", 407)));
            return json(ok(Map.of("taskid", path)));
          }
          if (method.equals("status")) {
            String path = (String) JsonUtils.parse(params.get("taskid"));
            int read = checks.merge(path, 1, Integer::sum);
            String md5 = path.endsWith("multipart.mp4") ? downloadedMd5 : path.endsWith(".mp4") ? VIDEO_MD5 : ETAG;
            if (path.endsWith("changed.png") && read > 1) md5 = "00000000000000000000000000000000";
            return json(ok(Map.of("finished", true, "md5", md5)));
          }
          assertEquals("SYNO.FileStation.Thumb", api);
          assertEquals("2", params.get("version"));
          assertEquals("medium", params.get("size"));
          String path = (String) JsonUtils.parse(params.get("path"));
          thumbCalls.add(path);
          return new UpstreamHttp.ResponseData(200, Map.of("Content-Type", "image/png"), nativeImage);
        });

    var adapter = new NasAdapter(credentials, http);
    var op = new OperationRegistry(null).get("nas.objects.thumbnails");
    var rows = JsonUtils.tree(adapter.invoke(op, Map.of("bucket", "materials", "keys",
        List.of("rd/产品 图.png", "rd/demo.mp4", "rd/changed.png", "rd/denied.png",
            "minio/fallback.png", "rd/multipart.mp4")), "rd"))
        .path("items");

    assertEquals(Set.of("/photo/rd/产品 图.png", "/photo/rd/demo.mp4", "/photo/rd/changed.png",
        "/photo/rd/multipart.mp4"), thumbCalls);
    assertEquals(Set.of("/materials/rd/changed.png", "/materials/minio/fallback.png",
        "/materials/rd/multipart.mp4"), downloads);
    assertEquals(1, logins.get());
    assertEquals(1, logouts.get());
    assertEquals(ETAG, rows.get(0).path("source_etag").asText());
    assertEquals(VIDEO_MD5, rows.get(1).path("source_etag").asText());
    assertEquals("video", rows.get(1).path("media_type").asText());
    assertTrue(color(rows.get(0).path("thumbnail_url").asText()).getBlue() > 230);
    assertTrue(color(rows.get(2).path("thumbnail_url").asText()).getRed() > 230);
    assertEquals(ETAG, rows.get(2).path("source_etag").asText());
    assertEquals("failed", rows.get(3).path("status").asText());
    assertEquals("FILE_STATION_FORBIDDEN", rows.get(3).path("reason").asText());
    assertTrue(rows.get(3).path("source_etag").isNull());
    assertEquals(ETAG, rows.get(4).path("source_etag").asText());
    assertEquals(MP4_ETAG, rows.get(5).path("source_etag").asText());
    assertTrue(color(rows.get(5).path("thumbnail_url").asText()).getBlue() > 230);
  }

  private static Map<String, Object> ok(Map<String, Object> data) {
    return Map.of("success", true, "data", data);
  }

  private static UpstreamHttp.ResponseData json(Object body) {
    return new UpstreamHttp.ResponseData(200, Map.of("Content-Type", "application/json"),
        JsonUtils.write(body).getBytes(StandardCharsets.UTF_8));
  }

  private static Map<String, String> form(byte[] body) {
    var fields = new HashMap<String, String>();
    for (String entry : new String(body, StandardCharsets.UTF_8).split("&")) {
      String[] pair = entry.split("=", 2);
      fields.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8), URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
    }
    return fields;
  }

  private static byte[] png(Color color) throws Exception {
    var image = new BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB);
    var graphics = image.createGraphics();
    graphics.setColor(color);
    graphics.fillRect(0, 0, 200, 100);
    graphics.dispose();
    var out = new ByteArrayOutputStream();
    ImageIO.write(image, "png", out);
    return out.toByteArray();
  }

  private static Color color(String payload) throws Exception {
    return new Color(ImageIO.read(new ByteArrayInputStream(
        Base64.getDecoder().decode(payload.split(",", 2)[1]))).getRGB(12, 12));
  }
}
