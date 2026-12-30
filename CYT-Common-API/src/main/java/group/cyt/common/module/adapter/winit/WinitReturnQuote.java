package group.cyt.common.module.adapter.winit;

import static group.cyt.common.core.util.JsonUtils.*;

import group.cyt.common.core.exception.GatewayException;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.*;
import java.util.function.BiFunction;

/** ReturnOrders/stepOneNewWH stops at the product table. No submit or label action here. */
final class WinitReturnQuote {
  private final BiFunction<String, Map<String, Object>, Map<String, Object>> call;
  private static final List<String> SIZE = List.of("length", "width", "height", "weight");
  // Münster 市区邮编。另有独立城市 Munster（29633），不能全局去除变音符号。
  private static final Set<String> MUENSTER_POSTCODES = Set.of(
      "48143", "48145", "48147", "48149", "48151", "48153", "48155",
      "48157", "48159", "48161", "48163", "48165", "48167");

  WinitReturnQuote(BiFunction<String, Map<String, Object>, Map<String, Object>> call) {
    this.call = call;
  }

  private static void require(boolean ok, String message) {
    if (!ok) throw GatewayException.invalid(message);
  }

  private static String rt(Map<String, Object> result) {
    String code = str(result, "returnGoodsOrderNo");
    require(code.matches("RT[A-Za-z0-9]{1,78}"), "未收到可核实的试算草稿单号");
    return code;
  }

  private static BigDecimal positive(Object value) {
    try {
      BigDecimal n = new BigDecimal(String.valueOf(value));
      if (n.signum() > 0 && n.scale() <= 12 && n.scale() >= 0 && n.precision() <= 30) return n;
    } catch (NumberFormatException ignored) {
      // Reject missing fields, fractional strings with units and nonfinite values.
    }
    throw GatewayException.invalid("试算包裹数据不完整");
  }

  private static Map<String, Integer> requested(Map<String, Object> p) {
    require(str(p, "reference").matches("CSQ-[0-9a-f]{24}"), "试算引用无效");
    require(str(p, "warehouseCode").matches("[A-Z0-9]{2,40}") &&
        str(p, "country").matches("[A-Z]{2}") && !str(p, "city").isBlank() &&
        !str(p, "postcode").isBlank(), "请核对试算收货仓和寄件地区");
    String strategy = str(p, "strategy");
    require(Set.of("SA", "DE", "NS").contains(strategy)
        && ("SA".equals(strategy) ? Set.of("GOOD_SA", "DEFECTIVE_SA").contains(str(p, "method"))
            : str(p, "method").isEmpty()), "退货处理方式不匹配");
    Map<String, Integer> items = new LinkedHashMap<>();
    for (Object line : list(p.get("items"))) {
      var row = map(line);
      String sku = str(row, "sku");
      int n = integer(row.get("quantity"), 0);
      require(!sku.isBlank() && n > 0 && n <= 10000 && items.put(sku, n) == null, "请核对试算商品和数量");
    }
    require(!items.isEmpty() && items.size() <= 100, "请核对试算商品明细");
    if (str(p, "outboundOrderNo").isBlank() || SIZE.stream().anyMatch(p::containsKey))
      SIZE.forEach(key -> positive(p.get(key)));
    return items;
  }

  private static void copy(Map<String, Object> src, Map<String, Object> dst, String... keys) {
    for (String k : keys) if (src.get(k) != null) dst.put(k, src.get(k));
  }

  private Map<String, Object> order(Map<String, Object> p, String rt) {
    var detail = call.apply("getOrderDetails", obj("returnGoodsOrderNo", rt));
    require(rt.equals(str(detail, "returnGoodsOrderNo")) && "PD".equals(str(detail, "status"))
        && str(p, "reference").equals(str(detail, "customerOrderNo"))
        && str(p, "warehouseCode").equals(str(detail, "warehouseCode"))
        && "Y".equals(str(detail, "isReturnLabel"))
        && str(p, "outboundOrderNo").equals(str(detail, "outboundOrderNo")),
        "试算草稿已变更或已提交，请核对万邑通订单");
    var region = map(detail.get("rmaDeliveryRecord"));
    for (String key : List.of("country", "state", "postcode")) {
      String field = key.equals("country") ? "buyerCountryCode" :
          "buyer" + Character.toUpperCase(key.charAt(0)) + key.substring(1);
      require(str(p, key).strip().equalsIgnoreCase(str(region, field).strip()), "试算寄件地区已变化");
    }
    require(matchesCity(p, region), "试算寄件城市已变化");
    return detail;
  }

  // 仅在国家、州、邮编均已核对后接受万邑通回读的单向拼写变化，发送时保留原城市。
  private static boolean matchesCity(Map<String, Object> request, Map<String, Object> region) {
    String original = Normalizer.normalize(str(request, "city").strip(), Normalizer.Form.NFC);
    String returned = Normalizer.normalize(str(region, "buyerCity").strip(), Normalizer.Form.NFC);
    if (original.equalsIgnoreCase(returned)) return true;
    return "DE".equals(str(request, "country"))
        && MUENSTER_POSTCODES.contains(str(request, "postcode").strip())
        && "Münster".equalsIgnoreCase(original)
        && "Munster".equalsIgnoreCase(returned);
  }

