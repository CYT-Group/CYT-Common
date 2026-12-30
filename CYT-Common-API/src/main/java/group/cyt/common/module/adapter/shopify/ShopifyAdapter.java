package group.cyt.common.module.adapter.shopify;

import static group.cyt.common.module.adapter.shopify.ShopifyQuery.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.PlatformAdapter;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.registry.model.OperationDefinition;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

@Component
public class ShopifyAdapter implements PlatformAdapter {
  private record Client(String store, String url, Map<String, String> headers) {}

  private final CredentialService credentials;
  private final UpstreamHttp http;
  private final TestWritePolicy writePolicy;

  public ShopifyAdapter(
      CredentialService credentials, UpstreamHttp http, TestWritePolicy writePolicy) {
    this.credentials = credentials;
    this.http = http;
    this.writePolicy = writePolicy;
  }

  public boolean supports(String platform) {
    return platform.equals("shopify");
  }

  private static String normalize(String s) {
    return s == null ? "" : s.trim().replaceFirst("^https?://", "").replaceAll("/+$", "");
  }

  public Object invoke(OperationDefinition op, Map<String, Object> p, String system) {
    return invoke(op, p, system, false);
  }

  public Object invokeCsOrderWriteback(OperationDefinition op, Map<String, Object> p, String system) {
    if (TestWritePolicy.CS_LIVE_REFUND_SYSTEM.equals(system)
        && TestWritePolicy.SHOPIFY_REFUND_CREATE.equals(op.key())) {
      if (JsonUtils.bool(p.get("restock")))
        throw GatewayException.invalid("订单页退款暂不支持同时退回库存");
      if (JsonUtils.str(p, "currency").isBlank())
        throw GatewayException.invalid("正式 Shopify 退款需要 CS 提供订单金额币种");
      return invoke(op, p, "cs", true);
    }
    if (!system.equals("cs")
        || !(op.key().equals("shopify.orders.update") || op.key().equals("shopify.orders.cancel")
            || op.key().equals("shopify.orders.release_hold")
            || (op.key().startsWith("shopify.draft_orders.") && !op.readOnly())))
      throw GatewayException.forbidden("正式店铺回写需要 CS 指定操作");
    return invoke(op, p, system, true);
  }

  private Object invoke(
      OperationDefinition op, Map<String, Object> p, String system, boolean csOrderWriteback) {
    String requested = normalize(JsonUtils.str(p, "store"));
    // 一个调用方身份按请求里的店铺自动取该店铺的专属凭据：上线时只需配置
    // SHOPIFY_<店铺>_STORE / _ACCESS_TOKEN，不必为每个店铺登记一个接入系统。
    // 找不到对应店铺凭据时保持原行为（下面按「店铺不一致」拒绝），不会串到别的店。
    String credentialSystem = system;
    if (!requested.isBlank()
        && !normalize(credentials.resolve("SHOPIFY_STORE", system)).equalsIgnoreCase(requested)) {
      if (credentials.requiresDedicated("shopify", system))
        throw GatewayException.forbidden("请求店铺与调用系统的专属店铺不一致");
      String scoped = credentials.systemForStore("SHOPIFY_STORE", requested);
      if (scoped != null) credentialSystem = scoped;
    }
    if (credentialSystem.startsWith("cs_") && !system.equals("cs"))
      throw GatewayException.forbidden("此 Shopify 店铺授权仅供客服系统使用");
    String actual = normalize(credentials.required("SHOPIFY_STORE", credentialSystem));
    if (!actual.matches("[A-Za-z0-9][A-Za-z0-9.-]*"))
      throw GatewayException.config("Shopify 店铺域名无效");
    if (!requested.isBlank() && !actual.equalsIgnoreCase(requested))
      throw GatewayException.forbidden("请求店铺与实际授权店铺不一致");
    String version = credentials.resolve("SHOPIFY_API_VERSION", credentialSystem);
    if (version.isBlank()) version = "2026-07";
    if (!version.matches("[0-9]{4}-[0-9]{2}")) throw GatewayException.config("Shopify API 版本格式无效");
    String key = op.key().substring(8);
    if (key.equals("orders.list") && p.containsKey("card_last4")) {
      if (!"cs".equals(system)) throw GatewayException.forbidden("仅客服系统可同步卡号后四位");
      if (Boolean.TRUE.equals(p.get("confirmations_only")))
        throw GatewayException.invalid("确认单号与卡号回填不能同时请求");
    }
    boolean liveRefund = csOrderWriteback && key.equals("refunds.create");
    boolean holds = key.equals("orders.holds") || key.equals("orders.release_hold");
    if (holds && !"cs".equals(system)) throw GatewayException.forbidden("仅客服系统可处理订单暂缓发货");
    boolean verifyShop = liveRefund || holds || (csOrderWriteback && key.equals("orders.update"));
    Client c =
        new Client(
            actual,
            "https://" + actual + "/admin/api/" + version + "/graphql.json",
            Map.of(
                "X-Shopify-Access-Token",
                ShopifyStoreAccess.token(
                    credentials, http, credentialSystem, actual,
                    verifyShop && !credentialSystem.equals(system))));
    boolean draftsOperation = key.startsWith("draft_orders.");
    boolean draftInspection = key.equals("draft_orders.inspect") || key.equals("draft_orders.shipping_rates");
    if (!csOrderWriteback && !op.readOnly()) {
      writePolicy.requireTarget("shopify", requested);
      if (key.equals("draft_orders.invoice"))
        writePolicy.requireTestDraftRecipient(JsonUtils.str(p, "email"));
    }
    if (holds) {
      // The same query verifies the store and fulfillment scopes and resolves the order's holds.
      var service = new ShopifyOrderHolds(c.store(), (document, variables) -> graphql(c, document, variables));
      return key.equals("orders.holds") ? service.inspect(p) : service.release(p);
    }
    boolean calculateDraft = key.equals("draft_orders.calculate");
    if (csOrderWriteback || draftInspection || calculateDraft || (draftsOperation && !op.readOnly())) {
      var access = graphql(c, verifyShop
          ? "{ shop { myshopifyDomain } currentAppInstallation { accessScopes { handle } } }"
          : "{ currentAppInstallation { accessScopes { handle } } }", Map.of());
      if (verifyShop
          && !c.store().equalsIgnoreCase(JsonUtils.str(JsonUtils.map(access.get("shop")), "myshopifyDomain")))
        throw GatewayException.forbidden(liveRefund ? "Shopify 实际授权店铺与申请退款店铺不一致"
            : "Shopify 实际授权店铺与订单回写店铺不一致");
      var installation = JsonUtils.map(access.get("currentAppInstallation"));
      String scope = draftInspection ? "read_draft_orders"
          : (draftsOperation ? "write_draft_orders" : "write_orders");
      if (!ShopifyStoreAccess.hasScope(installation, scope)
          && !(draftInspection && ShopifyStoreAccess.hasScope(installation, "write_draft_orders")))
        throw GatewayException.forbidden("Shopify 应用缺少权限（" + scope + "）");
    }
    if (draftsOperation) {
      var drafts = new ShopifyDraftOrders(c.store(), (q, v) -> {
        var result = request(c, q, v);
        if (key.equals("draft_orders.create") || calculateDraft) {
          ShopifyDraftOrders.checkCreateErrors(result);
        }
        return graphqlData(result);
      });
      return switch (key) {
        case "draft_orders.calculate" -> drafts.calculate(p);
        case "draft_orders.shipping_rates" -> drafts.shippingRates(p);
        case "draft_orders.lookup" -> drafts.lookup(p);
        case "draft_orders.copy_source" -> drafts.source(p);
        case "draft_orders.inspect" -> drafts.inspect(p);
        case "draft_orders.create" -> drafts.create(p);
        case "draft_orders.update_items" -> drafts.updateItems(p);
        case "draft_orders.invoice" -> drafts.finalize("invoice", p);
        case "draft_orders.complete" -> drafts.finalize("complete", p);
        case "draft_orders.delete" -> drafts.delete(p);
        default -> throw GatewayException.config("未知 Shopify 草稿操作");
      };
    }
    return switch (key) {
      case "orders.get" -> Boolean.TRUE.equals(p.get("events_only"))
          ? getOrderActivity(c, p, "cs".equals(system)) : getOrder(c, p, "cs".equals(system));
      case "orders.tags" -> ShopifyOrderTags.read(c.store(), JsonUtils.str(p, "tag_query"),
          (document, variables) -> graphql(c, document, variables));
      case "products.get" ->
          JsonUtils.obj(
              "product",
              query(c, PRODUCT, JsonUtils.obj("id", p.get("product_id"))).get("product"),
              "mock",
              false);
      case "orders.list", "products.list", "returns.list", "refunds.list" -> list(c, key, p);
      case "disputes.list" ->
          new ShopifyDisputes(c.store(), (query, variables) -> request(c, query, variables)).list(p);
      case "orders.update" -> {
        if (p.get("tags_add") != null || p.get("tags_remove") != null)
          yield changeOrderTags(c, p);
        var input = JsonUtils.obj("id", p.get("order_id"));
        for (String field : List.of("note", "tags", "email"))
          if (p.get(field) != null) input.put(field, p.get(field));
        if (p.get("shipping_address") != null)
          input.put("shippingAddress", address(JsonUtils.map(p.get("shipping_address"))));
        var r = block(query(c, ORDER_UPDATE, JsonUtils.obj("input", input)), "orderUpdate");
        yield JsonUtils.obj("order", r.get("order"), "mock", false);
      }
      case "inventory.set" -> {
        var input =
            JsonUtils.obj(
                "name",
                "available",
                "reason",
                p.get("reason"),
                "quantities",
                List.of(
                    JsonUtils.obj(
                        "inventoryItemId",
                        p.get("inventory_item_id"),
                        "locationId",
                        p.get("location_id"),
                        "quantity",
                        p.get("available"))));
        block(query(c, INVENTORY, JsonUtils.obj("input", input)), "inventorySetQuantities");
        yield JsonUtils.obj("ok", true, "errors", List.of(), "mock", false);
      }
      case "orders.create" -> create(c, p);
      case "orders.cancel" -> cancelOrder(c, p);
      case "refunds.create" -> liveRefund ? liveRefund(c, p) : refund(c, p);
      case "refunds.quote" -> new ShopifyRefundMethods((q, v) -> graphql(c, q, v)).quote(p);
      case "refunds.execute_plan" ->
          new ShopifyRefundMethods((q, v) -> graphql(c, q, v)).execute(p);
      case "store_credit.credit" -> new ShopifyRefundMethods((q, v) -> graphql(c, q, v)).credit(p);
      default -> throw GatewayException.config("未知 Shopify 操作: " + key);
    };
  }

