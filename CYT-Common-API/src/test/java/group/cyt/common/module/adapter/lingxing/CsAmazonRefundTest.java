package group.cyt.common.module.adapter.lingxing;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.AdapterDispatcher;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.gateway.service.*;
import group.cyt.common.module.grant.service.*;
import group.cyt.common.module.registry.service.OperationRegistry;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.mock.web.*;
import org.springframework.web.context.request.*;

class CsAmazonRefundTest {
  static final String NUM = "123-1234567-1234567";
  static final String KEY = "cs-amazon-rma:42:" + NUM;
  static final String TOKEN = "cyt_fixture_testvalue";
  GatewayStore store=mock(GatewayStore.class);
  GatewaySettings settings=mock(GatewaySettings.class);
  OperationRegistry registry=new OperationRegistry(store);
  TestWritePolicy policy=new TestWritePolicy(settings);
  AdapterDispatcher dispatcher=mock(AdapterDispatcher.class);
  AuthorizationService grants=mock(AuthorizationService.class);
  AuthenticationService auth=new AuthenticationService(settings,store);
  LingxingAdapter adapter=mock(LingxingAdapter.class);
  MockHttpServletRequest request=new MockHttpServletRequest("POST","/integrations/lingxing/refund/create");
  GatewayExecutor executor;
  Map<String,Object> fee,item,p;

  @BeforeEach void setup(){
    fee=JsonUtils.obj("type","Principal","returnAmount","10.00","currencyCode","AUD");
    item=JsonUtils.obj("quantityOrdered",1,"quantityShipped",1,"asin","B012345678",
        "title","Fixture","sellerSku","SKU","orderItemId","4123","reason","CustomerReturn","itemList",List.of(fee));
    p=JsonUtils.obj("sid",17,"account","default","amazonOrderId",NUM,"purchaseDateLocal",
        "2026-12-01 03:00:00","data",List.of(item));
    when(settings.production()).thenReturn(true);
    when(settings.flag("GATEWAY_APIKEY_ENABLED",true)).thenReturn(true);
    when(settings.get("GATEWAY_CS_AMAZON_REFUND_TOKEN_SHA256")).thenReturn(JsonUtils.sha(TOKEN));
    request.addHeader("Authorization","Bearer "+TOKEN);
    request.addHeader("Idempotency-Key",KEY);
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    when(store.one(contains("gateway_system_apikey"),eq("fixture"))).thenReturn(
        JsonUtils.obj("id",99,"system","cs","secret_hash",JsonUtils.sha("testvalue")));
    when(store.one(contains("enabled FROM gateway_system"),eq("cs"))).thenReturn(JsonUtils.obj("enabled",true));
    assertEquals("cs",auth.system(request));
    when(grants.check(eq("cs"),any())).thenReturn("10/min");
    executor=new GatewayExecutor(registry,grants,mock(QuotaService.class),dispatcher,store,mock(CallLogService.class),policy);
  }
  @AfterEach void cleanup(){ executor.close(); RequestContextHolder.resetRequestAttributes(); }

  @Test void onlyApprovedCsUsesIsolatedRoute(){
    var op=registry.get(CsAmazonRefund.OP);
    assertTrue(op.idempotent() && op.sensitive() && !op.readOnly());
    when(store.insert(eq("gateway_idempotency"),anyMap())).thenReturn(1L).thenThrow(new DuplicateKeyException("fixture"));
    when(dispatcher.invokeCsOrderWriteback(eq(op),anyMap(),eq("cs"))).thenReturn(Map.of("request_id","synthetic"));
    assertEquals(true,executor.execute("cs",op.key(),p,KEY,null).get("ok"));
    verify(store).insert(eq("gateway_idempotency"),argThat(v -> ("cs-amazon-order:"+NUM).equals(v.get("key"))));
    when(store.one(contains("gateway_idempotency"),any(),any())).thenReturn(
        JsonUtils.obj("operation",op.key(),"params_hash","different","state","pending"));
    assertThrows(GatewayException.class,()->executor.execute("cs",op.key(),p,KEY,null));
    verify(dispatcher,times(1)).invokeCsOrderWriteback(any(),any(),eq("cs"));
    verify(dispatcher,never()).invoke(any(),any(),any());
  }

  @Test void preflightDoesNotInvokeAnyOperation(){
    var api=new CsAmazonRefund(auth,registry,grants,dispatcher,policy,settings,adapter);
    assertEquals("cs_approved_only",api.readiness(request,new MockHttpServletResponse()).get("mode"));
    verify(adapter).checkCsAmazonAccount();
    when(settings.production()).thenReturn(false);
    assertEquals("test_read_only",api.readiness(request,new MockHttpServletResponse()).get("mode"));
    verify(dispatcher,never()).invokeCsOrderWriteback(any(),any(),any());
    verify(store,never()).insert(anyString(),anyMap());
    verifyNoMoreInteractions(adapter);
  }

  @Test void identityEnvironmentAndEndpointCannotBeSubstituted(){
    assertThrows(GatewayException.class,()->policy.requireCsAmazon("other",request,false));
    assertThrows(GatewayException.class,()->policy.requireCsAmazon("cs",request,true));
    when(settings.production()).thenReturn(false);
    assertThrows(GatewayException.class,()->policy.requireCsAmazon("cs",request,false));
    when(settings.production()).thenReturn(true);
    for(String path:List.of("/admin/api/simulate","/integrations/batch")){
      request.setRequestURI(path);
      assertThrows(GatewayException.class,()->executor.execute("cs",CsAmazonRefund.OP,p,KEY,null));
    }
    request.setRequestURI("/integrations/lingxing/refund/create");
    assertThrows(GatewayException.class,()->executor.execute("cs",CsAmazonRefund.OP,p,null,null));
    p.put("amazonOrderId","999-9999999-9999999");
    assertThrows(GatewayException.class,()->executor.execute("cs",CsAmazonRefund.OP,p,KEY,null));
    when(settings.get("GATEWAY_CS_AMAZON_REFUND_TOKEN_SHA256")).thenReturn(JsonUtils.sha("foreign"));
    assertThrows(GatewayException.class,()->policy.requireCsAmazon("cs",request,false));
    assertThrows(GatewayException.class,()->policy.requireTarget("lingxing","default"));
    verify(store,never()).insert(anyString(),anyMap());
  }

  @Test void rejectNonPrincipalForeignAccountsUnshippedAndMalformedRefunds(){
    for(String bad:List.of("0.00","-3.00","0.001","1e+7")){
      fee.put("returnAmount",bad);
      assertThrows(GatewayException.class,()->CsAmazonRefund.validate(p));
    }
    fee.put("returnAmount","1.25");
    fee.put("type","Tax");
    assertThrows(GatewayException.class,()->CsAmazonRefund.validate(p));
    fee.put("type","Principal");item.put("quantityShipped",0);
    assertThrows(GatewayException.class,()->CsAmazonRefund.validate(p));
    item.put("quantityShipped",1);p.put("account","foreign");
    assertThrows(GatewayException.class,()->CsAmazonRefund.validate(p));
    p.put("account","default");p.put("data",List.of(item,item));
    assertThrows(GatewayException.class,()->CsAmazonRefund.validate(p));
    p.put("data",List.of(item));item.put("extraCharge","99");
    assertThrows(GatewayException.class,()->CsAmazonRefund.validate(p));
  }
}
