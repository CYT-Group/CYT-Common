package group.cyt.common.module.adapter.support;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import java.util.Locale;
import java.util.Map;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class TestWritePolicy {
  public static final String CS_LIVE_REFUND_SYSTEM = "cs_kiiboom_refund";
  public static final String SHOPIFY_REFUND_CREATE = "shopify.refunds.create";
  public static final String WINIT_QUOTE_DRAFT = "winit.returns.quote_draft";
  public static final String WINIT_RETURN_CREATE = "winit.returns.create";
  private static final Pattern WINIT_APPROVAL_KEY =
      Pattern.compile("(?<original>workflow:[1-9][0-9]{0,18})(?::retry-after:(?<attempt>[1-9][0-9]{0,18}))?");
  private static final Pattern WINIT_WAREHOUSE_CODE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,39}");
  private static final Pattern CS_CASE_NUMBER = Pattern.compile("RMA-CS-[0-9]{8}-[0-9]{2,}");
  // 与 CS request_data 保持一致，业务号由同一试算指纹的前 24 位生成。
  private static final Pattern QUOTE_KEY = Pattern.compile("rma-quote:([0-9a-f]{24})[0-9a-f]{40}");

  /**
   * A platform not listed here derives {@code GATEWAY_TEST_<PLATFORM>_ACCOUNTS}. The explicit
   * entries exist because one shared fallback variable is a trap: the Python gateway chose the list
   * with a Gmail-or-Shopify ternary, Lingxing fell onto the Gmail side, and its calls stayed
   * Forbidden after operators had already whitelisted the right accounts.
   */
  private static final Map<String, String> TARGET_ENV =
      Map.of(
          "shopify", "GATEWAY_TEST_SHOPIFY_STORES",
          "gmail", "GATEWAY_TEST_GMAIL_ACCOUNTS",
          "lingxing", "GATEWAY_TEST_LINGXING_ACCOUNTS",
          // Winit writes are gated by the return destination warehouse — the only handle on where
          // the parcel actually goes — not by an account.
          "winit", "GATEWAY_TEST_WINIT_WAREHOUSES");

  private final GatewaySettings settings;

  public TestWritePolicy(GatewaySettings settings) {
    this.settings = settings;
  }

  public void requireCsAmazon(String system, jakarta.servlet.http.HttpServletRequest request, boolean mock) {
    String auth = request.getHeader("Authorization");
    String pin = settings.get("GATEWAY_CS_AMAZON_REFUND_TOKEN_SHA256");
    if (!settings.production() || mock || !"cs".equals(system) || auth == null
        || group.cyt.common.module.auth.service.AuthenticationService.authenticatedApiKeyId().isBlank()
        || !auth.startsWith("Bearer cyt_") || !pin.matches("[0-9a-f]{64}")
        || !group.cyt.common.core.util.JsonUtils.equal(
            pin, group.cyt.common.core.util.JsonUtils.sha(auth.substring(7).trim())))
      throw GatewayException.forbidden("仅限已认证的 CS 正式服务执行 Amazon 退款");
  }

  public boolean authorizeCsOrderUpdate(String system, String store, String apiKeyId) {
    // The executor checks the operation grant first. The adapter then verifies the
    // credential, actual shop domain and write_orders scope for this specific store.
    if (GatewaySettings.isProductionName(settings.current()) && "cs".equals(system)) {
      if (apiKeyId.isBlank()
          || !apiKeyId.equals(settings.get("GATEWAY_CS_SHOPIFY_ORDER_WRITEBACK_KEY_ID")))
        throw GatewayException.forbidden("正式店铺订单回写需要 CS 专用调用密钥");
      if (!store.toLowerCase(Locale.ROOT).matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.myshopify\\.com"))
        throw GatewayException.forbidden("订单回写需指定已授权的 Shopify 店铺域名");
      return true;
    }
    if (!settings.current().equals("test")
        || settings.production()
        || settings.csv("GATEWAY_CS_SHOPIFY_ORDER_WRITEBACK_STORES", "").stream()
            .noneMatch(store::equalsIgnoreCase)) return false;
    if (!system.equals("cs")
        || apiKeyId.isBlank()
        || !apiKeyId.equals(settings.get("GATEWAY_CS_SHOPIFY_ORDER_WRITEBACK_KEY_ID")))
      throw GatewayException.forbidden("正式店铺订单回写需要 CS 专用调用密钥");
    return true;
  }

  public boolean authorizeCsOrderCancel(String system, String store, String apiKeyId) {
    if (!settings.production()) return false;
    if (settings.csv("GATEWAY_CS_SHOPIFY_ORDER_CANCEL_STORES", "").stream()
        .noneMatch(store::equalsIgnoreCase))
      throw GatewayException.forbidden("该店铺未开通正式 Shopify 取消订单");
    if (!system.equals("cs")
        || apiKeyId.isBlank()
        || !apiKeyId.equals(settings.get("GATEWAY_CS_SHOPIFY_ORDER_CANCEL_KEY_ID")))
      throw GatewayException.forbidden("正式 Shopify 取消订单需要 CS 指定调用密钥");
    return true;
  }

  public boolean authorizeCsLiveRefund(
      String system, String operation, String store, String apiKeyId) {
    boolean productionRefund = SHOPIFY_REFUND_CREATE.equals(operation) && settings.production();
    boolean dynamicStores = productionRefund
        && settings.flag("GATEWAY_CS_SHOPIFY_LIVE_REFUND_DYNAMIC_STORES", false);
    boolean listedStore = productionRefund
        && settings.csv("GATEWAY_CS_SHOPIFY_LIVE_REFUND_STORES", "").stream()
            .anyMatch(store::equalsIgnoreCase);
    boolean dedicatedCaller = CS_LIVE_REFUND_SYSTEM.equals(system);
    if (!dedicatedCaller && !dynamicStores && !listedStore) return false;
    boolean primaryKey = apiKeyId.equals(settings.get("GATEWAY_CS_SHOPIFY_LIVE_REFUND_KEY_ID"));
    boolean legacyKey = dynamicStores && listedStore
        && apiKeyId.equals(settings.get("GATEWAY_CS_SHOPIFY_LIVE_REFUND_LEGACY_KEY_ID"));
    if (!dedicatedCaller || apiKeyId.isBlank() || !(primaryKey || legacyKey))
      throw GatewayException.forbidden("正式 Shopify 退款需要 CS 专用调用密钥");
    if (!(dynamicStores || listedStore)
        || !store.toLowerCase(Locale.ROOT).matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.myshopify\\.com"))
      throw GatewayException.forbidden("此凭据仅允许对已授权正式店铺发起 Shopify 退款");
    return true;
  }

  /** 仅允许已通过操作授权的 CS 服务保存试算草稿。必须在占用幂等键前校验。 */
  public boolean authorizeCsWinitDraft(
      String system, String apiKeyId, boolean mock, String key, Map<String, Object> params) {
    if (!settings.production()) return false;
    if (!"cs".equals(system) || apiKeyId.isBlank() || mock)
      throw GatewayException.forbidden("正式万邑通试算仅允许已授权的 CS 服务调用");
    var match = QUOTE_KEY.matcher(key == null ? "" : key);
    if (!Boolean.TRUE.equals(params.get("confirm"))
        || !match.matches()
        || !("CSQ-" + match.group(1)).equals(params.get("reference")))
      throw GatewayException.invalid("请确认试算并核对草稿引用和幂等键");
    return true;
  }

  /**
   * CS 在人工审批后按审批记录 ID 发起建单。仓库与调用身份在登记幂等键前核对，
   * 避免未授权的申请占用后续重试所需的键。
   *
   * @param system 已认证的系统
   * @param apiKeyId 已认证的服务密钥编号
   * @param mock 是否模拟调用
   * @param key CS 生成的审批幂等键
   * @param params 已通过操作参数校验的退货资料
   * @return 是否进入 CS 正式建单流程
   * @throws GatewayException 身份、仓库或审批资料不符合要求
   */
  public boolean authorizeCsWinitCreate(
      String system, String apiKeyId, boolean mock, String key, Map<String, Object> params) {
    if (!settings.production()) {
      return false;
    }
    if (!"cs".equals(system) || mock || apiKeyId == null || apiKeyId.isBlank()
        || !apiKeyId.equals(settings.get("GATEWAY_CS_WINIT_CREATE_KEY_ID"))) {
      throw GatewayException.forbidden("万邑通正式建单需要 CS 指定服务密钥");
    }
    // 只有配置项单独为 * 才放行全部收货仓。请求仍须指定一个具体仓码。
    var warehouses = settings.csv("GATEWAY_CS_WINIT_CREATE_WAREHOUSES", "");
    boolean allWarehouses = warehouses.size() == 1 && "*".equals(warehouses.getFirst());
    if (!(params.get("warehouseCode") instanceof String warehouse)
        || !WINIT_WAREHOUSE_CODE.matcher(warehouse).matches()
        || (!allWarehouses && !warehouses.contains(warehouse))) {
      throw GatewayException.forbidden("CS 未开通该收货仓的万邑通正式建单权限");
    }
    if (!Boolean.TRUE.equals(params.get("confirm")) || key == null
        || !WINIT_APPROVAL_KEY.matcher(key).matches()
        || !CS_CASE_NUMBER.matcher(String.valueOf(params.get("customerOrderNo"))).matches()) {
      throw GatewayException.invalid("请通过 CS 售后单审批后建单，并使用原审批请求号");
    }
    return true;
  }

  /** 仅正式 CS 建单使用，重试编号来自已核对且作废的本地面单记录。 */
  public static MatchResult winitRetry(String key) {
    var match = WINIT_APPROVAL_KEY.matcher(key);
    return match.matches() && match.group("attempt") != null ? match.toMatchResult() : null;
  }

  public void requireTarget(String platform, String target) {
    // The legacy Lingxing integration is explicitly read-only, including test accounts.
    // Keep the same boundary when switching between independently deployed gateways.
    if (platform.equals("lingxing"))
      throw GatewayException.forbidden("领星接入为只读：退款与工单写回已禁用，环境变量不能放开");
    String name =
        TARGET_ENV.getOrDefault(
            platform, "GATEWAY_TEST_" + platform.toUpperCase(Locale.ROOT) + "_ACCOUNTS");
    if (!settings.flag("GATEWAY_ENABLE_TEST_WRITES", false)
        || target.isBlank()
        || settings.csv(name, "").stream().noneMatch(target::equalsIgnoreCase))
      throw GatewayException.forbidden("正式业务数据只读：写入只允许显式配置的测试账号");
  }

  public boolean authorizeCsDraftOrder(String system, String store, String apiKeyId) {
    if (!settings.production()
        || settings.csv("GATEWAY_CS_SHOPIFY_DRAFT_ORDER_STORES", "").stream().noneMatch(store::equalsIgnoreCase))
      return false;
    if (!system.equals("cs") || apiKeyId.isBlank()
        || !apiKeyId.equals(settings.get("GATEWAY_CS_SHOPIFY_DRAFT_ORDER_KEY_ID")))
      throw GatewayException.forbidden("正式 Shopify 草稿操作需要 CS 专用调用密钥");
    return true;
  }

  public void requireTestDraftRecipient(String recipient) {
    if (recipient.isBlank() || settings.csv("GATEWAY_TEST_SHOPIFY_INVOICE_RECIPIENTS", "").stream()
        .noneMatch(recipient::equalsIgnoreCase))
      throw GatewayException.forbidden("测试账单只能发送到已登记的测试邮箱");
  }
}