  private Object changeOrderTags(Client c, Map<String, Object> p) {
    var add = JsonUtils.list(p.get("tags_add"));
    var remove = JsonUtils.list(p.get("tags_remove"));
    var data = query(c, ORDER_TAGS_DELTA, JsonUtils.obj("id", p.get("order_id"),
        "add", add, "remove", remove, "adding", !add.isEmpty(), "removing", !remove.isEmpty()));
    // Shopify executes top-level mutation fields serially. Check every requested field before
    // taking the last node as the authoritative snapshot, including tags set by other apps.
    Map<String, Object> node = Map.of();
    for (String field : List.of("tagsRemove", "tagsAdd")) {
      if ((field.equals("tagsRemove") ? remove : add).isEmpty()) continue;
      node = JsonUtils.map(block(data, field).get("node"));
      if (!Objects.equals(p.get("order_id"), node.get("id")) || !(node.get("tags") instanceof List<?>)
          || JsonUtils.str(node, "updatedAt").isBlank())
        throw new GatewayException(502, "upstream_error", "Shopify 未确认订单标签，需重新读取", false);
    }
    return JsonUtils.obj("store", c.store(), "order", node, "mock", false);
  }

  private Object cancelOrder(Client c, Map<String, Object> p) {
    String id = JsonUtils.str(p, "order_id");
    String method = JsonUtils.str(p, "refund_method");
    var snapshot = query(c, ORDER_CANCEL_STATE, JsonUtils.obj("id", id));
    var order = JsonUtils.map(snapshot.get("order"));
    if (!c.store().equalsIgnoreCase(JsonUtils.str(JsonUtils.map(snapshot.get("shop")), "myshopifyDomain"))
        || !id.equals(order.get("id")))
      return cancellationRejected(c, id, "无法在目标 Shopify 店铺确认该订单");
    if (!Objects.equals(p.get("updated_at"), order.get("updatedAt")))
      return cancellationRejected(c, id, "Shopify 订单已更新，请重新核对");
    if (!order.containsKey("cancelledAt") || order.get("cancelledAt") != null
        || !Set.of("UNFULFILLED", "ON_HOLD").contains(JsonUtils.str(order, "displayFulfillmentStatus"))
        || !(order.get("fulfillments") instanceof List<?> fulfillments)
        || fulfillments.stream().anyMatch(entry -> !Set.of("CANCELLED", "FAILURE", "ERROR")
            .contains(JsonUtils.str(JsonUtils.map(entry), "status"))))
      return cancellationRejected(c, id, "订单已取消或已进入履约流程");
    if (!"later".equals(method)) {
      String currency = JsonUtils.str(p, "currency");
      if (!"PAID".equals(order.get("displayFinancialStatus"))
          || currency.isBlank() || !refundAmountMatches(order, currency, JsonUtils.str(p, "amount")))
        return cancellationRejected(c, id, "可退款金额已变化或订单已有退款，请重新核对");
      if ("credit".equals(method) && JsonUtils.str(JsonUtils.map(order.get("customer")), "id").isBlank())
        return cancellationRejected(c, id, "店铺余额退款需要关联 Shopify 客户");
    }
    var refundMethod = switch (method) {
      case "original" -> JsonUtils.obj("originalPaymentMethodsRefund", true);
      case "credit" -> JsonUtils.obj("storeCreditRefund", Map.of());
      case "later" -> JsonUtils.obj("originalPaymentMethodsRefund", false);
      default -> throw GatewayException.config("未知 Shopify 取消退款方式");
    };
    var response = query(c, ORDER_CANCEL, JsonUtils.obj("orderId", id,
        "reason", p.get("reason"), "refundMethod", refundMethod, "restock", p.get("restock"),
        "notifyCustomer", p.get("notify_customer"), "staffNote", p.get("staff_note")));
    var result = JsonUtils.map(response.get("orderCancel"));
    var errors = JsonUtils.list(result.get("orderCancelUserErrors"));
    if (errors.isEmpty()) errors = JsonUtils.list(result.get("userErrors"));
    if (!errors.isEmpty())
      return cancellationRejected(c, id, JsonUtils.str(JsonUtils.map(errors.getFirst()), "message"));
    var job = JsonUtils.map(result.get("job"));
    if (JsonUtils.str(job, "id").isBlank())
      throw new GatewayException(502, "upstream_error", "Shopify 未确认取消任务", false);
    return JsonUtils.obj("order_id", id, "store", c.store(), "accepted", true, "job", job, "mock", false);
  }