  private List<Map<String, Object>> lines(String rt, Map<String, Integer> expected, Map<String, Object> p,
      boolean checkStrategy) {
    var response = call.apply("queryMerchandises",
        obj("orderNo", rt, "pageParams", obj("pageNo", 1, "pageSize", 100)));
    var lines = list(response.get("list"));
    require(integer(map(response.get("pageParams")).get("totalCount"), lines.size()) == expected.size()
        && lines.size() == expected.size(), "试算商品行数已变化");
    var result = new ArrayList<Map<String, Object>>();
    Set<String> seen = new HashSet<>();
    for (Object raw : lines) {
      var row = map(raw);
      String sku = str(row, "merchandiseCode");
      require(expected.containsKey(sku) && seen.add(sku), "试算 SKU 已变化");
      if (str(row, "itemQuantity").isBlank())
        throw GatewayException.invalid("万邑通试算草稿缺少商品数量").code("WINIT_DRAFT_QUANTITY_MISSING");
      if (integer(row.get("itemQuantity"), -1) != expected.get(sku))
        throw GatewayException.invalid("试算商品数量与退货数量不符").code("WINIT_DRAFT_QUANTITY_MISMATCH");
      if (checkStrategy)
        require(str(p, "strategy").equals(str(row, "handleStrategy")) &&
            (!"SA".equals(p.get("strategy")) || str(p, "method").equals(str(row, "handleMethod"))),
            "试算处理策略已变化");
      result.add(row);
    }
    return result;
  }

  private static Map<String, Object> outboundItem(Map<String, Object> row, Map<String, Object> p) {
    var item = obj("handleStrategy", p.get("strategy"));
    copy(row, item, "id", "merchandiseSerno", "merchandiseCode", "itemQuantity", "managementType",
        "orderNo", "returnOrderNo", "itemSerno", "merchandiseGrade");
    copy(p, item, "outboundOrderNo");
    if (p.containsKey("method")) item.put("handleMethod", p.get("method"));
    if ("NS".equals(p.get("strategy"))) item.put("templateImageType", "WINIT");
    return item;
  }

  // 非万邑通出库的商品已在草稿中，需要按原行更新。secondStep 用于选择原出库单商品。
  static Map<String, Object> nonOutboundItem(String rt, Map<String, Object> row, Map<String, Object> p) {
    require(!str(row, "id").isBlank() && !str(row, "merchandiseSerno").isBlank()
        && (str(row, "returnOrderNo").isBlank() || rt.equals(str(row, "returnOrderNo"))),
        "无法核对试算草稿商品行");
    var item = obj("orderNo", rt, "handleStrategy", p.get("strategy"));
    copy(row, item, "id", "merchandiseSerno", "merchandiseCode", "managementType", "itemQuantity",
        "declareValue", "nameCn", "nameEn", "specification", "customInventoryAttribute",
        "customInventoryAttributeName");
    if (row.get("itemSerno") != null) {
      item.put("originThirdPartyCode", row.get("itemSerno"));
      item.put("thirdPartyCode", row.get("itemSerno"));
    }
    for (String key : SIZE) {
      Object value = row.get("confirm" + Character.toUpperCase(key.charAt(0)) + key.substring(1));
      if (value != null) item.put(key, value);
    }
    if (p.containsKey("method")) item.put("handleMethod", p.get("method"));
    if ("NS".equals(p.get("strategy"))) copy(row, item, "defaultWinitTemplateImageType");
    return item;
  }

