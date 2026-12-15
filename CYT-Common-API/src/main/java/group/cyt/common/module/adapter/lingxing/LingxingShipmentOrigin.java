package group.cyt.common.module.adapter.lingxing;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.BiFunction;

/** One item, one verified seller, one order. Provider rows must never leave this adapter. */
final class LingxingShipmentOrigin {
  static final String DETAIL = "/erp/sc/data/mws/orderDetail";
  static final String REPORT = "/erp/sc/data/mws_report_v1/getAmazonFulfilledShipmentsList";
  private static final int PAGE = 1000;
  private LingxingShipmentOrigin() {}

  static Object read(String system, Map<String, Object> params,
      BiFunction<String, Map<String, Object>, Map<String, Object>> post) {
    if (!"cs".equals(system)) throw GatewayException.forbidden("仅限客服系统核对发货仓");
    String id = field(params, "order_id"), sku = field(params, "sku"), shop = field(params, "store");
    int sid = positive(field(params, "sid"));
    if (!id.matches("[0-9]{3}-[0-9]{7}-[0-9]{7}") || sid < 1 ||
        shop.isBlank() || shop.length() > 200 || sku.isBlank() || sku.length() > 200)
      throw GatewayException.invalid("请提供唯一店铺、订单号及完整 SKU");
    var result = JsonUtils.obj("sid", sid, "store", shop, "order_id", id, "sku", sku,
        "mock", false, "fulfillment_origin_only", true);
    try {
      Object data = post.apply(DETAIL, Map.of("order_id", id)).get("data");
      var rows = data instanceof Map ? List.of(data) : JsonUtils.list(data);
      if (rows.size() != 1) return missing(result, "order_missing");
      var order = JsonUtils.map(rows.getFirst());
      if (!same(order, "amazon_order_id", "order_no", id)) return missing(result, "order_conflict");
      // orderDetail may omit the display name. Require the bound seller ID
      // on both the order and shipment, and reject any conflicting name.
      if (!field(order, "sid").equals(String.valueOf(sid))
          || conflict(field(order, "seller_name"), shop) || conflict(field(order, "shop"), shop))
        return missing(result, "seller_conflict");
      var items = JsonUtils.list(order.get("item_list")).stream().map(JsonUtils::map)
          .filter(line -> sku.equals(field(line, "sku")) || sku.equals(field(line, "local_sku"))
              || sku.equals(field(line, "seller_sku"))).toList();
      if (items.size() != 1) return missing(result, "sku_conflict");
      var item = items.getFirst();
      int expected = positive(field(item, "quantity_shipped"));
      if (expected < 1 && field(item, "quantity_shipped").isEmpty())
        expected = positive(field(item, "quantity_ordered"));
      if (expected < 1) return missing(result, "quantity_missing");
      LocalDate shipped = shipDate(order, item);
      if (shipped == null) return missing(result, "date_missing");
      var query = JsonUtils.obj("sid", sid, "amazon_order_id", List.of(id),
          "shipment_date_after", shipped.minusDays(3) + " 00:00:00",
          "shipment_date_before", shipped.plusDays(3) + " 23:59:59", "offset", 0, "length", PAGE);
      Map<String, Object> report;
      try {
        report = post.apply(REPORT, query);
      } catch (GatewayException ex) {
        throw safeFailure(ex, "shipment_report");
      }
      return verify(result, item, report, expected);
    } catch (GatewayException ex) {
      if ("shipment_report".equals(ex.code)) throw ex;
      throw safeFailure(ex, "order_detail");
    } catch (RuntimeException ex) {
      throw new GatewayException(502, "upstream_error", "领星发货记录格式异常", false);
    }
  }

  private static GatewayException safeFailure(GatewayException ex, String phase) {
    String code = ex.code != null && ex.code.matches("[0-9]{1,10}") ? ex.code : "";
    return new GatewayException(ex.status, ex.type, "领星原单发货信息暂不可用", false)
        .code(phase).detail(Map.of("phase", phase, "provider_code", code));
  }