  private static Object cancellationRejected(Client c, String id, String message) {
    return JsonUtils.obj("order_id", id, "store", c.store(), "accepted", false, "message", message, "mock", false);
  }

  private static boolean refundAmountMatches(Map<String, Object> order, String currency, String expected) {
    if (!currency.equals(JsonUtils.at(order, "totalReceivedSet.presentmentMoney.currencyCode"))
        || !currency.equals(JsonUtils.at(order, "totalRefundedSet.presentmentMoney.currencyCode")))
      return false;
    try {
      var received = new BigDecimal(Objects.toString(JsonUtils.at(order, "totalReceivedSet.presentmentMoney.amount"), ""));
      var refunded = new BigDecimal(Objects.toString(JsonUtils.at(order, "totalRefundedSet.presentmentMoney.amount"), ""));
      return received.signum() > 0 && refunded.signum() == 0
          && received.compareTo(new BigDecimal(expected)) == 0;
    } catch (NumberFormatException ex) {
      return false;
    }
  }

  private Map<String, Object> query(Client c, ShopifyQuery query, Map<String, Object> variables) {
    return graphql(c, query.document(), variables);
  }

  private Map<String, Object> graphql(Client c, String query, Map<String, Object> variables) {
    return graphqlData(request(c, query, variables));
  }

  private static Map<String, Object> graphqlData(Map<String, Object> result) {
    if (!JsonUtils.list(result.get("errors")).isEmpty()) throw graphqlFailure();
    return JsonUtils.map(result.get("data"));
  }

  private static GatewayException graphqlFailure() {
    return new GatewayException(502, "upstream_error", "Shopify GraphQL 调用失败，请核对应用权限与参数", false);
  }

  private Map<String, Object> request(Client c, String query, Map<String, Object> variables) {
    return http.object(
        "POST", c.url(), c.headers(), JsonUtils.obj("query", query, "variables", variables));
  }

  private static final String CONTACT_EMAIL =
      "([\\p{L}\\p{N}.!#$%&'*+/=?^_{|}~-]{1,64}@[\\p{L}\\p{N}-]+(?:\\.[\\p{L}\\p{N}-]+)+)";
  // 必须匹配订单联系邮箱的完整变更描述，避免取到员工、发件人或链接属性中的邮箱。
  private static final Pattern ORDER_EMAIL_CHANGE = Pattern.compile(
      "(?:\\border(?:'s)?(?: (?:contact )?email(?: address)?)? from |订单的?(?:联系)?(?:邮箱|电子邮件地址)\\s*从\\s*)"
          + CONTACT_EMAIL + "(?: to |\\s*(?:更改为|修改为|更新为|改为|改成|改到)\\s*)" + CONTACT_EMAIL + "\\s*[.。]?$",
      Pattern.CASE_INSENSITIVE);

  // 仅客服可见操作人、邮箱变更和经过筛选的事件详情。
  private static Object orderActivity(Object value, boolean forCs) {
    if (!(value instanceof Map<?, ?>)) return null;
    var order = JsonUtils.map(value);
    var events = JsonUtils.map(order.get("events"));
    if (!(events.get("nodes") instanceof List<?> nodes)) return JsonUtils.obj("id", order.get("id"));
    var result = new ArrayList<Map<String, Object>>();
    for (var node : nodes) {
      var row = JsonUtils.map(node);
      String action = JsonUtils.str(row, "action");
      var event = JsonUtils.obj("id", row.get("id"), "createdAt", row.get("createdAt"));
      if (Set.of("changed", "edited", "updated", "email").contains(action)) {
        String message = HtmlUtils.htmlUnescape(JsonUtils.str(row, "message").replaceAll("<[^>]*>", " "))
            .replace('\u00a0', ' ').replaceAll("\\s+", " ").strip();
        String label = message.toLowerCase(Locale.ROOT);
        if (label.matches(".*\\b(?:updated|changed|edited|added|removed) (?:the )?(?:contact )?email(?: address)? (?:for |on |of )?(?:this |the )?order\\b.*")
            || label.matches(".*\\b(?:updated|changed|edited) (?:(?:the|this) )?order(?:'s)? (?:contact )?email(?: address)? (?:from|to)\\b.*")
            || label.matches(".*(?:更新了?|修改了?|更改了?|将)(?:此|该)?订单的?(?:联系)?(?:邮箱|电子邮件地址).*")) {
          action = "email";
          if (forCs) {
            var change = ORDER_EMAIL_CHANGE.matcher(message);
            if (change.find() && change.group(1).length() <= 254 && change.group(2).length() <= 254) {
              event.put("emailChange", Map.of("before", change.group(1), "after", change.group(2)));
            }
          }
        } else if (label.matches(".*\\b(?:updated|changed|edited) (?:the )?shipping address (?:for|on|of) (?:this|the) order\\b.*")) {
          action = "address";
        }
      }
      event.put("action", action);
      if (forCs) {
        addActivityOperator(row, event);
        ShopifyActivityDetails.append(row, event);
      }
      result.add(event);
    }
    return JsonUtils.obj("id", order.get("id"), "events",
        JsonUtils.obj("nodes", result, "pageInfo", events.get("pageInfo")));
  }

