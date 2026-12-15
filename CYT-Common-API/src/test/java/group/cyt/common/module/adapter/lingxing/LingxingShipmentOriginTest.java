package group.cyt.common.module.adapter.lingxing;

import static org.junit.jupiter.api.Assertions.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.util.*;
import org.junit.jupiter.api.Test;

class LingxingShipmentOriginTest {
  final String order = "123-1234567-1234567";
  final Map<String, Object> p = JsonUtils.obj("sid", 33, "sku", "Demo-Blue", "store", "Demo-US", "order_id", order);
  final Map<String, Object> line = JsonUtils.obj("quantity_shipped", 1, "order_item_id", "I1",
      "sku", "Demo-Blue", "seller_sku", "S-X");
  final Map<String, Object> detail = JsonUtils.obj("sid", "33", "amazon_order_id", order,
      "shipment_date_local", "2026-01-02 10:00:00", "seller_name", "Demo-US", "item_list", List.of(line));
  final Map<String, Object> sent = JsonUtils.obj("sid", 33, "amazon_order_id", order, "amazon_order_item_id", "I1",
      "local_sku", "Demo-Blue", "msku", "S-X", "shipment_item_id", "L1",
      "quantity_shipped", 1, "fulfillment_center_id", "YZZ1", "unrelated", "discard");
  final List<Object> rows = new ArrayList<>(List.of(sent));
  final List<String> calls = new ArrayList<>();
  int total = 1;

  Map<String, Object> invoke() {
    return JsonUtils.map(LingxingShipmentOrigin.read("cs", p, (path, body) -> {
      calls.add(path);
      if (LingxingShipmentOrigin.DETAIL.equals(path)) return JsonUtils.obj("data", List.of(detail));
      assertEquals(LingxingShipmentOrigin.REPORT, path);
      assertEquals(List.of(order), body.get("amazon_order_id"));
      assertEquals("2025-12-30 00:00:00", body.get("shipment_date_after"));
      assertEquals("2026-01-05 23:59:59", body.get("shipment_date_before"));
      return JsonUtils.obj("total", total, "data", rows);
    }));
  }

  @Test void onlyVerifiedFields() {
    assertEquals(Map.of("order_id", order, "sku", "Demo-Blue", "sid", 33, "store", "Demo-US",
        "fulfillment_center_id", "YZZ1", "status", "verified", "quantity_shipped", 1L,
        "mock", false, "fulfillment_origin_only", true), invoke());
    assertEquals(2, calls.size());
  }

  @Test void unrelatedOrderCannotSupplyCenter() {
    sent.put("amazon_order_id", "456-1234567-1234567");
    assertEquals("no_line", invoke().get("status"));
  }

  @Test void wrongSellerOrIncompleteIdentityStopsBeforeReport() {
    detail.put("sid", 34);
    assertEquals("seller_conflict", invoke().get("status"));
    assertEquals(1, calls.size());
    detail.put("sid", 33);
    detail.remove("shipment_date_local");
    assertEquals("date_missing", invoke().get("status"));
    assertEquals(2, calls.size());
  }

  @Test void uniqueSellerIdRequiredEvenWhenDisplayNameIsOmitted() {
    detail.remove("seller_name");
    assertEquals("verified", invoke().get("status"));
    sent.remove("sid");
    assertEquals("no_line", invoke().get("status"));
    detail.put("seller_name", "Other");
    assertEquals("seller_conflict", invoke().get("status"));
    detail.remove("sid");
    assertEquals("seller_conflict", invoke().get("status"));
  }

  @Test void noPartialOrConflictingData() {
    total = 2;
    assertEquals("incomplete", invoke().get("status"));
    var other = new HashMap<>(sent);
    other.put("fulfillment_center_id","XYZ1");
    other.put("shipment_item_id","L2");
    rows.add(other);
    line.put("quantity_shipped", 2);
    assertEquals("split", invoke().get("status"));
    sent.put("msku", "S-Y");
    assertEquals("line_conflict", invoke().get("status"));
    assertFalse(invoke().containsKey("fulfillment_center_id"));
  }

  @Test void noRawErrorsOrBroadLookups() {
    GatewayException e = assertThrows(GatewayException.class, () ->
        LingxingShipmentOrigin.read("cs", p, (path, body) -> {
          throw new GatewayException(502,"upstream_error","private",false);
        }));
    assertFalse(e.getMessage().contains("private"));
    p.put("order_id", order + "," + order);
    assertThrows(GatewayException.class, () -> invoke());
    assertTrue(calls.isEmpty());
  }
}