  Map<String, Object> draft(Map<String, Object> p) {
    require(Boolean.TRUE.equals(p.get("confirm")), "须确认保存未提交试算草稿");
    var items = requested(p);
    boolean outbound = !str(p, "outboundOrderNo").isBlank();
    // 仅新草稿受正式面单行数上限约束，保留旧草稿只读核对能力。
    require(items.size() <= 50, "正式面单最多支持 50 款商品");
    var size = draftSize(p);
    String mode = outbound ? "Y" : "N";
    String warehouse = str(p, "warehouseCode");
    var start = obj("isWinitOutbound", mode, "isReturnLabel", "Y", "isPhotograph", "Y",
        "isUrgentReturn", "N", "source", "OR", "customerOrderNo", p.get("reference"),
        "countryCode", warehouse.substring(0, 2), "warehouseCode", warehouse,
        "buyerCountry", p.get("country"), "buyerCity", p.get("city"), "buyerPostcode", p.get("postcode"),
        "handleStrategy", p.get("strategy"));
    copy(p, start, "vatNo", "outboundOrderNo", "shippingNo");
    if (p.containsKey("state")) start.put("buyerState", p.get("state"));
    if (p.containsKey("method")) start.put("handleMethod", p.get("method"));
    String rt = rt(call.apply("firstStep", start));
    order(p, rt);
    if (!outbound) {
      for (var e : items.entrySet()) {
        var item = obj("orderNo", rt, "merchandiseCode", e.getKey(), "itemQuantity", e.getValue(),
            "handleStrategy", p.get("strategy"));
        if (p.containsKey("method")) item.put("handleMethod", p.get("method"));
        call.apply("addMerchandise", item);
      }
    }
    var goods = lines(rt, items, p, false);
    if (outbound) {
      call.apply("secondStep", obj("isWinitOutbound", mode, "returnGoodsOrderNo", rt,
          "merchandiseInfoList", goods.stream().map(row -> outboundItem(row, p)).toList()));
    } else {
      call.apply("batchUpdateOrderMerchandise", obj("returnOrderNo", rt, "orderMerchandiseList",
          goods.stream().map(row -> nonOutboundItem(rt, row, p)).toList()));
    }
    var box = obj("returnGoodsOrderNo", rt, "orderNo", rt, "isWinitOutbound", mode);
    SIZE.forEach(k -> box.put(k, positive(size.get(k))));
    call.apply("savePackageInfo", box);
    return obj("rt", rt, "reference", p.get("reference"));
  }

  /** 原出库单的计费尺重须在写草稿前查全。此处失败时尚未执行任何写操作。 */
  private Map<String, Object> draftSize(Map<String, Object> params) {
    if (params.containsKey("length")) return params;
    try {
      var size = call.apply("queryBillingSize",
          obj("outboundOrderNo", params.get("outboundOrderNo"), "shippingNo", params.get("shippingNo")));
      for (String key : SIZE) positive(size.get(key));
      return size;
    } catch (GatewayException error) {
      throw GatewayException.invalid("无法核对原出库包裹计费尺重，未创建试算草稿")
          .code("WINIT_BEFORE_DRAFT_SIZE");
    }
  }

  private String findDraft(Map<String, Object> p) {
    // A lost receipt must never turn into a second write. Only an explicit, consistent
    // empty page is evidence of absence. Missing or malformed pagination is inconclusive.
    var found = call.apply("list", obj("statusGroup", "DRAFT", "warehouseCode", p.get("warehouseCode"),
        "customerOrderNos", List.of(p.get("reference")), "pageParams", obj("pageSize", 2, "pageNo", 1)));
    int total = integer(map(found.get("pageParams")).get("totalCount"), -1);
    if (!(found.get("list") instanceof List<?> rows) || total < 0 || rows.size() > total
        || (rows.isEmpty() && total > 0))
      throw GatewayException.invalid("万邑通草稿列表或总数不完整，请人工核对").code("WINIT_DRAFT_INCOMPLETE");
    if (total == 0)
      throw GatewayException.invalid("万邑通未查到该试算草稿").code("WINIT_DRAFT_EMPTY");
    if (total > 1)
      throw GatewayException.invalid("万邑通返回多条试算草稿，请人工核对").code("WINIT_DRAFT_MULTIPLE");
    var row = map(rows.getFirst());
    if (!p.get("reference").equals(row.get("customerOrderNo")))
      throw GatewayException.invalid("万邑通返回的草稿引用不匹配，请人工核对").code("WINIT_DRAFT_MISMATCH");
    return rt(row);
  }

  Map<String, Object> rates(Map<String, Object> p) {
    var items = requested(p);
    String rt;
    if (str(p, "rt").isBlank()) {
      rt = findDraft(p);
    } else rt = rt(obj("returnGoodsOrderNo", p.get("rt")));
    var detail = order(p, rt);
    var boxes = list(detail.get("packageVos"));
    require(boxes.size() == 1, "请核对万邑通试算草稿箱数");
    var box = map(boxes.getFirst());
    Map<String, Object> expected = p.containsKey("length") ? p : call.apply("queryBillingSize",
        obj("outboundOrderNo", p.get("outboundOrderNo"), "shippingNo", p.get("shippingNo")));
    for (String k : SIZE)
      require(positive(box.get(k)).compareTo(positive(expected.get(k))) == 0, "试算外箱已变化");
    lines(rt, items, p, true);
    var response = call.apply("queryPSCListByOrderNo", obj("rmaOrderNo", rt));
    var rates = new ArrayList<Map<String, Object>>();
    for (Object raw : list(response.get("list"))) {
      var row = map(raw);
      var rate = obj("channel", row.get("productCode"), "name", row.get("productName"),
          "available", "Y".equals(row.get("isAvailable")));
      if (Boolean.TRUE.equals(rate.get("available"))) {
        rate.put("amount", row.get("totalAmount"));
        rate.put("currency", row.get("totalAmountCurrency"));
      } else rate.put("reason", WinitReturnError.describe(row.get("unavailableReason"), p));
      rates.add(rate);
    }
    return obj("rt", rt, "reference", p.get("reference"), "rates", rates);
  }
}