  private static void addActivityOperator(Map<String, Object> row, Map<String, Object> event) {
    // BasicEvent.author is text, CommentEvent.author is a StaffMember. Never infer names from a message.
    Object author = row.containsKey("commentAuthor") ? JsonUtils.at(row, "commentAuthor.name") : row.get("author");
    String name = author instanceof String text ? text.strip() : "";
    String app = row.get("appTitle") instanceof String title ? title.strip() : "";
    boolean appOnly = Boolean.TRUE.equals(row.get("attributeToApp")) && Boolean.FALSE.equals(row.get("attributeToUser"));
    if (!name.isEmpty() && !appOnly) event.put("operator", name);
    else if (!app.isEmpty()) event.put("appTitle", app);
    else if (!name.isEmpty()) event.put("appTitle", name);
  }

  private Object getOrderActivity(Client c, Map<String, Object> p, boolean forCs) {
    var variables = JsonUtils.obj("id", p.get("order_id"));
    if (p.get("events_after") != null) variables.put("after", p.get("events_after"));
    if (forCs) {
      variables.put("withOperator", true);
      variables.put("withCommentAuthor", true);
      variables.put("withTimezone", true);
    }
    String document = """
        query OrderActivity($id: ID!, $after: String, $withOperator: Boolean! = false,
                            $withCommentAuthor: Boolean! = false, $withTimezone: Boolean! = false) {
          shop @include(if: $withTimezone) { ianaTimezone }
          order(id: $id) {
            id
            events(first: 50, after: $after, reverse: true) {
              nodes {
                id createdAt
                appTitle @include(if: $withOperator)
                attributeToApp @include(if: $withOperator)
                attributeToUser @include(if: $withOperator)
                ... on BasicEvent { action message author @include(if: $withOperator) }
                ... on BasicEvent @include(if: $withOperator) { secondaryMessage additionalContent }
                ... on CommentEvent @include(if: $withCommentAuthor) { commentAuthor: author { name } }
              }
              pageInfo { hasNextPage endCursor }
            }
          }
        }
        """;
    var response = request(c, document, variables);
    // 仅对当前页被明确拒绝的可选字段降级，不使用部分响应，也不掩盖订单权限问题。
    for (int attempt = 0; forCs && attempt < 2; attempt++) {
      var errors = JsonUtils.list(response.get("errors"));
      if (errors.isEmpty()) break;
      var retry = new LinkedHashMap<>(variables);
      for (var error : errors) {
        if (!"ACCESS_DENIED".equals(JsonUtils.at(error, "extensions.code"))) throw graphqlFailure();
        var path = JsonUtils.list(JsonUtils.at(error, "path"));
        if (path.contains("commentAuthor") && Boolean.TRUE.equals(variables.get("withCommentAuthor")))
          retry.put("withCommentAuthor", false);
        else if ((path.equals(List.of("shop")) || path.equals(List.of("shop", "ianaTimezone")))
            && Boolean.TRUE.equals(variables.get("withTimezone")))
          retry.put("withTimezone", false);
        else throw graphqlFailure();
      }
      variables = retry;
      response = request(c, document, variables);
    }
    var data = graphqlData(response);
    var result = JsonUtils.obj("order", orderActivity(data.get("order"), forCs),
        "store", c.store(), "mock", false, "events_only", true);
    if (Boolean.TRUE.equals(variables.get("withTimezone"))
        && JsonUtils.at(data, "shop.ianaTimezone") instanceof String zone && !zone.isBlank())
      result.put("timezone", zone.strip());
    return result;
  }

  private Object getOrder(Client c, Map<String, Object> p, boolean forCs) {
    var variables = JsonUtils.obj("id", p.get("order_id"));
    if (Boolean.TRUE.equals(p.get("fulfillment_origin_only"))) {
      // Read a shipped SKU's location without invoking full order enrichment.
      String document = """
          query FulfillmentOrigin($id: ID!) {
            order(id: $id) {
              id name
              fulfillments(first: 10) {
                status
                location { id name address { countryCode } }
                fulfillmentLineItems(first: 30) {
                  nodes { quantity lineItem { sku } }
                  pageInfo { hasNextPage }
                }
              }
            }
          }
          """;
      var response = request(c, document, variables);
      var errors = JsonUtils.list(response.get("errors"));
      if (!errors.isEmpty()) {
        for (var item : errors) {
          var error = JsonUtils.map(item);
          if ("ACCESS_DENIED".equals(JsonUtils.str(JsonUtils.map(error.get("extensions")), "code"))) {
            var path = JsonUtils.list(error.get("path"));
            String reason = path.contains("location") ? "location_access" : "fulfillment_access";
            // Never expose a partial set of shipments, upstream messages or customer data.
            return JsonUtils.obj("store", c.store(), "mock", false, "fulfillment_origin_only", true,
                "origin_unavailable", reason);
          }
        }
        throw new GatewayException(502, "upstream_error", "Shopify 发货记录读取失败", false);
      }
      var order = JsonUtils.map(response.get("data")).get("order");
      return JsonUtils.obj("order", order, "store", c.store(), "mock", false,
          "fulfillment_origin_only", true);
    }
    if (Boolean.TRUE.equals(p.get("include_fulfillment_origin"))) variables.put("withOrigin", true);
    if (Boolean.TRUE.equals(p.get("include_notice"))) variables.put("withNotice", true);
    if (Boolean.TRUE.equals(p.get("include_billing_address"))) variables.put("withBilling", true);
    // Shopify may reject optional fields one at a time. Discard the partial response
    // and retry only when every error identifies a new optional selection to omit.
    if (forCs && !Boolean.TRUE.equals(p.get("include_fulfillment_origin"))) {
      variables.put("withCheckout", true);
      // 仅客服主动打开账单详情时读取税号，不随列表同步。
      if (Boolean.TRUE.equals(variables.get("withBilling"))) {
        variables.put("withTax", true);
        variables.put("withInvoiceZone", true);
        variables.put("withInvoice", true);
      } else if (c.store().matches("epomaker(?:-[a-z]{2})?[.]myshopify[.]com")) {
        // 兼容仍按普通单笔查询生成发票的旧客服版本。
        variables.put("withInvoice", true);
      }
    }
    var response = request(c, ORDER.document(), variables);
    for (int attempt = 0; attempt < 4; attempt++) {
      var errors = JsonUtils.list(response.get("errors"));
      if (errors.isEmpty()) break;
      var retry = new LinkedHashMap<>(variables);
      for (var error : errors) {
        String option = deniedOrderOption(JsonUtils.map(error), variables);
        if (option == null) throw graphqlFailure();
        retry.put(option, false);
      }
      variables = retry;
      response = request(c, ORDER.document(), variables);
    }
    var data = graphqlData(response);
    var result = JsonUtils.obj("order", data.get("order"), "mock", false);
    if (Boolean.TRUE.equals(variables.get("withInvoiceZone"))
        && JsonUtils.at(data, "shop.ianaTimezone") instanceof String zone && !zone.isBlank()) {
      result.put("timezone", zone.strip());
    }
    if (Boolean.FALSE.equals(variables.get("withLocationDetails")))
      result.put("origin_unavailable", "location_access");
    return decorateOrderRead(result, c, "orders.get", p);
  }

