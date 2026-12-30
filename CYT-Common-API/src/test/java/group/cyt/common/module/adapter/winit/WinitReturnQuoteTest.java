package group.cyt.common.module.adapter.winit;

import static group.cyt.common.core.util.JsonUtils.*;
import static org.junit.jupiter.api.Assertions.*;

import group.cyt.common.core.exception.GatewayException;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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
  private final Map<String, Object> region = obj("buyerCountryCode", "US",
      "buyerCity", "Seattle", "buyerPostcode", "98101");

  private Map<String, Object> respond(String action, Map<String, Object> data) {
    calls.add(action);
    return switch (action) {
      case "firstStep" -> obj("returnGoodsOrderNo", RT);
      case "getOrderDetails" -> obj("returnGoodsOrderNo", RT, "customerOrderNo", REF, "status", "PD",
          "warehouseCode", params.get("warehouseCode"), "isReturnLabel", "Y",
          "outboundOrderNo", params.get("outboundOrderNo"),
          "packageVos", List.of(box), "rmaDeliveryRecord", region);
      case "addMerchandise", "batchUpdateOrderMerchandise" -> Map.of();
      case "queryPSCListByOrderNo" -> obj("list", List.of(obj("productCode", "DHL",
          "isAvailable", "Y", "totalAmount", "5.00", "totalAmountCurrency", "EUR")));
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
  void munsterDraftAndPricingAcceptWinitSpellingWithoutChangingSender() {
    params.putAll(box);
    params.putAll(obj("warehouseCode", "DEBR2", "country", "DE", "city", "Münster",
        "postcode", "48143", "confirm", true));
    region.putAll(obj("buyerCountryCode", "DE", "buyerCity", "Munster", "buyerPostcode", "48143"));
    var quote = new WinitReturnQuote((action, data) -> {
      if (action.equals("firstStep")) assertEquals("Münster", data.get("buyerCity"));
      return respond(action, data);
    });
    assertEquals(RT, quote.draft(params).get("rt"));
    assertEquals(List.of("firstStep", "getOrderDetails", "addMerchandise", "queryMerchandises",
        "batchUpdateOrderMerchandise", "savePackageInfo"), calls);
    assertEquals("Münster", params.get("city"));
    params.remove("confirm");
    params.put("rt", RT);
    calls.clear();
    assertEquals(1, list(quote.rates(params).get("rates")).size());
    assertEquals(List.of("getOrderDetails", "queryMerchandises", "queryPSCListByOrderNo"), calls);
  }

  @ParameterizedTest
  @CsvSource({
      "DE,Münster,48143,DE,,Munster,48145",
      "DE,Münster,48143,DE,NW,Munster,48143",
      "DE,Münster,48143,AT,,Munster,48143",
      "AT,Münster,48143,AT,,Munster,48143",
      "DE,Münster,29633,DE,,Munster,29633",
      "DE,Munster,48143,DE,,Münster,48143",
      "DE,Münster,48143,DE,,München,48143",
      "DE,Köln,50667,DE,,Koln,50667"
  })
  void changedRegionStopsBeforeGoodsAndRates(String country, String city, String postcode,
      String buyerCountry, String buyerState, String buyerCity, String buyerPostcode) {
    params.putAll(box);
    params.putAll(obj("warehouseCode", "DEBR2", "country", country, "city", city,
        "postcode", postcode, "confirm", true));
    region.putAll(obj("buyerCountryCode", buyerCountry, "buyerState", buyerState,
        "buyerCity", buyerCity, "buyerPostcode", buyerPostcode));
    var quote = new WinitReturnQuote(this::respond);
    assertEquals(422, assertThrows(GatewayException.class, () -> quote.draft(params)).status);
    assertEquals(List.of("firstStep", "getOrderDetails"), calls);
    calls.clear();
    params.remove("confirm");
    params.put("rt", RT);
    assertEquals(422, assertThrows(GatewayException.class, () -> quote.rates(params)).status);
    assertEquals(List.of("getOrderDetails"), calls);
  }

  @Test
  void missingBillingSizeNeverStartsDraft() {
    params.putAll(obj("confirm", true, "outboundOrderNo", "OUT1"));
    var quote = new WinitReturnQuote((action, data) -> {
      calls.add(action);
      assertEquals("OUT1", data.get("outboundOrderNo"));
      return obj("length", 42, "width", 25, "height", 10);
    });
    var error = assertThrows(GatewayException.class, () -> quote.draft(params));
    assertEquals("WINIT_BEFORE_DRAFT_SIZE", error.code);
    assertEquals(List.of("queryBillingSize"), calls);
  }

  @Test
  void billingSizeIsCheckedOnceBeforeDraft() {
    params.putAll(obj("confirm", true, "outboundOrderNo", "OUT1"));
    var quote = new WinitReturnQuote((action, data) -> {
      if (!"queryBillingSize".equals(action)) return respond(action, data);
      calls.add(action);
      return box;
    });
    assertEquals(RT, quote.draft(params).get("rt"));
    assertEquals(List.of("queryBillingSize", "firstStep", "getOrderDetails", "queryMerchandises",
        "secondStep", "savePackageInfo"), calls);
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
