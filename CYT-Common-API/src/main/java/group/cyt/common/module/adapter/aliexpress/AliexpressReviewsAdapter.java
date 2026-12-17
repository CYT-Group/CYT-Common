package group.cyt.common.module.adapter.aliexpress;

import static group.cyt.common.core.util.JsonUtils.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.module.adapter.PlatformAdapter;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.model.OperationDefinition;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.LocalDate;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/** Buyer feedback requires parent IDs. Only project the matched seller's product review. */
@Component
public final class AliexpressReviewsAdapter implements PlatformAdapter {
  private static final String URL = "https://api-sg.aliexpress.com/sync";
  private static final String ORDERS = "aliexpress.trade.redefining.findorderlistsimplequery";
  private static final String REVIEWS = "aliexpress.evaluation.listorderevaluation.get";
  private final CredentialService credentials;
  private final UpstreamHttp http;

  public AliexpressReviewsAdapter(CredentialService credentials, UpstreamHttp http) {
    this.credentials = credentials;
    this.http = http;
  }

  @Override
  public boolean supports(String platform) {
    return "aliexpress".equals(platform);
  }

  @Override
  public Object invoke(OperationDefinition op, Map<String, Object> params, String system) {
    if (!"aliexpress.reviews.list".equals(op.key())) throw GatewayException.invalid("不支持的速卖通操作");
    String account = str(params, "account").strip();
    if (account.isEmpty()) throw GatewayException.invalid("请指定速卖通卖家账号");
    credentials.requireAccount("aliexpress", account, system);
    String prefix = "ALIEXPRESS_" + CredentialService.accountKey(account) + "_";
    String appKey = setting(prefix + "APP_KEY", system);
    String token = setting(prefix + "ACCESS_TOKEN", system);
    String secret = setting(prefix + "APP_SECRET", system);
    int page = integer(map(params.get("cursor")).getOrDefault("page", 1), -1);
    int limit = integer(params.getOrDefault("limit", 50), -1);
    if (page < 1 || page == Integer.MAX_VALUE || limit < 1 || limit > 50)
      throw GatewayException.invalid("速卖通评价页码必须为正整数，每页最多 50 个订单");
    var orders = call(ORDERS, "param1", obj("order_status", "FINISH", "page", page, "page_size", limit),
                      appKey, token, secret);
    var result = map(orders.get("result"));
    long total;
    try {
      total = new BigDecimal(String.valueOf(result.get("total_item"))).longValueExact();
    } catch (RuntimeException e) {
      throw invalidData("未返回有效订单总数");
    }
    var rows = total == 0 && result.get("order_list") == null
        ? List.of() : rows(result.get("order_list"), "simple_order_item_vo");
    long offset = (page - 1L) * limit;
    if (total < 0 || rows.size() != Math.max(0, Math.min(limit, total - offset)))
      throw invalidData("订单分页与总数不符");

    Set<Long> parents = new LinkedHashSet<>();
    Map<String, Map<String, Object>> products = new HashMap<>();
    for (Object value : rows) {
      var order = map(value);
      long parent = id(order, "order_id");
      if (!parents.add(parent)) throw invalidData("父订单重复");
      if (order.get("product_list") == null) continue;
      for (Object raw : rows(order.get("product_list"), "simple_order_product_vo")) {
        var product = map(raw);
        if (product.get("child_id") == null) continue;
        String key = parent + ":" + id(product, "child_id");
        if (products.putIfAbsent(key, product) != null) throw invalidData("商品行重复");
      }
    }

    List<Map<String, Object>> items = new ArrayList<>();
    if (!parents.isEmpty()) {
      var feedback = call(REVIEWS, "trade_evaluation_request", obj("parent_order_ids", parents),
                          appKey, token, secret);
      Set<Long> seen = new HashSet<>();
      for (Object raw : rows(feedback.get("target_list"), "trade_evaluation_open_dto")) {
        var review = map(raw);
        long parent = id(review, "parent_order_id");
        long child = id(review, "order_id");
        if (!parents.contains(parent) || !seen.add(child))
          throw invalidData("评价不属于本页订单或子订单重复");
        String stars = str(review, "buyer_evaluation").strip();
        if (stars.isEmpty() && str(review, "buyer_feedback").isBlank()) continue;
        if (!stars.matches("[1-5]")) throw invalidData("买家星级无效");
        long productId = id(review, "product_id");
        var product = products.getOrDefault(parent + ":" + child, Map.of());
        if (product.get("product_id") != null && id(product, "product_id") != productId)
          throw invalidData("子订单的商品与评价不一致");
        String feedbackTime = str(review, "buyer_fb_date").strip();
        String date = feedbackTime;
        if (date.isEmpty()) date = str(review, "valid_date").strip();
        try {
          date = LocalDate.parse(date.substring(0, 10)).toString();
        } catch (RuntimeException e) {
          throw invalidData("评价日期无效");
        }
        String reply = str(review, "seller_reply").strip();
        items.add(obj(
            "id", Long.toString(child), "order_no", Long.toString(parent),
            "product_id", Long.toString(productId), "sku", str(product, "sku_code"),
            "product_name", str(product, "product_name"), "rating", Integer.parseInt(stars),
            "content", str(review, "buyer_feedback"), "review_date", date,
            "platform_replied", !reply.isEmpty(), "raw", obj("reply_body", reply, "buyer_fb_date", feedbackTime)));
      }
    }
    // A full order page can contain zero reviews. Continue based on orders, not ratings.
    boolean more = offset + rows.size() < total;
    return obj("items", items, "orders_read", rows.size(), "has_more", more,
               "cursor", obj("page", more ? page + 1 : 1));
  }