  private static Map<String, Object> verify(Map<String, Object> result, Map<String, Object> item,
      Map<String, Object> report, int expected) {
    if (!(report.get("data") instanceof List<?> rows)) return missing(result, "report_missing");
    if (rows.isEmpty()) return missing(result, "no_shipments");
    if (positive(field(report, "total")) != rows.size() || rows.size() > PAGE)
      return missing(result, "incomplete");
    String lineId = first(item, "amazon_order_item_id", "order_item_id");
    String local = first(item, "sku", "local_sku");
    String seller = first(item, "seller_sku", "msku");
    var centers = new HashSet<String>();
    var seen = new HashSet<String>();
    long count = 0;
    for (Object value : rows) {
      var row = JsonUtils.map(value);
      if (!field(result, "order_id").equals(field(row, "amazon_order_id"))
          || !field(result, "sid").equals(field(row, "sid"))) continue;
      String sentLocal = field(row, "local_sku"), sentSeller = field(row, "msku");
      String sentId = field(row, "amazon_order_item_id");
      boolean skuMatch = (!local.isEmpty() && local.equals(sentLocal))
          || (!seller.isEmpty() && seller.equals(sentSeller));
      if (!skuMatch && (lineId.isEmpty() || !lineId.equals(sentId))) continue;
      if (conflict(lineId, sentId) || conflict(local, sentLocal) || conflict(seller, sentSeller))
        return missing(result, "line_conflict");
      String center = field(row, "fulfillment_center_id");
      String shipment = field(row, "shipment_item_id");
      int quantity = positive(field(row, "quantity_shipped"));
      if (!center.matches("[A-Z0-9][A-Z0-9_-]{1,23}") || Set.of("NA", "N_A", "UNKNOWN", "NULL").contains(center))
        return missing(result, "center_missing");
      if (quantity < 1 || shipment.isEmpty() || !seen.add(shipment)) return missing(result, "incomplete");
      centers.add(center);
      count += quantity;
    }
    if (centers.isEmpty()) return missing(result, "no_line");
    if (centers.size() > 1) return missing(result, "split");
    if (count != expected) return missing(result, "incomplete");
    result.put("fulfillment_center_id", centers.iterator().next());
    result.put("quantity_shipped", count);
    result.put("status", "verified");
    return result;
  }

  private static LocalDate shipDate(Map<String, Object> order, Map<String, Object> item) {
    for (var obj : List.of(order, item)) {
      for (var key : List.of("shipment_date_local", "shipment_date_locale", "shipment_date_utc", "shipment_date")) {
        String raw = field(obj, key);
        if (raw.matches("[1-9][0-9]{9}([0-9]{3})?"))
          return Instant.ofEpochSecond(Long.parseLong(raw.substring(0, 10))).atZone(ZoneOffset.UTC).toLocalDate();
        if (raw.length() >= 10) {
          try {
            var date = LocalDate.parse(raw.substring(0, 10));
            if (date.getYear() >= 2000) return date;
          } catch (DateTimeParseException ignored) { }
        }
      }
    }
    return null;
  }

  private static boolean same(Map<String, Object> row, String a, String b, String expected) {
    return expected.equals(first(row, a, b)) && !conflict(field(row, a), field(row, b));
  }

  private static boolean conflict(String one, String two) {
    return !one.isEmpty() && !two.isEmpty() && !one.equals(two);
  }

  private static String first(Map<String, Object> row, String a, String b) {
    String value = field(row, a);
    return value.isEmpty() ? field(row, b) : value;
  }

  private static String field(Map<String, Object> row, String key) {
    return JsonUtils.str(row, key).strip();
  }

  private static int positive(String value) {
    return value.matches("[1-9][0-9]{0,8}") ? Integer.parseInt(value) : 0;
  }

  private static Map<String, Object> missing(Map<String, Object> result, String reason) {
    result.put("status", reason);
    return result;
  }
}