  private static String deniedOrderOption(Map<String, Object> error, Map<String, Object> variables) {
    if (!"ACCESS_DENIED".equals(JsonUtils.at(error, "extensions.code"))) return null;
    var path = JsonUtils.list(error.get("path"));
    if ((path.equals(List.of("shop")) || path.equals(List.of("shop", "ianaTimezone")))
        && Boolean.TRUE.equals(variables.get("withInvoiceZone"))) return "withInvoiceZone";
    if (path.size() >= 2 && "order".equals(path.get(0)) && "localizationExtensions".equals(path.get(1))
        && Boolean.TRUE.equals(variables.get("withTax"))) return "withTax";
    if (path.size() < 4 || !"order".equals(path.get(0)) || !(path.get(2) instanceof Number))
      return null;
    if ("transactions".equals(path.get(1)) && "shopifyPaymentsSet".equals(path.get(3))
        && !Boolean.FALSE.equals(variables.get("withArn"))) return "withArn";
    if ("fulfillments".equals(path.get(1)) && "location".equals(path.get(3))
        && Boolean.TRUE.equals(variables.get("withOrigin"))
        && !Boolean.FALSE.equals(variables.get("withLocationDetails"))) {
      var fields = path.subList(4, path.size());
      if (fields.equals(List.of("name")) || fields.equals(List.of("address"))
          || fields.equals(List.of("address", "countryCode"))) return "withLocationDetails";
    }
    return null;
  }

  private Object decorateOrderRead(Object value, Client c, String key, Map<String, Object> p) {
    if (!key.equals("orders.get") && !key.equals("orders.list")) return value;
    var result = new LinkedHashMap<>(JsonUtils.map(value));
    int[] budget = {20};
    if (key.equals("orders.get")) {
      Object order = result.get("order");
      if (order instanceof Map<?, ?> && !Objects.equals(p.get("order_id"), JsonUtils.map(order).get("id")))
        throw new GatewayException(502, "upstream_error", "Shopify 返回订单与请求订单不一致", false);
      result.put("order", completeOrderLines(c, order, budget));
    } else {
      List<Object> items = new ArrayList<>();
      for (Object item : JsonUtils.list(result.get("items"))) items.add(completeOrderLines(c, item, budget));
      result.put("items", items);
    }
    result.put("store", c.store());
    return result;
  }

  private Map<String, Object> incompleteLines(Map<String, Object> order, String reason) {
    order.put("line_snapshot", JsonUtils.obj("complete", false, "reason", reason));
    return order;
  }

  /** Fetch a bounded, version-consistent full snapshot without changing the outer order cursor. */
  private Object completeOrderLines(Client c, Object value, int[] budget) {
    if (!(value instanceof Map<?, ?>)) return value;
    var order = new LinkedHashMap<>(JsonUtils.map(value));
    String id = JsonUtils.str(order, "id"), version = JsonUtils.str(order, "updatedAt");
    if (!id.matches("gid://shopify/Order/[1-9][0-9]*"))
      return incompleteLines(order, "order_identity_or_version_missing");
    try {
      OffsetDateTime.parse(version);
    } catch (DateTimeParseException ex) {
      return incompleteLines(order, "order_identity_or_version_missing");
    }
    if (!(order.get("lineItems") instanceof Map<?, ?>))
      return incompleteLines(order, "line_connection_missing");
    var connection = JsonUtils.map(order.get("lineItems"));
    if (!(connection.get("edges") instanceof List<?>))
      return incompleteLines(order, "line_connection_missing");
    if (Boolean.TRUE.equals(JsonUtils.map(connection.get("pageInfo")).get("hasPreviousPage")))
      return incompleteLines(order, "line_snapshot_starts_after_first_page");
    List<Object> edges = new ArrayList<>(JsonUtils.list(connection.get("edges")));
    Set<String> cursors = new HashSet<>();
    while (true) {
      var page = JsonUtils.map(connection.get("pageInfo"));
      if (!(page.get("hasNextPage") instanceof Boolean))
        return incompleteLines(order, "line_page_info_missing");
      if (Boolean.FALSE.equals(page.get("hasNextPage"))) break;
      String after = JsonUtils.str(page, "endCursor");
      if (after.isBlank() || !cursors.add(after))
        return incompleteLines(order, "line_cursor_missing_or_repeated");
      if (budget[0] <= 0 || edges.size() >= 10000)
        return incompleteLines(order, "line_pagination_limit");
      budget[0]--;
      var next = query(c, ORDER_LINES, JsonUtils.obj("id", id, "after", after)).get("order");
      if (!(next instanceof Map<?, ?>) || !id.equals(JsonUtils.map(next).get("id")))
        return incompleteLines(order, "line_order_identity_changed");
      if (!version.equals(JsonUtils.map(next).get("updatedAt")))
        return incompleteLines(order, "order_changed_during_line_pagination");
      if (!(JsonUtils.map(next).get("lineItems") instanceof Map<?, ?>))
        return incompleteLines(order, "line_page_missing");
      connection = JsonUtils.map(JsonUtils.map(next).get("lineItems"));
      if (!(connection.get("edges") instanceof List<?>))
        return incompleteLines(order, "line_page_missing");
      edges.addAll(JsonUtils.list(connection.get("edges")));
    }
    Set<String> identities = new HashSet<>();
    for (Object edge : edges) {
      var item = JsonUtils.map(JsonUtils.map(edge).get("node"));
      if (!item.keySet().containsAll(Set.of("id", "title", "sku", "quantity", "originalUnitPriceSet", "variant")))
        return incompleteLines(order, "line_fields_missing");
      Object quantity = item.get("quantity");
      if (!JsonUtils.str(item, "id").matches("gid://shopify/LineItem/[1-9][0-9]*")
          || !(quantity instanceof Integer || quantity instanceof Long)
          || ((Number) quantity).longValue() < 0)
        return incompleteLines(order, "line_identity_or_quantity_invalid");
      if (!identities.add(JsonUtils.str(item, "id")) || edges.size() > 10000)
        return incompleteLines(order, "line_identity_duplicate_or_limit");
    }
    var finalPage = new LinkedHashMap<>(JsonUtils.map(connection.get("pageInfo")));
    finalPage.put("hasNextPage", false);
    finalPage.put("hasPreviousPage", false);
    order.put("lineItems", JsonUtils.obj("edges", edges, "pageInfo", finalPage));
    order.put("line_snapshot", JsonUtils.obj("complete", true, "count", edges.size()));
    return order;
  }

