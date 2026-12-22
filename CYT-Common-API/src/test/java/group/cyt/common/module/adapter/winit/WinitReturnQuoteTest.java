package group.cyt.common.module.adapter.winit;

import static group.cyt.common.core.util.JsonUtils.*;
import static org.junit.jupiter.api.Assertions.*;

import group.cyt.common.core.exception.GatewayException;
import java.util.*;
import org.junit.jupiter.api.Test;

class WinitReturnQuoteTest {
  private static final String RT = "RTTEST01";
  private static final String REF = "CSQ-0123456789abcdef01234567";
  private final Map<String, Object> box = obj("length", 40, "width", 22, "height", 9, "weight", 2);
  private final Map<String, Object> params = obj("warehouseCode", "USKY5", "reference", REF,
      "country", "US", "city", "Seattle", "postcode", "98101", "strategy", "SA",
      "method", "GOOD_SA", "items", List.of(obj("sku", "KB", "quantity", 2)));
  private final Map<String, Object> line = obj("id", 1, "merchandiseCode", "KB",
      "merchandiseSerno", "S1", "itemQuantity", 2, "handleStrategy", "SA", "handleMethod", "GOOD_SA");
  private final List<String> calls = new ArrayList<>();

  private Map<String, Object> respond(String action, Map<String, Object> data) {
    calls.add(action);
    return switch (action) {
      case "firstStep" -> obj("returnGoodsOrderNo", RT);
      case "getOrderDetails" -> obj("returnGoodsOrderNo", RT, "customerOrderNo", REF, "status", "PD",
          "warehouseCode", "USKY5", "isReturnLabel", "Y", "outboundOrderNo", params.get("outboundOrderNo"),
          "packageVos", List.of(box), "rmaDeliveryRecord", obj("buyerCountryCode", "US",
              "buyerCity", "Seattle", "buyerPostcode", "98101"));
      case "queryMerchandises" -> obj("list", List.of(line));
      case "secondStep" -> {
        assertEquals("Y", data.get("isWinitOutbound"));
        assertEquals("OUT1", map(list(data.get("merchandiseInfoList")).getFirst()).get("outboundOrderNo"));
        yield Map.of();
      }
      case "savePackageInfo" -> Map.of();
      default -> throw new AssertionError("Unexpected WinIT call " + action);
    };
  }

  @Test
  void originalOutboundStillUsesSecondStep() {
    params.putAll(box);
    params.put("confirm", true);
    params.put("outboundOrderNo", "OUT1");
    new WinitReturnQuote(this::respond).draft(params);
    assertEquals(List.of("firstStep", "getOrderDetails", "queryMerchandises", "secondStep",
        "savePackageInfo"), calls);
  }

  @Test
  void missingOrChangedQuantityNeverTriggersPricingOrAWritingFallback() {
    params.putAll(box);
    params.put("rt", RT);
    var quote = new WinitReturnQuote(this::respond);
    for (Object qty : Arrays.asList(null, "", 0, 1, 3)) {
      calls.clear();
      line.put("itemQuantity", qty);
      var error = assertThrows(GatewayException.class, () -> quote.rates(params));
      assertEquals(422, error.status);
      assertEquals(qty == null || "".equals(qty) ? "WINIT_DRAFT_QUANTITY_MISSING"
          : "WINIT_DRAFT_QUANTITY_MISMATCH", error.code);
      assertEquals(List.of("getOrderDetails", "queryMerchandises"), calls);
    }
  }

  @Test
  void nonOutboundPreservesOriginalLineAndUsesProductMeasurements() {
    line.put("itemSerno", "UNIT1");
    line.put("confirmLength", "36.52");
    line.put("returnOrderNo", RT);
    line.put("unrelated", "omit");
    var item = WinitReturnQuote.nonOutboundItem(RT, line, params);
    assertEquals(2, item.get("itemQuantity"));
    assertEquals("UNIT1", item.get("thirdPartyCode"));
    assertEquals("UNIT1", item.get("originThirdPartyCode"));
    assertEquals("36.52", item.get("length"));
    assertFalse(item.containsKey("unrelated"));
    line.put("returnOrderNo", "RTOTHER");
    assertThrows(GatewayException.class, () -> WinitReturnQuote.nonOutboundItem(RT, line, params));
  }
}
