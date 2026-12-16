package group.cyt.common.module.adapter.nas;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import javax.imageio.ImageIO;
import okhttp3.MediaType;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

class NasSharesTest {
  private static final String ORIGIN = "https://fixture-dsm.example";
  private static final String ROOT = "/photo/rd";
  private static final String IMAGE = "白底 图.png";
  private static final String FOLDER = "空目录";
  private static final Map<String, Object> LIST = Map.of("share", "materials", "page_size", 1);

  @Test
  void listsLivePagesAndAppliesOverwritesAndDeletesToPreviewsAndDownloads() throws Exception {
    var dsm = new Fixture();
    byte[] original = png(Color.RED);
    dsm.files.put(ROOT + "/" + IMAGE, original);
    var first = JsonUtils.tree(dsm.list(LIST));
    assertEquals(IMAGE, first.at("/items/0/path").asText());
    assertEquals("file", first.at("/items/0/type").asText());
    assertEquals(1, first.at("/page/next_offset").asInt());
    assertEquals(original.length, first.at("/items/0/size_bytes").asInt());
    assertEquals("2026-12-01T08:00:00Z", first.at("/items/0/last_modified").asText());
    assertFalse(first.toString().contains(ROOT));
    verify(dsm.http, never()).openForm(any(), anyMap(), any(), anyDouble());
    var second = JsonUtils.tree(dsm.list(Map.of("share", "materials", "offset", 1, "page_size", 1)));
    assertEquals("directory", second.at("/items/0/type").asText());
    assertEquals(FOLDER, second.at("/items/0/path").asText());
    assertFalse(second.at("/page/has_more").asBoolean());

    var before = JsonUtils.tree(dsm.thumbs(List.of(IMAGE, IMAGE)));
    assertEquals("ready", before.at("/items/0/status").asText());
    assertEquals(version(original), before.at("/items/0/source_version").asText());
    assertEquals(before.at("/items/0"), before.at("/items/1"));
    assertEquals(1, dsm.downloads.get(), "a repeated path should not be downloaded twice");

    byte[] replaced = png(Color.BLUE);
    dsm.files.put(ROOT + "/" + IMAGE, replaced);
    var after = JsonUtils.tree(dsm.thumbs(List.of(IMAGE)));
    assertEquals(version(replaced), after.at("/items/0/source_version").asText());
    assertNotEquals(before.at("/items/0/thumbnail_url"), after.at("/items/0/thumbnail_url"));

    var response = new MockHttpServletResponse();
    dsm.adapter.downloadShare(Map.of("share", "materials", "path", IMAGE), "rd", response);
    assertEquals("application/octet-stream", response.getContentType());
    assertArrayEquals(replaced, response.getContentAsByteArray());
    assertTrue(response.getHeader("Content-Disposition").startsWith("attachment"));
    assertEquals(version(response.getContentAsByteArray()), after.at("/items/0/source_version").asText());

    dsm.files.remove(ROOT + "/" + IMAGE);
    var afterDelete = JsonUtils.tree(dsm.list(LIST));
    assertEquals(FOLDER, afterDelete.at("/items/0/path").asText());
    assertEquals("not_found", JsonUtils.tree(dsm.thumbs(List.of(IMAGE))).at("/items/0/status").asText());
    assertEquals(404, assertThrows(GatewayException.class, () -> dsm.adapter.downloadShare(
        Map.of("share", "materials", "path", IMAGE), "rd", new MockHttpServletResponse())).status);
    assertEquals(422, assertThrows(GatewayException.class, () -> dsm.adapter.downloadShare(
        Map.of("share", "materials", "path", FOLDER), "rd", new MockHttpServletResponse())).status);
  }

  @Test
  void enforcesCallerScopeAndRejectsAnInvalidBatchBeforeContactingFileStation() {
    var dsm = new Fixture();
    assertEquals(403, assertThrows(GatewayException.class, () ->
        dsm.list(Map.of("share", "other"))).status);
    for (String path : List.of("../private", "/photo/rd", "one/../private", "one\\private", "%2e%2e/private")) {
      assertEquals(422, assertThrows(GatewayException.class, () ->
          dsm.thumbs(List.of(IMAGE, path))).status);
    }
    assertEquals(503, assertThrows(GatewayException.class, () ->
        dsm.adapter.invoke(dsm.registry.get("nas.shares.list"), LIST, "cs")).status);
    verifyNoInteractions(dsm.http);
  }

  @Test
  void distinguishesFileStationPermissionErrorsFromMissingFiles() {
    var dsm = new Fixture();
    assertEquals(403, assertThrows(GatewayException.class, () ->
        dsm.list(Map.of("share", "materials", "path", "restricted"))).status);
    var thumbnails = JsonUtils.tree(dsm.thumbs(List.of("restricted/cover.png", "missing.png")));
    assertEquals("forbidden", thumbnails.at("/items/0/status").asText());
    assertEquals("not_found", thumbnails.at("/items/1/status").asText());
    assertEquals(403, assertThrows(GatewayException.class, () -> dsm.adapter.downloadShare(
        Map.of("share", "materials", "path", "restricted/cover.png"), "rd", new MockHttpServletResponse())).status);
  }