  /** Keep only the four searchable digits. Never pass paymentDetails to list consumers. */
  private Map<String, Object> cardLast4(Map<String, Object> node, boolean only) {
    if (!(node.get("transactions") instanceof List<?> transactions))
      throw new GatewayException(502, "upstream_error", "Shopify 订单缺少交易流水", false);
    var order = only ? JsonUtils.obj("id", node.get("id")) : new LinkedHashMap<>(node);
    var rows = new ArrayList<Map<String, Object>>();
    for (Object value : transactions) {
      var tx = new LinkedHashMap<>(JsonUtils.map(value));
      var number = JsonUtils.at(tx.remove("paymentDetails"), "number");
      if (only) tx.keySet().retainAll(Set.of("id"));
      if (number instanceof String masked && masked.strip().matches(".*[0-9]{4}")) {
        var trimmed = masked.strip();
        tx.put("card_last4", trimmed.substring(trimmed.length() - 4));
      }
      rows.add(tx);
    }
    order.put("transactions", rows);
    return order;
  }

  private Object list(Client c, String key, Map<String, Object> p) {
    if (key.equals("refunds.list") && p.get("order_ids") instanceof List<?> ids) {
      if (p.get("query") != null || p.get("after") != null)
        throw GatewayException.invalid("order_ids 不能与 query 或 after 同时使用");
      return orderRefundTotals(c, ids);
    }
    ShopifyQuery template =
        switch (key) {
          case "orders.list" -> Boolean.TRUE.equals(p.get("confirmations_only")) ? ORDER_CONFIRMATIONS :
              "only".equals(p.get("card_last4")) ? ORDER_CARD_LAST4 : ORDERS;
          case "products.list" -> PRODUCTS;
          case "returns.list" -> RETURNS;
          default -> REFUNDS;
        };
    var variables =
        JsonUtils.obj("first", p.get("limit"), "query", p.get("query"), "after", p.get("after"));
    String filter = JsonUtils.str(p, "query");
    boolean includeCard = template == ORDERS && "include".equals(p.get("card_last4"));
    if (includeCard) variables.put("withCardLast4", true);
    boolean exactRefundRead = template == REFUNDS && filter.matches("id:[1-9][0-9]*")
        && p.get("limit") instanceof Number n && n.intValue() == 1 && p.get("after") == null;
    if (exactRefundRead) {
      variables.put("complete", true);
      // 订单下的 refunds 是普通列表（只有 first，没有游标），传 null 表示不限制条数。
      variables.put("refundLimit", null);
    }
    if (key.equals("orders.list") || key.equals("products.list")) {
      variables.put("sortKey", p.get("sort_key"));
      variables.put("reverse", p.get("reverse"));
    }
    if (key.equals("products.list") && p.get("limit") instanceof Number n) {
      // _PRODUCTS_QUERY 每页只取 50 个商品：嵌套的 first 相乘计费（50 商品 × 10 变体），
      // 再大会撞 Shopify 单查询 1000 点上限。调用方要 250 也只给 50，翻页靠 endCursor。
      variables.put("first", Math.min(50, n.intValue()));
    }
    var responseBody = request(c, template.document(), variables);
    if (template == ORDERS) {
      var errors = JsonUtils.list(responseBody.get("errors"));
      if (!errors.isEmpty() && errors.stream().map(JsonUtils::map).allMatch(error ->
          "ACCESS_DENIED".equals(JsonUtils.at(error, "extensions.code"))
              && JsonUtils.list(error.get("path")).contains("fulfillmentOrders"))) {
        variables.put("withDelivery", false);
        responseBody = request(c, template.document(), variables);
      }
    }
    if (includeCard) {
      // The caller can retry the same order page without the optional field.
      // Never return partial data or mask errors involving other order fields.
      var errors = JsonUtils.list(responseBody.get("errors"));
      if (!errors.isEmpty() && errors.stream().map(JsonUtils::map).allMatch(error ->
          "ACCESS_DENIED".equals(JsonUtils.at(error, "extensions.code"))
              && JsonUtils.list(error.get("path")).contains("paymentDetails")))
        throw GatewayException.forbidden("Shopify 未授权读取交易卡号后四位");
    }
    var result = graphqlData(responseBody);
    String resource = key.split("\\.")[0];
    var connection = JsonUtils.map(result.get(resource.equals("refunds") ? "orders" : resource));
    var edges = JsonUtils.list(connection.get("edges"));
    String expectedOrderId = exactRefundRead ? "gid://shopify/Order/" + filter.substring(3) : null;
    if (exactRefundRead && (edges.size() != 1
        || !expectedOrderId.equals(JsonUtils.at(edges.getFirst(), "node.id"))
        || !(JsonUtils.at(edges.getFirst(), "node.refunds") instanceof List<?>)))
      throw new GatewayException(502, "upstream_error", "Shopify 未返回指定订单的退款记录", false);
    List<Object> items = new ArrayList<>();
    int[] lineBudget = {20};
    for (Object edge : edges) {
      var node = JsonUtils.map(JsonUtils.map(edge).get("node"));
      if (template == ORDER_CONFIRMATIONS) items.add(node);
      else if (template == ORDER_CARD_LAST4) items.add(cardLast4(node, true));
      else if (includeCard) items.add(completeOrderLines(c, cardLast4(node, false), lineBudget));
      else if (resource.equals("orders")) items.add(completeOrderLines(c, node, lineBudget));
      else if (resource.equals("products")) items.add(productListNode(node));
      else if (!resource.equals("refunds")) items.add(node);
      else
        for (Object value : JsonUtils.list(node.get("refunds"))) {
          var refund = new LinkedHashMap<>(JsonUtils.map(value));
          var transactions = JsonUtils.map(refund.get("transactions"));
          refund.put("transactions", exactRefundRead
              ? completeRefundTransactions(c, JsonUtils.str(refund, "id"), transactions)
              : JsonUtils.list(transactions.get("edges")).stream()
                  .map(x -> JsonUtils.map(x).get("node")).toList());
          refund.put(
              "order",
              JsonUtils.obj(
                  "id",
                  node.get("id"),
                  "name",
                  node.get("name"),
                  "created_at",
                  node.get("createdAt"),
                  "updated_at",
                  node.get("updatedAt"),
                  "financial_status",
                  node.get("displayFinancialStatus"),
                  "customer",
                  node.get("customer"),
                  "total_refunded_set",
                  node.get("totalRefundedSet")));
          items.add(refund);
        }
    }
    var response = JsonUtils.obj(
        "items", items, "page_info", connection.get("pageInfo"), "store", c.store(), "mock", false);
    if (template == ORDER_CONFIRMATIONS) response.put("confirmations_only", true);
    if (template == ORDER_CARD_LAST4 || includeCard) response.put("card_last4", p.get("card_last4"));
    if (exactRefundRead) response.put("complete_order_id", expectedOrderId);
    return response;
  }

