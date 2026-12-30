package group.cyt.common.module.adapter.winit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.gateway.service.CallLogService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 验证万邑通退货报错的接口和调用日志边界。
 *
 * @author Codex
 * @date 2026-12-30 10:51:57
 */
class WinitReturnErrorTest {
  /** 检查实际上游请求，验证沿用审批时拆分门牌号不改变幂等入参。 */
  @Test
  void separatesDhlHouseNumberOnlyOnCsWire() {
    var credentials = mock(CredentialService.class);
    when(credentials.resolve(anyString(), eq("cs"))).thenReturn("fixture");
    var http = mock(UpstreamHttp.class);
    var request = new HashMap<String, Object>(Map.of(
        "country", "DE", "userInfoSource", "IRI", "winitProductCode", "OSF521006349",
        "address1", "Musterstraße 10", "address2", "Etage 3"));
    var expected = new HashMap<String, Object>();
    when(http.json(anyString(), anyString(), anyMap(), any(), anyDouble())).thenAnswer(call -> {
      Map<String, Object> envelope = call.getArgument(3);
      var data = JsonUtils.map(envelope.get("data"));
      assertEquals(expected.getOrDefault("street", request.get("address1")), data.get("address1"));
      assertEquals(expected.get("number"), data.get("houseNo"));
      assertEquals("Etage 3", data.get("address2"));
      return JsonUtils.obj("code", "0", "data", Map.of("returnGoodsOrderNo", "RT123CN"));
    });
    var adapter = new WinitAdapter(credentials, http, mock(TestWritePolicy.class));
    for (String number : List.of("10", "12a", "12 A", "14-16")) {
      request.put("address1", "Musterstraße " + number);
      expected.put("street", "Musterstraße");
      expected.put("number", number);
      adapter.createCsReturn(request, 12);
      assertEquals("Musterstraße " + number, request.get("address1"));
      assertFalse(request.containsKey("houseNo"));
    }
    expected.clear();
    for (String street : List.of("Weg", "Straße des 17. Juni 3", "Weg 1 Apt 3", "Postfach 47", "Weg Apt. 3")) {
      request.put("address1", street);
      adapter.createCsReturn(request, 12);
    }
    request.put("address1", "Musterstraße 10");
    for (String key : List.of("country", "userInfoSource", "winitProductCode")) {
      Object original = request.put(key, "other");
      adapter.createCsReturn(request, 12);
      request.put(key, original);
    }
    // 丹麦国际 DHL 只处理对应的寄件国，不能影响同渠道其他国家。
    request.put("winitProductCode", "OSF521008191");
    request.put("address1", "Østervej 39");
    request.put("country", "FR");
    adapter.createCsReturn(request, 12);
    request.put("country", "DK");
    expected.put("street", "Østervej");
    expected.put("number", "39");
    adapter.createCsReturn(request, 12);
    assertEquals("Østervej 39", request.get("address1"));
    assertFalse(request.containsKey("houseNo"));
    expected.clear();
    for (String street : List.of("Åvej 39, 2. th", "Østervej Lejl. 2", "Postboks 39")) {
      request.put("address1", street);
      adapter.createCsReturn(request, 12);
    }
    request.put("address1", "Åvej");
    request.put("houseNo", "7a");
    expected.put("number", "7a");
    adapter.createCsReturn(request, 12);
  }

  /** 模拟正式建单，嵌套拒单原因保留，客户和凭据信息不进入回执及日志。 */
  @Test
  void exposesOnlySafeCreateReasons() {
    var credentials = mock(CredentialService.class);
    when(credentials.resolve(anyString(), eq("cs"))).thenReturn("fixture");
    var http = mock(UpstreamHttp.class);
    var request = Map.<String, Object>of("name", "张三", "address1", "Main Street");
    var response = Map.of(
        "code", "01040240392", "msg", "Winit产品限制校验不通过，地址 Main Street",
        "data", Map.of("errors", List.of(Map.of("reason",
            "不通过原因:当前下单重量为[1.2]，大于最大限制值[1]; 姓名 张三，电话 13800138000",
            "errorMsg", "邮编[12345]不在派送范围，token=secret-value，abc@example.org"))),
        "request", request);
    when(http.json(anyString(), anyString(), anyMap(), any(), anyDouble())).thenReturn(response);
    var adapter = new WinitAdapter(credentials, http, mock(TestWritePolicy.class));
    var error = assertThrows(GatewayException.class, () -> adapter.createCsReturn(request, 12));
    String reason = "当前下单重量为[1.2]，大于最大限制值[1]，邮编[***]不在派送范围";
    assertEquals(reason, JsonUtils.map(error.detail).get("msg"));
    assertEquals("万邑通返回 code=01040240392: " + reason, error.getMessage());
    assertTrue(error.retryable);
    var store = mock(GatewayStore.class);
    var logs = new CallLogService(store);
    try {
      logs.record("trace", "cs", "winit.returns.create", "winit", 1, request, null, false, null, error);
      logs.flush();
      var fields = ArgumentCaptor.forClass(Map.class);
      verify(store).insert(eq("gateway_call_log"), fields.capture());
      assertEquals("upstream_error (01040240392) " + reason, fields.getValue().get("error_message"));
      assertEquals("", fields.getValue().get("request_summary"));
      String saved = JsonUtils.write(fields.getValue()) + JsonUtils.write(error.payload());
      for (String value : List.of("Main Street", "张三", "13800138000", "12345", "secret", "abc@")) {
        assertFalse(saved.contains(value));
      }
    } finally {
      logs.close();
    }
  }

