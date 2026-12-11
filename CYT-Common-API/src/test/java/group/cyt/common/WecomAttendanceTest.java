package group.cyt.common;

import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.support.TokenCache;
import group.cyt.common.module.adapter.wecom.WecomAdapter;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.service.OperationRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WecomAttendanceTest {
  @Test void queriesDailyReportWithCallerAppAndExactUsers() {
    var registry = new OperationRegistry(mock(GatewayStore.class));
    var operation = registry.get("wecom.checkin.get_day_data");
    assertTrue(operation.readOnly());
    assertTrue(operation.sensitive());
    var credentials = mock(CredentialService.class);
    when(credentials.resolve(anyString(), eq("oa"))).thenReturn("");
    when(credentials.resolve("WEWORK_APP_OA_SECRET", "oa")).thenReturn("caller-fixture");
    when(credentials.required("WEWORK_CORP_ID", "oa")).thenReturn("corp-fixture");
    var http = mock(UpstreamHttp.class);
    when(http.object(eq("GET"), anyString(), anyMap(), isNull())).thenReturn(
        JsonUtils.obj("errcode", 0, "access_token", "token-fixture", "expires_in", 7200));
    when(http.json(eq("POST"), anyString(), anyMap(), any(), anyDouble()))
        .thenReturn(JsonUtils.obj("errcode", 0, "datas", List.of()));
    var date = 1599062400L;
    var params = JsonUtils.obj("starttime", date, "endtime", date, "useridlist", List.of("sample-user"));
    var adapter = new WecomAdapter(credentials, http, new TokenCache(), registry);
    try {
      assertThrows(RuntimeException.class,
          () -> adapter.invoke(operation, registry.validate(operation,
              JsonUtils.obj("starttime", date + 1, "endtime", date + 1, "useridlist", List.of("sample-user"))), "oa"));
      assertThrows(RuntimeException.class,
          () -> registry.validate(operation, JsonUtils.obj("starttime", date, "endtime", date, "useridlist", List.of())));
      var result = adapter.invoke(operation, registry.validate(operation, params), "oa");
      assertEquals(List.of(), JsonUtils.map(result).get("datas"));
      verify(http).object(eq("GET"), contains("corpsecret=caller-fixture"), anyMap(), isNull());
      verify(http).json(eq("POST"), contains("/checkin/getcheckin_daydata?access_token=token-fixture"),
          anyMap(), eq(params), anyDouble());
    } finally {
      adapter.close();
    }
  }
}