  private Map<String, Object> orderRefundTotals(Client c, List<?> ids) {
    var result = query(c, ORDER_REFUND_TOTALS, JsonUtils.obj("ids", ids));
    if (!(result.get("nodes") instanceof List<?> nodes) || nodes.size() != ids.size())
      throw new GatewayException(502, "upstream_error", "Shopify 订单退款汇总不完整", false);
    var orders = new ArrayList<Map<String, Object>>();
    for (int i = 0; i < ids.size(); i++) {
      if (nodes.get(i) == null) continue; // Shopify cannot expose every historical order to every app.
      var order = JsonUtils.map(nodes.get(i));
      if (!ids.get(i).equals(order.get("id")) || !(order.get("refunds") instanceof List<?> refunds))
        throw new GatewayException(502, "upstream_error", "Shopify 退款汇总订单不匹配", false);
      var gross = JsonUtils.map(JsonUtils.at(order, "totalRefundedSet.shopMoney"));
      String currency = JsonUtils.str(gross, "currencyCode");
      BigDecimal amount = BigDecimal.ZERO;
      Set<String> seen = new HashSet<>();
      for (Object entry : refunds) {
        var refund = JsonUtils.map(entry);
        for (Object row : completeRefundTransactions(c, JsonUtils.str(refund, "id"),
            JsonUtils.map(refund.get("transactions")))) {
          var transaction = JsonUtils.map(row);
          if (!"REFUND".equals(transaction.get("kind")) || !"SUCCESS".equals(transaction.get("status")))
            continue;
          var money = JsonUtils.map(JsonUtils.at(transaction, "amountSet.shopMoney"));
          String id = JsonUtils.str(transaction, "id");
          if (id.isBlank() || currency.isBlank() || !currency.equals(money.get("currencyCode")))
            throw new GatewayException(502, "upstream_error", "Shopify 退款交易金额或币种缺失", false);
          if (seen.add(id)) amount = amount.add(new BigDecimal(JsonUtils.str(money, "amount")));
        }
      }
      orders.add(JsonUtils.obj("id", order.get("id"), "updated_at", order.get("updatedAt"),
          "currency", currency, "gross_refunded", gross.get("amount"), "refunded", amount.toPlainString()));
    }
    return JsonUtils.obj("orders", orders, "store", c.store(), "mock", false);
  }

  private List<Object> completeRefundTransactions(
      Client c, String refundId, Map<String, Object> connection) {
    var transactions = new ArrayList<>();
    Set<String> cursors = new HashSet<>();
    while (true) {
      Object next = JsonUtils.at(connection, "pageInfo.hasNextPage");
      if (!(next instanceof Boolean) || !(connection.get("edges") instanceof List<?>))
        throw new GatewayException(502, "upstream_error", "Shopify 退款交易流水不完整", false);
      for (Object edge : JsonUtils.list(connection.get("edges")))
        transactions.add(JsonUtils.map(edge).get("node"));
      if (Boolean.FALSE.equals(next)) return transactions;

      String cursor = JsonUtils.str(JsonUtils.map(connection.get("pageInfo")), "endCursor");
      if (cursor.isBlank() || !cursors.add(cursor))
        throw new GatewayException(502, "upstream_error", "Shopify 退款交易流水分页无效", false);
      var page = query(c, REFUND_TRANSACTIONS, JsonUtils.obj("id", refundId, "after", cursor));
      if (!refundId.equals(JsonUtils.at(page, "node.id")))
        throw new GatewayException(502, "upstream_error", "Shopify 未返回对应退款的交易流水", false);
      connection = JsonUtils.map(JsonUtils.at(page, "node.transactions"));
    }
  }

  private static Map<String, Object> productListNode(Map<String, Object> node) {
    var product = new LinkedHashMap<>(node);
    var count = JsonUtils.map(product.remove("variantsCount")).get("count");
    var variants = new LinkedHashMap<>(JsonUtils.map(product.get("variants")));
    variants.put("count", count);
    product.put("variants", variants);
    return product;
  }

  private Object create(Client c, Map<String, Object> p) {
    String tag = "cs-reship-" + JsonUtils.str(p, "reference");
    var existing =
        query(
            c,
            ORDERS,
            JsonUtils.obj(
                "first",
                2,
                "query",
                "tag:" + tag,
                "after",
                null,
                "sortKey",
                "CREATED_AT",
                "reverse",
                false));
    var edges = JsonUtils.list(JsonUtils.map(existing.get("orders")).get("edges"));
    if (edges.size() > 1) throw new GatewayException(409, "conflict", "存在多个同编号补发订单，需人工核对", false);
    if (!edges.isEmpty()) {
      var old = JsonUtils.map(JsonUtils.map(edges.getFirst()).get("node"));
      return JsonUtils.obj("id", old.get("id"), "order", old, "duplicate", true, "mock", false);
    }
    List<Object> lines = new ArrayList<>();
    for (Object v : JsonUtils.list(p.get("line_items"))) {
      var line = JsonUtils.map(v);
      String sku = JsonUtils.str(line, "sku");
      String escaped = sku.replace("\\", "\\\\").replace("\"", "\\\"");
      var variants = query(c, VARIANT_SKU, JsonUtils.obj("query", "sku:\"" + escaped + "\""));
      var matches =
          JsonUtils.list(JsonUtils.map(variants.get("productVariants")).get("nodes")).stream()
              .map(JsonUtils::map)
              .filter(x -> sku.equals(x.get("sku")))
              .toList();
      if (matches.size() != 1) throw GatewayException.invalid("SKU 未唯一匹配店铺商品，拒绝创建补发单");
      lines.add(
          JsonUtils.obj(
              "variantId",
              matches.getFirst().get("id"),
              "quantity",
              line.get("quantity"),
              "priceSet",
              JsonUtils.obj(
                  "shopMoney",
                  JsonUtils.obj("amount", "0.00", "currencyCode", p.get("currency")))));
    }
    var address = address(JsonUtils.map(p.get("shipping_address")));
    if (JsonUtils.str(address, "address1").isBlank()
        || JsonUtils.str(address, "countryCode").isBlank())
      throw GatewayException.invalid("补发收货地址和国家不能为空");
    var order =
        JsonUtils.obj(
            "email",
            p.get("customer_email"),
            "currency",
            p.get("currency"),
            "financialStatus",
            "PAID",
            "shippingAddress",
            address,
            "lineItems",
            lines,
            "tags",
            List.of(tag, "CS-RESHIP"),
            "sourceName",
            "cyt-cs-reship",
            "sourceIdentifier",
            p.get("reference"),
            "note",
            "Replacement for " + p.get("reference"));
    var result =
        block(
            query(
                c,
                ORDER_CREATE,
                JsonUtils.obj(
                    "order",
                    order,
                    "options",
                    JsonUtils.obj("sendReceipt", false, "sendFulfillmentReceipt", false))),
            "orderCreate");
    var created = JsonUtils.map(result.get("order"));
    if (JsonUtils.str(created, "id").isBlank())
      throw new GatewayException(502, "upstream_error", "Shopify 未确认补发创建成功", false);
    return JsonUtils.obj("id", created.get("id"), "order", created, "mock", false);
  }

