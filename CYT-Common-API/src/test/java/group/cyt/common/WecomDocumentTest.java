package group.cyt.common;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.support.TokenCache;
import group.cyt.common.module.adapter.wecom.WecomAdapter;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WecomDocumentTest {
  private final OperationRegistry registry = new OperationRegistry(null);
  private final CredentialService credentials = mock(CredentialService.class);
  private final UpstreamHttp http = mock(UpstreamHttp.class);
  private final WecomAdapter adapter = new WecomAdapter(credentials, http, new TokenCache(), registry);

  @Test void limitsEachCreationToOneAdminAndNeverForwardsPortalCredentials() {
    var op = registry.get("wecom.wedoc.create_doc");
    assertTrue(op.sensitive() && op.idempotent() && op.tags().contains("idempotency_required"));
    when(credentials.resolve(anyString(), eq("portal"))).thenReturn("");
    when(credentials.resolve("WEWORK_APP_PORTAL_SECRET", "portal")).thenReturn("portal-secret");
    when(credentials.resolve("WEWORK_APP_PORTAL_CORP_ID", "portal")).thenReturn("corp");
    when(credentials.resolve("WEWORK_APP_PORTAL_CONTACT_SECRET", "portal")).thenReturn("contact-secret");
    when(http.object(eq("GET"), contains("corpsecret=portal-secret"), anyMap(), isNull()))
        .thenReturn(JsonUtils.obj("errcode", 0, "access_token", "old"))
        .thenReturn(JsonUtils.obj("errcode", 0, "access_token", "new"));
    when(http.json(eq("POST"), endsWith("/wedoc/create_doc?access_token=old"), anyMap(), any(), anyDouble()))
        .thenReturn(Map.of("errcode", 42001));
    for (int type : List.of(3, 4)) {
      var params = registry.validate(op, Map.of("doc_type", type, "doc_name", "计划", "admin_userid", "A_user",
          "request_id", "cloud-" + type));
      String url = "https://doc.weixin.qq.com/" + (type == 3 ? "doc/" : "sheet/") + "test123";
      var expected = Map.of("doc_type", type, "doc_name", "计划", "admin_users", List.of("A_user"));
      when(http.json(eq("POST"), endsWith("/wedoc/create_doc?access_token=new"), anyMap(), eq(expected), anyDouble()))
          .thenReturn(Map.of("errcode", 0, "docid", "id", "url", url, "other", "private"));
      String caller = type == 3 ? "portal" : "cyt_cloud_tencent_prod";
      assertEquals(Map.of("errcode", 0, "docid", "id", "url", url), adapter.invoke(op, params, caller));
    }
    verify(http, times(2)).object(eq("GET"), anyString(), anyMap(), isNull());
  }

  @Test void rejectsOtherCallersAndArbitraryPayloads() {
    var op = registry.get("wecom.wedoc.create_doc");
    var request = JsonUtils.obj("doc_type", 3, "doc_name", "计划", "admin_userid", "user", "request_id", "one");
    assertEquals(403, assertThrows(GatewayException.class, () -> adapter.invoke(op, request, "oa")).status);
    for (String field : List.of("app", "admin_users", "access_token", "url")) {
      var extra = new java.util.LinkedHashMap<>(request);
      extra.put(field, "other");
      assertThrows(GatewayException.class, () -> registry.validate(op, extra));
    }
    request.put("doc_type", 10);
    assertThrows(GatewayException.class, () -> registry.validate(op, request));
    verifyNoInteractions(http);
  }
}
