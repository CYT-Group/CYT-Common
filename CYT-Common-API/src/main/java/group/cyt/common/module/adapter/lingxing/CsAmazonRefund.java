package group.cyt.common.module.adapter.lingxing;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.AdapterDispatcher;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.grant.service.AuthorizationService;
import group.cyt.common.module.registry.service.OperationRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** The GET probe cannot invoke a refund. The normal executor rechecks the caller before any claim. */
@RestController
public class CsAmazonRefund {
  public static final String OP = "lingxing.refund.create";
  private static final String PATH = "/integrations/lingxing/refund/create";
  private final AuthenticationService authentication;
  private final OperationRegistry registry;
  private final AuthorizationService grants;
  private final AdapterDispatcher adapters;
  private final TestWritePolicy policy;
  private final GatewaySettings settings;
  private final LingxingAdapter lingxing;

  public CsAmazonRefund(AuthenticationService authentication, OperationRegistry registry,
      AuthorizationService grants, AdapterDispatcher adapters, TestWritePolicy policy,
      GatewaySettings settings, LingxingAdapter lingxing) {
    this.authentication = authentication;
    this.registry = registry;
    this.grants = grants;
    this.adapters = adapters;
    this.policy = policy;
    this.settings = settings;
    this.lingxing = lingxing;
  }

  @GetMapping("/integrations/lingxing/refund/cs-readiness")
  public Map<String,Object> readiness(HttpServletRequest request, HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    String system = authentication.system(request);
    if (!"cs".equals(system)) throw GatewayException.forbidden("仅限 CS 核对 Amazon 退款权限");
    var op = registry.get(OP);
    grants.check(system, op);
    if (!settings.production()) return Map.of("operation", OP, "mode", "test_read_only");
    policy.requireCsAmazon(system, request, adapters.mock(op));
    lingxing.checkCsAmazonAccount();
    return Map.of("operation", OP, "mode", "cs_approved_only");
  }

  public static void requireExecution(TestWritePolicy policy, String system, boolean mock,
      Map<String,Object> params, String idempotencyKey) {
    if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs))
      throw GatewayException.forbidden("仅限 CS 的退款执行请求");
    var request = attrs.getRequest();
    policy.requireCsAmazon(system, request, mock);
    if (!"POST".equals(request.getMethod()) || !PATH.equals(request.getRequestURI())
        || idempotencyKey == null || !idempotencyKey.equals(request.getHeader("Idempotency-Key"))
        || !idempotencyKey.matches("cs-amazon-rma:[1-9][0-9]{0,18}:[0-9]{3}-[0-9]{7}-[0-9]{7}")
        || !idempotencyKey.endsWith(":" + JsonUtils.str(params, "amazonOrderId")))
      throw GatewayException.forbidden("仅限 CS 对已审批的 Amazon 原单发起单笔回写");
    validate(params);
  }

  private static void require(boolean ok) {
    if (!ok) throw GatewayException.invalid("请核对已审批的 Amazon 订单、单行商品本金、币种和数量");
  }

  public static void validate(Map<String,Object> p) {
    require("default".equals(p.get("account")) && p.get("sid") instanceof Number
        && p.get("sid").toString().matches("[1-9][0-9]{0,17}")
        && JsonUtils.str(p, "amazonOrderId").matches("[0-9]{3}-[0-9]{7}-[0-9]{7}"));
    String time = JsonUtils.str(p,"purchaseDateLocal");
    require(time.matches("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}"));
    try {
      LocalDateTime.parse(time.replace(' ', 'T'), DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    } catch (DateTimeParseException e) {
      throw GatewayException.invalid("领星订单购买时间无效");
    }
    var item = single(p.get("data"));
    require(item.keySet().equals(Set.of("orderItemId","asin","sellerSku","title","quantityOrdered",
        "quantityShipped","reason","itemList")));
    require(item.get("orderItemId") instanceof String id && id.matches("[0-9]{1,32}")
        && item.get("asin") instanceof String asin && asin.matches("[A-Z0-9]{10}")
        && item.get("sellerSku") instanceof String sku && !sku.isBlank()
        && item.get("title") instanceof String
        && item.get("reason") instanceof String reason && Set.of("CustomerReturn","GeneralAdjustment").contains(reason)
        && item.get("quantityOrdered") instanceof Number qty && qty.toString().matches("[1-9][0-9]{0,7}")
        && qty.equals(item.get("quantityShipped")));
    var fee = single(item.get("itemList"));
    require(fee.keySet().equals(Set.of("type","currencyCode","returnAmount"))
        && "Principal".equals(fee.get("type"))
        && fee.get("currencyCode") instanceof String currency && currency.matches("[A-Z]{3}")
        && fee.get("returnAmount") instanceof String amount
        && amount.matches("(0|[1-9][0-9]{0,11})\\.[0-9]{2}") && new BigDecimal(amount).signum() > 0);
  }

  private static Map<String,Object> single(Object data) {
    require(data instanceof List<?> items && items.size()==1 && items.get(0) instanceof Map<?,?>);
    return JsonUtils.map(((List<?>) data).get(0));
  }
}
