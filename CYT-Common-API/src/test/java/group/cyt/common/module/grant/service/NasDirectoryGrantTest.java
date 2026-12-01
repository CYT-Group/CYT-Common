package group.cyt.common.module.grant.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.util.*;
import org.junit.jupiter.api.Test;

class NasDirectoryGrantTest {
  private static final String B = "test-bucket", P = "qa/dir/", S = "nasdir_test";

  @Test void copyChecksBothResourcesAndCanonicalPaths() {
    var args = new HashMap<String,Object>(Map.of("source_bucket", B, "dest_bucket", B,
        "source_key", P + "a.docx", "dest_key", P + "archive/b"));
    assertTrue(NasDirectoryGrant.permits("nas.objects.copy", B, P, args));
    for (String field : List.of("source_bucket", "dest_bucket", "source_key", "dest_key")) {
      var bad = new HashMap<>(args);
      bad.put(field, "outside");
      assertFalse(NasDirectoryGrant.permits("nas.objects.copy", B, P, bad));
    }
    for (String key : List.of("qa/dir2/a", P+"../other", P+"%2e/file", P+"./file", P+"a\\b", P+"/a", P)) {
      assertFalse(NasDirectoryGrant.permits("nas.objects.upload", B, P, Map.of("bucket", B, "key", key)));
    }
    assertFalse(NasDirectoryGrant.permits("nas.objects.presign_get", B, P,
        Map.of("bucket", B, "keys", List.of(P+"one", "outside"))));
    assertFalse(NasDirectoryGrant.permits("nas.objects.presign_put", B, P, Map.of("bucket", B, "key", P+"one")));
    assertFalse(NasDirectoryGrant.permits("nas.objects.list", B, P, Map.of("bucket", B, "prefix", "qa/dir")));
  }

  @Test void realCallerKeyAndExactActiveGrantRequired() {
    var store = mock(GatewayStore.class);
    var registry = new OperationRegistry(store);
    var auth = new AuthorizationService(store, registry);
    var op = registry.get("nas.objects.upload");
    var valid = Map.<String,Object>of("bucket", B, "key", P + "file");
    var grant = Map.<String,Object>of("system", S, "operation_pattern", op.key(), "effect", "scoped", "scope_bucket", B, "scope_prefix", P);
    String sql = "SELECT * FROM gateway_grant WHERE system=?";
    when(store.rows(sql,S)).thenReturn(List.of(grant));
    assertDoesNotThrow(() -> auth.checkDirectory(S, op, valid, "42"));
    assertThrows(GatewayException.class, () -> auth.checkDirectory(S, op, valid, ""));
    assertThrows(GatewayException.class, () -> auth.check(S, op));
    assertThrows(GatewayException.class, () -> auth.checkDirectory(S, op, Map.of("bucket", B,"key","outside"), "42"));
    when(store.rows(sql,S)).thenReturn(List.of(grant, Map.of("operation_pattern", "nas.*", "effect", "deny")));
    assertThrows(GatewayException.class, () -> auth.checkDirectory(S, op, valid, "42"));
    var expired = new HashMap<>(grant);
    expired.put("expires_at","2000-01-01T00:00:00Z");
    when(store.rows(sql,S)).thenReturn(List.of(expired));
    assertThrows(GatewayException.class, () -> auth.checkDirectory(S, op, valid, "42"));
  }

  @Test
  void allThumbnailKeysMustBeInsideTheAuthorizedDirectory() {
    String op = "nas.objects.thumbnails";
    assertTrue(NasDirectoryGrant.permits(op, B, P,
        Map.of("bucket", B, "keys", List.of(P + "图.png", P + "nested/video.mp4"))));
    assertFalse(NasDirectoryGrant.permits(op, B, P,
        Map.of("bucket", B, "keys", List.of(P + "图.png", "qa/dir2/image.png"))));
    assertFalse(NasDirectoryGrant.permits(op, B, P,
        Map.of("bucket", B, "keys", List.of(P + "../image.png"))));
    assertFalse(NasDirectoryGrant.permits(op, B, P,
        Map.of("bucket", "other-bucket", "keys", List.of(P + "图.png"))));
  }

  @Test
  void matrixDistinguishesDirectoryCallersFromOrdinaryAdminSimulation() {
    var store = mock(GatewayStore.class);
    when(store.rows("SELECT key,display_name FROM gateway_system WHERE enabled=true ORDER BY id"))
        .thenReturn(List.of(Map.of("key", S), Map.of("key", "oa")));
    when(store.rows("SELECT * FROM gateway_grant"))
        .thenReturn(List.of(
            Map.of("system", S, "operation_pattern", "nas.objects.list", "effect", "scoped"),
            Map.of("system", "oa", "operation_pattern", "wecom.directory.search_users", "effect", "allow")));
    var auth = new AuthorizationService(store, new OperationRegistry(store));

    var callers = JsonUtils.tree(auth.matrix()).path("systems");
    assertFalse(callers.get(0).path("admin_simulation_supported").asBoolean(true));
    assertEquals("nas.objects.list", callers.get(0).path("allowed").get(0).asText());
    assertTrue(callers.get(1).path("admin_simulation_supported").asBoolean(false));
    assertEquals("wecom.directory.search_users", callers.get(1).path("allowed").get(0).asText());
  }
}