  private Object liveRefund(Client c, Map<String, Object> p) {
    var payment = new ShopifyRefundMethods((query, variables) -> graphql(c, query, variables));
    var plan = new LinkedHashMap<>(p);
    String target = JsonUtils.str(p, "refund_target", "original");
    plan.put("target", target);
    var quote = payment.quote(plan);
    if (!Objects.equals(quote.get("order_id"), p.get("order_id")))
      throw GatewayException.invalid("Shopify 返回的订单与申请退款订单不一致");
    if (!p.containsKey("currency") && !Objects.equals(quote.get("currency"), quote.get("shop_currency")))
      throw GatewayException.invalid("请确认客户实际支付币种后再提交退款");
    boolean credit = "store_credit".equals(target);
    if (credit && new BigDecimal(JsonUtils.str(quote, "bonus_credit_amount")).signum() > 0)
      throw GatewayException.invalid("店铺余额退款不能超过订单当前可退余额");
    plan.put("currency", quote.get("currency"));
    plan.put("quote_hash", quote.get("quote_hash"));
    var result = payment.execute(plan);
    result.put("refund_status", ShopifyRefundReceipt.status(result, quote));
    result.put("refund_target", target);
    return result;
  }

  private Object refund(Client c, Map<String, Object> p) {
    var pre = query(c, REFUND_PREFLIGHT, JsonUtils.obj("id", p.get("order_id")));
    var order = JsonUtils.map(pre.get("order"));
    if (order.isEmpty()) throw GatewayException.missing("订单不存在");
    ShopifyRefundMethods.checkPendingRefunds(JsonUtils.list(order.get("transactions")).stream()
        .map(JsonUtils::map).toList());
    if (p.containsKey("currency") && !Objects.equals(
        p.get("currency"), JsonUtils.at(order, "totalPriceSet.shopMoney.currencyCode")))
      throw GatewayException.invalid("退款币种与 Shopify 订单币种不一致");
    BigDecimal total = money(order, "totalPriceSet"),
        refunded = money(order, "totalRefundedSet"),
        amount = new BigDecimal(JsonUtils.str(p, "amount"));
    if (amount.compareTo(total.subtract(refunded)) > 0)
      throw GatewayException.invalid("退款金额超过订单可退余额");
    var sale =
        JsonUtils.list(order.get("transactions")).stream()
            .map(JsonUtils::map)
            .filter(
                t ->
                    JsonUtils.str(t, "kind").equals("SALE")
                        && JsonUtils.str(t, "status").equals("SUCCESS"))
            .reduce((a, b) -> b)
            .orElseThrow(() -> GatewayException.invalid("该订单没有成功的 SALE 流水，无法退款"));
    var input =
        JsonUtils.obj(
            "orderId",
            p.get("order_id"),
            "notify",
            p.get("notify"),
            "transactions",
            List.of(
                JsonUtils.obj(
                    "orderId",
                    p.get("order_id"),
                    "kind",
                    "REFUND",
                    "gateway",
                    sale.get("gateway"),
                    "parentId",
                    sale.get("id"),
                    "amount",
                    amount.toPlainString())));
    if (!JsonUtils.str(p, "note").isBlank()) input.put("note", p.get("note"));
    if (JsonUtils.bool(p.get("restock"))) {
      List<Object> lines = new ArrayList<>();
      for (Object edge : JsonUtils.list(JsonUtils.map(order.get("lineItems")).get("edges"))) {
        var node = JsonUtils.map(JsonUtils.map(edge).get("node"));
        int quantity =
            JsonUtils.integer(
                node.get("currentQuantity"), JsonUtils.integer(node.get("quantity"), 0));
        if (quantity > 0)
          lines.add(
              JsonUtils.obj(
                  "lineItemId", node.get("id"), "quantity", quantity, "restockType", "RETURN"));
      }
      if (!lines.isEmpty()) input.put("refundLineItems", lines);
    }
    String key = JsonUtils.str(p, "idempotency_key");
    if (key.isBlank()) key = UUID.randomUUID().toString();
    if (!key.matches("[A-Za-z0-9_-]{1,64}")) throw GatewayException.invalid("退款幂等键格式无效");
    String mutation = REFUND_CREATE.document().replace("__KEY__", key);
    var result = block(graphql(c, mutation, JsonUtils.obj("input", input)), "refundCreate");
    return JsonUtils.obj(
        "refund",
        result.get("refund"),
        "order",
        result.get("order"),
        "requested",
        JsonUtils.obj(
            "amount",
            amount.toPlainString(),
            "currency",
            JsonUtils.at(order, "totalPriceSet.shopMoney.currencyCode"),
            "remaining_before",
            total.subtract(refunded).toPlainString()),
        "mock",
        false);
  }

  private static BigDecimal money(Map<String, Object> order, String field) {
    return new BigDecimal(Objects.toString(JsonUtils.at(order, field + ".shopMoney.amount"), "0"));
  }

  private static Map<String, Object> block(Map<String, Object> data, String name) {
    var result = JsonUtils.map(data.get(name));
    if (!JsonUtils.list(result.get("userErrors")).isEmpty())
      throw new GatewayException(502, "upstream_error", "Shopify 拒绝执行操作", false)
          .detail(result.get("userErrors"));
    return result;
  }

  private static Map<String, Object> address(Map<String, Object> source) {
    var out = new LinkedHashMap<>(source);
    out.values().removeIf(Objects::isNull);
    String name = JsonUtils.str(out, "name").trim();
    out.remove("name");
    if (!name.isBlank()) {
      int split = name.lastIndexOf(' ');
      out.put("firstName", split < 0 ? name : name.substring(0, split).trim());
      if (split >= 0) out.put("lastName", name.substring(split + 1).trim());
    }
    return out;
  }
}