  private String setting(String key, String system) {
    String value = credentials.resolve(key, system);
    if (value == null || value.isBlank()) throw GatewayException.config("未配置速卖通卖家凭据 " + key);
    return value.strip();
  }

  private Map<String, Object> call(String method, String field, Map<String, Object> body,
                                   String appKey, String token, String secret) {
    var form = new TreeMap<String, String>();
    form.put("method", method);
    form.put("timestamp", Long.toString(System.currentTimeMillis()));
    form.put("app_key", appKey);
    form.put("session", token);
    form.put("format", "json");
    form.put("v", "2.0");
    form.put("sign_method", "sha256");
    form.put(field, write(body));
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      form.forEach((key, value) -> mac.update((key + value).getBytes(StandardCharsets.UTF_8)));
      form.put("sign", HexFormat.of().withUpperCase().formatHex(mac.doFinal()));
    } catch (GeneralSecurityException e) {
      throw GatewayException.config("速卖通请求签名不可用");
    }
    var response = map(http.form(URL, form, Map.of()));
    if (response.containsKey("error_response") || response.containsKey("error"))
      throw invalidData("卖家接口请求被拒绝，请核对授权和调用额度");
    Object payload = response.get(method.replace('.', '_') + "_response");
    if (!(payload instanceof Map)) throw invalidData("缺少接口响应");
    return map(payload);
  }

  private static List<?> rows(Object value, String key) {
    Object data = value instanceof Map ? map(value).get(key) : value;
    if (!(data instanceof List<?> list) || list.stream().anyMatch(row -> !(row instanceof Map)))
      throw invalidData("缺少有效的明细列表");
    return list;
  }

  private static long id(Map<String, Object> row, String field) {
    try {
      long id = Long.parseLong(str(row, field));
      if (id > 0) return id;
    } catch (NumberFormatException ignored) {
      // Reject malformed identities before accepting any entries from this page.
    }
    throw invalidData("缺少有效的订单或商品编号");
  }

  private static GatewayException invalidData(String detail) {
    return new GatewayException(502, "upstream_error", "速卖通评价同步失败，" + detail, false);
  }
}