  private static byte[] png(Color color) throws Exception {
    var image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB);
    var graphics = image.createGraphics();
    graphics.setColor(color);
    graphics.fillRect(0, 0, image.getWidth(), image.getHeight());
    graphics.dispose();
    var output = new ByteArrayOutputStream();
    ImageIO.write(image, "png", output);
    return output.toByteArray();
  }

  private static String version(byte[] source) throws Exception {
    return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
  }

  private static Map<String, String> form(byte[] data) {
    return Arrays.stream(new String(data, StandardCharsets.UTF_8).split("&"))
        .map(pair -> pair.split("=", 2))
        .collect(Collectors.toMap(pair -> pair[0], pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)));
  }

  private static Map<String, Object> ok(Map<String, Object> data) {
    return Map.of("success", true, "data", data);
  }

  private static Map<String, Object> error(int code) {
    return Map.of("success", false, "error", Map.of("code", code));
  }

  private static class Fixture {
    final Map<String, byte[]> files = new LinkedHashMap<>();
    final AtomicInteger downloads = new AtomicInteger();
    final UpstreamHttp http = mock(UpstreamHttp.class);
    final OperationRegistry registry = new OperationRegistry(null);
    final NasAdapter adapter;

    Fixture() {
      var credentials = mock(CredentialService.class);
      when(credentials.raw("NAS_FILESTATION_RD_SHARES")).thenReturn("""
          {"endpoint":"https://fixture-dsm.example","account":"rd-reader","password":"fixture",
           "shares":{"materials":"/photo/rd"}}
          """);

      when(http.quietExchange(eq("GET"), startsWith(ORIGIN + "/webapi/query.cgi"), anyMap(), isNull(), anyDouble()))
          .thenReturn(json(ok(Map.of("SYNO.API.Auth", Map.of("path", "auth.cgi", "maxVersion", 7),
              NasFileStation.LIST, Map.of("path", "entry.cgi", "maxVersion", 2),
              NasFileStation.DOWNLOAD, Map.of("path", "entry.cgi", "maxVersion", 2)))));
      when(http.quietExchange(eq("POST"), startsWith(ORIGIN + "/webapi/"), anyMap(), any(), anyDouble()))
          .thenAnswer(call -> {
            var params = form(call.getArgument(3));
            return json(switch (params.get("method")) {
              case "login" -> {
                assertEquals("rd-reader", params.get("account"));
                yield ok(Map.of("sid", "read-session"));
              }
              case "logout" -> ok(Map.of());
              case "getinfo" -> {
                String path = downloadPath(params);
                if (path.contains("/restricted/")) yield ok(Map.of("files", List.of(Map.of("path", path, "code", 407))));
                if (path.endsWith("/" + FOLDER)) yield ok(Map.of("files", List.of(Map.of("path", path, "isdir", true))));
                yield files.containsKey(path) ? ok(Map.of("files", List.of(Map.of("path", path, "isdir", false))))
                    : error(408);
              }
              case "list" -> {
                String path = (String) JsonUtils.parse(params.get("folder_path"));
                if (path.endsWith("/restricted")) yield error(407);
                assertEquals(ROOT, path);
                int offset = Integer.parseInt(params.get("offset"));
                int limit = Integer.parseInt(params.get("limit"));
                var entries = new java.util.ArrayList<Map<String, Object>>();
                files.forEach((file, body) -> entries.add(Map.of("path", file, "name", IMAGE, "isdir", false,
                    "additional", Map.of("size", body.length, "time", Map.of("mtime", 1796112000L)))));
                entries.add(Map.of("path", ROOT + "/" + FOLDER, "name", FOLDER, "isdir", true));
                yield ok(Map.of("offset", offset, "total", entries.size(),
                    "files", entries.stream().skip(offset).limit(limit).toList()));
              }
              default -> throw new AssertionError(params.get("method"));
            });
          });
      when(http.openForm(eq(ORIGIN + "/webapi/entry.cgi"), anyMap(), any(), anyDouble()))
          .thenAnswer(call -> {
            var params = form(call.getArgument(2));
            assertEquals(NasFileStation.DOWNLOAD, params.get("api"));
            assertEquals("read-session", params.get("_sid"));
            assertEquals("download", JsonUtils.parse(params.get("mode")));
            String path = downloadPath(params);
            byte[] file = files.get(path);
            var response = new Response.Builder().request(new Request.Builder().url(ORIGIN).build())
                .protocol(Protocol.HTTP_1_1).code(200).message("OK");
            if (file == null) return response.header("Content-Type", "application/json")
                .body(ResponseBody.create(JsonUtils.write(error(path.contains("/restricted/") ? 407 : 408)),
                    MediaType.get("application/json"))).build();
            downloads.incrementAndGet();
            return response.header("Content-Type", "application/octet-stream")
                .header("Content-Disposition", "attachment")
                .body(ResponseBody.create(file, MediaType.get("application/octet-stream"))).build();
          });
      adapter = new NasAdapter(credentials, http);
    }

    Object list(Map<String, Object> params) {
      return adapter.invoke(registry.get("nas.shares.list"), params, "rd");
    }

    Object thumbs(List<String> paths) {
      return adapter.invoke(registry.get("nas.shares.thumbnails"), Map.of("share", "materials", "paths", paths), "rd");
    }

    private static String downloadPath(Map<String, String> params) {
      return (String) JsonUtils.list(JsonUtils.parse(params.get("path"))).getFirst();
    }

    private static UpstreamHttp.ResponseData json(Map<String, Object> payload) {
      return new UpstreamHttp.ResponseData(200, Map.of(), JsonUtils.write(payload).getBytes(StandardCharsets.UTF_8));
    }
  }
}
