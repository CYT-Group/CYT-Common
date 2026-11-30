package group.cyt.common.module.adapter.support;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class TestWritePolicy {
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

  public boolean authorizeCsOrderUpdate(String system, String store, String apiKeyId) {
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