  /** 商品注册、进口申报及审核提示经过调用日志二次脱敏后仍保持完整。 */
  @Test
  void keepsBusinessDetailsAndMasksRequestEchoes() {
    String reason = "您提交的商品编码(EPOMAKER-Galaxy100-GY-MWH)，规格(默认)未在国家(德国)维护进口申报资料，无法下单";
    var request = Map.<String, Object>of("app_key", "private-key", "client_sign", "abcdef",
        "data", Map.of("name", "Jane Doe", "address1", "42 Main Street", "postcode", "75001"));
    var error = WinitReturnError.failure(Map.of("code", "02050240226", "msg", reason
        + "，请核对 Jane Doe / 42 Main Street / 75001 / private-key / abcdef"
        + "，Authorization: Bearer private，api_key=secret，签名=xyz，税号 DE123456789"), null, request);
    String expected = reason + "，请核对 *** / *** / *** / *** / ***";
    assertEquals(expected, JsonUtils.map(error.detail).get("msg"));
    assertEquals(expected, WinitReturnError.describe(error.detail));
    assertEquals(true, JsonUtils.map(error.detail).get("validationBlocked"));
    assertEquals("邮编[***]不在派送范围", WinitReturnError.describe("邮编[75001]不在派送范围"));
    assertEquals("寄件人姓名(***)长度超过限制，门牌号[***]格式错误",
        WinitReturnError.describe("寄件人姓名(张三)长度超过限制，门牌号[12A]格式错误"));
    assertEquals("邮编不合法: ***，地址格式错误: ***",
        WinitReturnError.describe("邮编不合法: 75001，地址格式错误: 10 Test Lane"));
    assertEquals("渠道限制 *** 不允许发运", WinitReturnError.describe("渠道限制 token=secret 不允许发运"));
    assertEquals("VATNo invalid ***", WinitReturnError.describe("VATNo invalid DE-INVALID"));
    assertEquals("商品审核失败", WinitReturnError.describe("商品审核失败，request={商品机密}"));
    String longReason = "商品编码(" + "AX-100/".repeat(55) + ")未注册";
    assertEquals(longReason, WinitReturnError.describe(longReason));
  }

  /** 保留渠道属性、英文计量、字段校验及邮编格式要求。 */
  @Test
  void retainsBusinessConditions() {
    for (String reason : List.of("渠道[OSF521006349]不支持含锂电池商品[UN3481]", "寄件人地址长度不能超过35个字符",
        "德国邮编由5位数字组成", "Package weight exceeds 2.5 kg", "商品未通过审核", "重量超过2.5kg",
        "商品编码(1234567890123)在目的国尚未完成注册，建议先补齐申报价值及原产地信息",
        "SKU AX-1234567890-US is pending customs approval for Germany",
        "寄件人地址缺少门牌号，买家国家不能为空，收件人姓名长度不能超过35个字符")) {
      assertEquals(reason, WinitReturnError.describe(reason));
    }
    var blocked = WinitReturnError.failure(
        Map.of("code", "02050240213", "msg", "邮编格式错误，记录重复"), null, Map.of());
    assertEquals(true, JsonUtils.map(blocked.detail).get("validationBlocked"));
    assertEquals("", WinitReturnError.describe(Map.of("request", Map.of("msg", "重量超限"))));
    assertEquals("", WinitReturnError.describe("张三，abc@example.org，token=private"));
    assertTrue(WinitReturnError.describe("重量超限".repeat(1000)).length() <= 2048);
  }

  /** 允许内嵌的字段错误，忽略请求副本和非业务字段。 */
  @Test
  void nestedDetailAndPrivateEcho() {
    String reason = "当前下单体积重为[2.8]，超过限制值[2.5]";
    var body = Map.of("data", Map.of("result", Map.of("errorList", List.of(
        Map.of("errorDetail", Map.of("subMsg", reason + "，电话 12345678，api_key=private"))))),
        "request", Map.of("msg", "不支持锂电池"));
    assertEquals(reason, WinitReturnError.describe(body));
    assertEquals(reason, WinitReturnError.describe(WinitReturnError.describe(body)));
  }
}
