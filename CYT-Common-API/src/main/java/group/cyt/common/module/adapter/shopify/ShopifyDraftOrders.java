package group.cyt.common.module.adapter.shopify;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.math.BigDecimal;
import java.util.*;
import java.util.function.BiFunction;

/** Store-scoped Shopify drafts. Each mutation returns a Shopify receipt. */
final class ShopifyDraftOrders {
  private static final String ADDRESS =
      "firstName lastName company address1 address2 city provinceCode zip countryCodeV2 phone";
  private static final String PRICES = """
      taxesIncluded
      totalLineItemsPriceSet { presentmentMoney { amount currencyCode } }
      totalTaxSet { presentmentMoney { amount currencyCode } }
      totalPriceSet { presentmentMoney { amount currencyCode } }
      """;
  private static final String RECEIPT = PRICES + """
      id name status ready email invoiceSentAt updatedAt tags taxExempt
      customer { id email }
      shippingAddress { firstName lastName company address1 address2 city provinceCode zip countryCodeV2 phone }
      order { id name displayFinancialStatus }
      """;
  private static final int MAX_EDIT_LINES = 100;
  // Check the actual parent status on both variant paths. Shopify can return an
  // empty page for product_status:ACTIVE,UNLISTED even for an active product.
  private static boolean selectable(Object status) {
    return "ACTIVE".equals(status) || "UNLISTED".equals(status);
  }

  private final String store;
  private final BiFunction<String, Map<String, Object>, Map<String, Object>> query;

  ShopifyDraftOrders(String store, BiFunction<String, Map<String, Object>, Map<String, Object>> query) {
    this.store = store;
    this.query = query;
  }

  Object lookup(Map<String, Object> p) {
    if (p.containsKey("catalog_term")) return catalog(p);
    String email = JsonUtils.str(p, "email"), sku = JsonUtils.str(p, "sku");
    var data = query.apply("""
        query DraftLookup($email: String!, $sku: String!, $customer: Boolean!, $variants: Boolean!) {
          shop { currencyCode }
          customers(first: 12, query: $email) @include(if: $customer) {
            nodes { id email displayName defaultAddress { %s } } pageInfo { hasNextPage }
          }
          productVariants(first: 20, query: $sku) @include(if: $variants) {
            nodes { id sku displayName price product { status } } pageInfo { hasNextPage }
          }
        }
        """.formatted(ADDRESS), JsonUtils.obj("email", search("email", email), "sku", search("sku", sku),
            "customer", !email.isBlank(), "variants", !sku.isBlank()));
    var customers = nodes(data, "customers").stream()
        .filter(row -> email.equalsIgnoreCase(JsonUtils.str(row, "email"))).toList();
    if (customers.size() > 1 || Boolean.TRUE.equals(JsonUtils.at(data, "customers.pageInfo.hasNextPage")))
      throw GatewayException.invalid("邮箱匹配到多个客户，请先在 Shopify 核对客户资料");
    var variants = nodes(data, "productVariants").stream()
        .filter(row -> sku.equalsIgnoreCase(JsonUtils.str(row, "sku"))
            && selectable(JsonUtils.at(row, "product.status"))).toList();
    if (Boolean.TRUE.equals(JsonUtils.at(data, "productVariants.pageInfo.hasNextPage")))
      throw GatewayException.invalid("SKU 匹配结果过多，请先核对店铺商品");
    return result("customer", customers.isEmpty() ? null : customers.getFirst(),
        "variants", variants, "currency", JsonUtils.at(data, "shop.currencyCode"));
  }

  private Object catalog(Map<String, Object> p) {
    String term = JsonUtils.str(p, "catalog_term").trim();
    String product = JsonUtils.str(p, "catalog_product");
    String after = JsonUtils.str(p, "catalog_after");
    Object cursor = after.isBlank() ? null : after;
    if (product.isBlank()) {
      String filter = "status:active,unlisted";
      if (!term.isBlank())
        filter += " AND (" + matches("title", term) + " OR " + matches("sku", term)
            + " OR " + matches("variant_title", term) + ")";
      var data = query.apply("""
          query DraftCatalogProducts($query: String!, $after: String) {
            products(first: 16, query: $query, after: $after) {
              nodes { id title status variantsCount { count } }
              pageInfo { hasNextPage endCursor }
            }
          }
          """, JsonUtils.obj("query", filter, "after", cursor));
      return result("products", nodes(data, "products").stream()
          .filter(row -> selectable(row.get("status"))).toList(),
          "next_cursor", nextCursor(data, "products"));
    }
    if (!product.matches("gid://shopify/Product/[0-9]+"))
      throw GatewayException.invalid("商品编号无效");
    String filter = "product_id:" + product.substring(product.lastIndexOf('/') + 1);
    if (!term.isBlank()) filter += " AND (" + matches("sku", term) + " OR " + matches("title", term) + ")";
    var data = query.apply("""
        query DraftCatalogVariants($query: String!, $after: String) {
          shop { currencyCode }
          productVariants(first: 24, query: $query, after: $after) {
            nodes { id title sku displayName price inventoryQuantity product { id status } }
            pageInfo { hasNextPage endCursor }
          }
        }
        """, JsonUtils.obj("query", filter, "after", cursor));
    return result("catalog_variants", nodes(data, "productVariants").stream()
        .filter(row -> product.equals(JsonUtils.at(row, "product.id"))
            && selectable(JsonUtils.at(row, "product.status"))).toList(),
        "currency", JsonUtils.at(data, "shop.currencyCode"),
        "next_cursor", nextCursor(data, "productVariants"));
  }

  private static String matches(String field, String term) {
    String exact = search(field, term);
    if (!term.matches("[\\p{L}\\p{N}_.-]+(\\s+[\\p{L}\\p{N}_.-]+)*")) return exact;
    String prefix = String.join(" AND ", Arrays.stream(term.split("\\s+"))
        .map(token -> field + ":" + token + "*").toList());
    return "(" + exact + " OR (" + prefix + "))";
  }

  private static Object nextCursor(Map<String, Object> data, String field) {
    return Boolean.TRUE.equals(JsonUtils.at(data, field + ".pageInfo.hasNextPage"))
        ? JsonUtils.at(data, field + ".pageInfo.endCursor") : null;
  }

  Object source(Map<String, Object> p) {
    String id = JsonUtils.str(p, "order_id");
    var data = query.apply("""
        query DraftSource($id: ID!) {
          order(id: $id) {
            id name email note presentmentCurrencyCode
            customer { id email displayName }
            shippingAddress { %s }
            currentShippingPriceSet { presentmentMoney { amount currencyCode } }
            lineItems(first: 100) {
              nodes {
                sku title currentQuantity requiresShipping taxable variant { id displayName }
                discountedUnitPriceAfterAllDiscountsSet { presentmentMoney { amount currencyCode } }
              }
              pageInfo { hasNextPage }
            }
          }
        }
        """.formatted(ADDRESS), Map.of("id", id));
    var order = JsonUtils.map(data.get("order"));
    if (!id.equals(order.get("id"))) throw GatewayException.invalid("目标店铺中找不到原订单");
    if (Boolean.TRUE.equals(JsonUtils.at(order, "lineItems.pageInfo.hasNextPage")))
      throw GatewayException.invalid("原订单超过 100 个商品行，请分批新建草稿");
    return result("source", order);
  }

  Object inspect(Map<String, Object> p) {
    String reference = JsonUtils.str(p, "reference");
    String id = JsonUtils.str(p, "draft_id");
    Map<String, Object> draft;
    if (!id.isBlank()) {
      draft = exactDraft(reference, id);
      if (draft.isEmpty()) return result("draft", null, "missing_draft_id", id);
    } else {
      var data = query.apply("""
        query DraftByReference($search: String!) {
          draftOrders(first: 3, query: $search) { nodes { %s } }
        }
        """.formatted(RECEIPT), Map.of("search", search("tag", tag(reference))));
      var drafts = nodes(data, "draftOrders").stream()
          .filter(row -> JsonUtils.list(row.get("tags")).contains(tag(reference))).toList();
      if (drafts.size() > 1) throw GatewayException.invalid("检测到重复草稿，请在 Shopify 核对");
      if (drafts.isEmpty()) return result("draft", null);
      draft = drafts.getFirst();
    }
    if (!Boolean.TRUE.equals(p.get("include_lines"))) return result("draft", draft);
    var details = readDetails(reference, JsonUtils.str(draft, "id"));
    String block = editBlock(details);
    var visible = new LinkedHashMap<>(details);
    visible.keySet().removeAll(List.of("appliedDiscount", "shippingLine", "discountCodes",
        "acceptAutomaticDiscounts", "presentmentCurrencyCode"));
    var lines = JsonUtils.map(details.get("lineItems"));
    visible.put("lineItems", JsonUtils.obj("pageInfo", lines.get("pageInfo"), "nodes",
        nodes(details, "lineItems").stream().map(row -> JsonUtils.obj(
            "id", row.get("id"), "uuid", row.get("uuid"), "name", row.get("name"),
            "sku", row.get("sku"), "quantity", row.get("quantity"), "variant", row.get("variant"),
            "discountedTotalSet", row.get("discountedTotalSet"))).toList()));
    return result("draft", visible, "edit_token", editToken(details), "edit_block", block);
  }

  private Map<String, Object> readDetails(String reference, String id) {
    String document = """
        query DraftDetails($id: ID!, $after: String) {
          draftOrder(id: $id) {
            %s
            note: note2
            presentmentCurrencyCode acceptAutomaticDiscounts discountCodes
            shippingLine { title originalPriceSet { presentmentMoney { amount currencyCode } } }
            appliedDiscount { title description value valueType amountSet { presentmentMoney { amount currencyCode } } }
            lineItems(first: 25, after: $after) {
              nodes {
                id uuid name sku quantity title custom requiresShipping taxable
                variant { id }
                components { id }
                customAttributes { key value }
                weight { value unit }
                originalUnitPriceWithCurrency { amount currencyCode }
                originalUnitPriceSet { presentmentMoney { amount currencyCode } }
                priceOverride { amount currencyCode }
                appliedDiscount { title description value valueType amountSet { presentmentMoney { amount currencyCode } } }
                discountedTotalSet { presentmentMoney { amount currencyCode } }
              }
              pageInfo { hasNextPage endCursor }
            }
          }
        }
        """.formatted(RECEIPT);
    var draft = new LinkedHashMap<String, Object>();
    var lines = new ArrayList<Map<String, Object>>();
    String after = null;
    boolean more;
    for (int page = 0; ; page++) {
      var next = JsonUtils.map(query.apply(document, JsonUtils.obj("id", id, "after", after)).get("draftOrder"));
      if (!id.equals(next.get("id")) || !JsonUtils.list(next.get("tags")).contains(tag(reference)))
        throw GatewayException.invalid("无法确认目标草稿属于当前 CS 请求");
      if (page == 0) draft.putAll(next);
      else if (!Objects.equals(draft.get("updatedAt"), next.get("updatedAt")))
        throw new GatewayException(409, "draft_changed", "读取时草稿已变化，请重试", false);
      lines.addAll(nodes(next, "lineItems"));
      more = Boolean.TRUE.equals(JsonUtils.at(next, "lineItems.pageInfo.hasNextPage"));
      if (!more || lines.size() >= MAX_EDIT_LINES) break;
      String nextCursor = Objects.toString(JsonUtils.at(next, "lineItems.pageInfo.endCursor"), "");
      if (nextCursor.isEmpty() || nextCursor.equals(after) || page >= 3)
        throw new GatewayException(502, "upstream_error", "Shopify 草稿商品分页不完整", false);
      after = nextCursor;
    }
    draft.put("lineItems", JsonUtils.obj("nodes", lines, "pageInfo", Map.of("hasNextPage", more)));
    return draft;
  }

  private static String editBlock(Map<String, Object> draft) {
    if (!"OPEN".equals(draft.get("status")) || draft.get("invoiceSentAt") != null || draft.get("order") != null)
      return "仅可编辑尚未发送账单的未结草稿";
    if (Boolean.TRUE.equals(JsonUtils.at(draft, "lineItems.pageInfo.hasNextPage")))
      return "商品行超过 100 条，请在 Shopify 中编辑";
    for (var line : nodes(draft, "lineItems")) {
      if (!JsonUtils.list(line.get("components")).isEmpty())
        return "草稿含组合商品，请在 Shopify 中编辑以保留组合配置";
      if (!Boolean.TRUE.equals(line.get("custom")) && JsonUtils.at(line, "variant.id") == null)
        return "草稿含已失效的商品规格，请在 Shopify 中编辑";
      if (Boolean.TRUE.equals(line.get("custom")) && line.get("originalUnitPriceWithCurrency") == null
          && JsonUtils.at(line, "originalUnitPriceSet.presentmentMoney") == null)
        return "无法读取自定义商品价格，请在 Shopify 中编辑";
    }
    return "";
  }

  private static String editToken(Map<String, Object> draft) {
    return JsonUtils.sha(JsonUtils.write(JsonUtils.sorted(JsonUtils.obj(
        "updatedAt", draft.get("updatedAt"), "lineItems", draft.get("lineItems")))));
  }

  Object updateItems(Map<String, Object> p) {
    String id = JsonUtils.str(p, "draft_id");
    var draft = editableDraft(p);
    var input = editInput(p, draft, false);
    return mutation("draftOrderUpdate", """
        mutation CsDraftUpdateItems($id: ID!, $input: DraftOrderInput!) {
          draftOrderUpdate(id: $id, input: $input) { draftOrder { %s } userErrors { message field } }
        }
        """.formatted(RECEIPT), JsonUtils.obj("id", id, "input", input));
  }

  /**
   * 在试算与实际修改前核对草稿归属和版本。
   * @param p 含门店内草稿编号、请求号与编辑令牌的参数
   * @return 可编辑的当前草稿
   * @throws GatewayException 草稿已变更或不允许编辑
   */
  private Map<String, Object> editableDraft(Map<String, Object> p) {
    var draft = readDetails(JsonUtils.str(p, "reference"), JsonUtils.str(p, "draft_id"));
    String block = editBlock(draft);
    if (!block.isEmpty()) throw GatewayException.invalid(block);
    if (!editToken(draft).equals(p.get("expected_edit_token")))
      throw new GatewayException(409, "draft_changed", "草稿已变化，请重新读取商品后再编辑", false);

    return draft;
  }

  /**
   * 试算需要完整商品、折扣与配送上下文。保存仅提交实际改动，避免覆盖未编辑字段。
   * @param params 用户提交的变更
   * @param draft 已校验过版本的 Shopify 草稿
   * @param previewFlag 是否用于无写入试算
   * @return 草稿更新或试算的输入
   * @throws GatewayException 地址不完整或未提交任何变更
   */
  private static Map<String, Object> editInput(Map<String, Object> params, Map<String, Object> draft,
      boolean previewFlag) {
    var input = new LinkedHashMap<String, Object>();
    if (!JsonUtils.list(params.get("changes")).isEmpty() || previewFlag) {
      input.put("lineItems", editedLines(params, draft));
    }
    if (params.containsKey("email")) {
      input.put("email", params.get("email"));
    }
    if (params.get("tax_exempt") instanceof Boolean exemptFlag) {
      input.put("taxExempt", exemptFlag);
    }
    if (params.containsKey("address")) {
      var address = JsonUtils.map(params.get("address"));
      if (JsonUtils.str(address, "address1").isBlank() || JsonUtils.str(address, "city").isBlank()
          || JsonUtils.str(address, "countryCodeV2").isBlank()) {
        throw GatewayException.invalid("请补全街道、城市和国家代码");
      }
      input.put("shippingAddress", shippingAddress(address));
    }
    if (input.isEmpty()) {
      throw GatewayException.invalid("请先修改草稿");
    }
    if (previewFlag) {
      addPricingContext(input, draft);
    }
    return input;
  }

  /**
   * 补全已保存草稿的试算上下文，金额使用结算币种。
   * @param input 已含编辑内容的试算参数
   * @param draft Shopify 最新草稿详情
   */
  private static void addPricingContext(Map<String, Object> input, Map<String, Object> draft) {
    for (String key : List.of("email", "presentmentCurrencyCode", "taxExempt", "acceptAutomaticDiscounts",
        "discountCodes")) {
      if (draft.get(key) != null) {
        input.putIfAbsent(key, draft.get(key));
      }
    }
    Object customerId = JsonUtils.at(draft, "customer.id");
    if (customerId != null) {
      input.put("purchasingEntity", Map.of("customerId", customerId));
    }
    if (draft.get("shippingAddress") != null) {
      input.putIfAbsent("shippingAddress", shippingAddress(JsonUtils.map(draft.get("shippingAddress"))));
    }
    if (draft.get("shippingLine") != null) {
      input.put("shippingLine", JsonUtils.obj("title", JsonUtils.at(draft, "shippingLine.title"),
          "priceWithCurrency", JsonUtils.at(draft, "shippingLine.originalPriceSet.presentmentMoney")));
    }
    copyDiscount(draft, input);
  }

  /**
   * 合并新增和替换的规格，未修改行保留原价和折扣。
   * @param p 规格变更列表所在请求
   * @param draft Shopify 草稿详情
   * @return 完整的有序商品行
   * @throws GatewayException 商品行无效、重复或超限
   */
  private static List<Map<String, Object>> editedLines(Map<String, Object> p, Map<String, Object> draft) {
    var existing = nodes(draft, "lineItems");
    var existingById = new LinkedHashMap<String, Map<String, Object>>();
    var usedVariants = new HashSet<Object>();
    var usedUuids = new HashSet<Object>();
    var changes = JsonUtils.list(p.get("changes")).stream().map(JsonUtils::map).toList();
    var changedIds = changes.stream().map(change -> JsonUtils.str(change, "line_id")).toList();
    for (var line : existing) {
      existingById.put(JsonUtils.str(line, "id"), line);
      if (!changedIds.contains(line.get("id"))) usedVariants.add(JsonUtils.at(line, "variant.id"));
      usedUuids.add(line.get("uuid"));
    }
    var replacements = new HashMap<String, Map<String, Object>>();
    var additions = new ArrayList<Map<String, Object>>();
    for (var change : changes) {
      String lineId = JsonUtils.str(change, "line_id");
      var existingLine = existingById.get(lineId);
      if (!lineId.isEmpty() && (existingLine == null || JsonUtils.at(existingLine, "variant.id") == null))
        throw GatewayException.invalid("只能更换该草稿已有商品行的 SKU");
      if (!usedVariants.add(change.get("variant_id")) || !usedUuids.add(change.get("uuid")))
        throw GatewayException.invalid("同一规格或商品行编号不可重复添加");
      var input = JsonUtils.obj("variantId", change.get("variant_id"), "uuid", change.get("uuid"),
          "quantity", existingLine == null ? 1 : existingLine.get("quantity"));
      if (existingLine == null) additions.add(input);
      else if (replacements.putIfAbsent(lineId, input) != null)
        throw GatewayException.invalid("同一个商品行只能更换一次");
    }
    if (existing.size() + additions.size() > MAX_EDIT_LINES)
      throw GatewayException.invalid("草稿最多可在 CS 编辑 100 条商品行");
    var lineItems = new ArrayList<Map<String, Object>>();
    for (var line : existing) {
      var replacement = replacements.get(JsonUtils.str(line, "id"));
      lineItems.add(replacement == null ? keepLine(line) : replacement);
    }
    lineItems.addAll(additions);
    return lineItems;
  }

  private static Map<String, Object> keepLine(Map<String, Object> line) {
    var input = JsonUtils.obj("uuid", line.get("uuid"), "quantity", line.get("quantity"),
        "customAttributes", line.get("customAttributes"));
    if (Boolean.TRUE.equals(line.get("custom"))) {
      Object price = line.get("originalUnitPriceWithCurrency");
      input.put("originalUnitPriceWithCurrency", price != null ? price
          : JsonUtils.at(line, "originalUnitPriceSet.presentmentMoney"));
      for (String field : List.of("title", "sku", "requiresShipping", "taxable", "weight"))
        if (line.get(field) != null) input.put(field, line.get(field));
    } else {
      input.put("variantId", JsonUtils.at(line, "variant.id"));
      if (line.get("priceOverride") != null) input.put("priceOverride", line.get("priceOverride"));
    }
    copyDiscount(line, input);
    return input;
  }

  /**
   * 还原草稿或行级折扣，固定额保留原结算币种。
   * @param line Shopify 草稿或商品行
   * @param input 对应的输入对象
   */
  private static void copyDiscount(Map<String, Object> line, Map<String, Object> input) {
    var discount = JsonUtils.map(line.get("appliedDiscount"));
    if (!discount.isEmpty()) {
      var value = JsonUtils.obj("value", discount.get("value"), "valueType", discount.get("valueType"),
          "title", discount.get("title"), "description", discount.get("description"));
      if ("FIXED_AMOUNT".equals(discount.get("valueType")))
        value.put("amountWithCurrency", JsonUtils.at(discount, "amountSet.presentmentMoney"));
      input.put("appliedDiscount", value);
    }
  }

  // Only classify pre-execution errors. A partial GraphQL response can include a
  // committed draft. Never forward extensions.value (the full customer input).
  static void checkCreateErrors(Map<String, Object> result) {
    if (result.get("data") != null) return;
    for (var error : JsonUtils.list(result.get("errors"))) {
      var problems = JsonUtils.list(JsonUtils.at(error, "extensions.problems"));
      if (problems.isEmpty() || !JsonUtils.str(JsonUtils.map(error), "message")
          .startsWith("Variable $input of type DraftOrderInput")) continue;
      var path = JsonUtils.list(JsonUtils.at(problems.getFirst(), "path"));
      if (path.contains("countryCode"))
        throw GatewayException.invalid("收货国家代码无效，请填写两位国家代码，英国请使用 GB");
      throw GatewayException.invalid(createField(path) + "未通过 Shopify 校验，请修改后重新保存");
    }
  }

  private static String createField(List<Object> path) {
    if (path.contains("shippingAddress")) {
      if (path.contains("countryCode")) return "收货国家代码";
      if (path.contains("provinceCode")) return "州 / 省代码";
      if (path.contains("zip")) return "收货邮编";
      if (path.contains("phone")) return "收货电话";
      if (path.contains("city")) return "收货城市";
      return "收货地址";
    }
    if (path.contains("lineItems")) {
      String field = path.contains("quantity") ? "数量" : path.contains("variantId") ? "规格"
          : path.contains("priceOverride") || path.contains("originalUnitPriceWithCurrency") ? "单价" : "";
      int index = path.indexOf("lineItems") + 1;
      if (index < path.size() && String.valueOf(path.get(index)).matches("[0-9]{1,2}"))
        return "第 " + (Integer.parseInt(path.get(index).toString()) + 1) + " 行商品" + field;
      return "商品" + field;
    }
    if (path.contains("shippingLine")) return "运费";
    if (path.contains("presentmentCurrencyCode")) return "结算币种";
    if (path.contains("email")) return "客户邮箱";
    if (path.contains("purchasingEntity")) return "客户资料";
    return "草稿";
  }

  private static List<String> draftTags(Map<String, Object> params) {
    var tags = new ArrayList<String>();
    tags.add(tag(JsonUtils.str(params, "reference")));
    var seen = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
    for (var item : JsonUtils.list(params.get("tags"))) {
      String name = item instanceof String text ? text.strip() : "";
      if (name.isBlank() || name.codePointCount(0, name.length()) > 55 || name.contains(",")
          || name.chars().anyMatch(Character::isISOControl)
          || name.toLowerCase(Locale.ROOT).startsWith("cs-draft-") || !seen.add(name)
          || tags.size() >= 250)
        throw GatewayException.invalid("订单标签无效、重复或使用了系统保留前缀");
      tags.add(name);
    }
    return tags;
  }

  private static Map<String, Object> deliveryInput(Map<String, Object> p, String currency) {
    var lineItems = new ArrayList<Map<String, Object>>();
    for (var entry : JsonUtils.list(p.get("items"))) {
      var row = JsonUtils.map(entry);
      var item = JsonUtils.obj("quantity", row.get("quantity"));
      String variant = JsonUtils.str(row, "variant_id");
      Object price = row.get("unit_price");
      if (variant.isBlank()) {
        if (JsonUtils.str(row, "title").isBlank() || price == null)
          throw GatewayException.invalid("自定义商品或费用需要名称及单价");
        item.put("title", row.get("title"));
        item.put("originalUnitPriceWithCurrency", money(price, currency));
        item.put("requiresShipping", Boolean.TRUE.equals(row.get("requires_shipping")));
        item.put("taxable", Boolean.TRUE.equals(row.get("taxable")));
      } else {
        item.put("variantId", variant);
        if (price != null) item.put("priceOverride", money(price, currency));
      }
      lineItems.add(item);
    }
    var input = JsonUtils.obj("lineItems", lineItems);
    if (p.get("address") instanceof Map<?, ?> address && !address.isEmpty()) {
      input.put("shippingAddress", shippingAddress(JsonUtils.map(address)));
    }
    if (!JsonUtils.str(p, "customer_id").isBlank())
      input.put("purchasingEntity", Map.of("customerId", p.get("customer_id")));
    if (p.get("discount_type") != null || p.get("discount_value") != null) {
      String type = JsonUtils.str(p, "discount_type");
      String raw = JsonUtils.str(p, "discount_value");
      if (!Set.of("PERCENTAGE", "FIXED_AMOUNT").contains(type) || !raw.matches("[0-9]{1,10}([.][0-9]{1,4})?"))
        throw GatewayException.invalid("请核对订单折扣类型和数值");
      BigDecimal value = new BigDecimal(raw);
      if (value.signum() <= 0 || ("PERCENTAGE".equals(type) && value.compareTo(BigDecimal.valueOf(100)) > 0))
        throw GatewayException.invalid("折扣必须大于 0，折扣比例不能超过 100%");
      var discount = JsonUtils.obj("valueType", type, "value", value);
      if ("FIXED_AMOUNT".equals(type)) discount.put("amountWithCurrency", money(raw, currency));
      input.put("appliedDiscount", discount);
    }
    return input;
  }

  Object shippingRates(Map<String, Object> p) {
    var input = deliveryInput(p, JsonUtils.str(p, "currency"));
    var country = JsonUtils.at(input, "shippingAddress.countryCode");
    if (country == null) throw GatewayException.invalid("请填写配送国家");
    input.put("marketRegionCountryCode", country);
    var data = query.apply("""
        query CsShippingRates($input: DraftOrderAvailableDeliveryOptionsInput!) {
          draftOrderAvailableDeliveryOptions(input: $input) {
            availableShippingRates { title price { amount currencyCode } }
          }
        }
        """, Map.of("input", input));
    return result("rates", JsonUtils.at(data, "draftOrderAvailableDeliveryOptions.availableShippingRates"));
  }

  /**
   * 将 Shopify 地址输出转换为 MailingAddressInput。
   * @param address 原地址或客服编辑后的地址
   * @return 独立的输入对象
   */
  private static Map<String, Object> shippingAddress(Map<String, Object> address) {
    var shipping = new LinkedHashMap<>(address);
    shipping.values().removeIf(Objects::isNull);
    if (shipping.containsKey("countryCodeV2")) {
      shipping.put("countryCode", shipping.remove("countryCodeV2"));
    }
    return shipping;
  }

  /**
   * 新建与试算共用同一价格输入，不向试算提交追踪标签。
   * @param p 草稿表单
   * @return 含运费和折扣的 Shopify 输入
   * @throws GatewayException 运费或商品信息不完整
   */
  private static Map<String, Object> pricingInput(Map<String, Object> p) {
    String currency = JsonUtils.str(p, "currency");
    var input = deliveryInput(p, currency);
    input.put("email", p.get("email"));
    if (p.get("tax_exempt") instanceof Boolean exemptFlag) {
      input.put("taxExempt", exemptFlag);
    }
    input.put("presentmentCurrencyCode", currency);
    String shippingTitle = JsonUtils.str(p, "shipping_title").strip();
    if (!shippingTitle.isEmpty() && p.get("shipping_price") == null)
      throw GatewayException.invalid("请填写运费，免运费请填 0");
    if (p.get("shipping_price") != null)
      input.put("shippingLine", JsonUtils.obj("title", shippingTitle.isEmpty() ? "Shipping" : shippingTitle,
          "priceWithCurrency", money(p.get("shipping_price"), currency)));
    return input;
  }

  /**
   * 使用 Shopify 官方试算，不保存草稿或发送账单。
   * @param params 新草稿表单或已有草稿的待提交改动
   * @return 含税费和总额的结算币种报价
   * @throws GatewayException Shopify 拒绝试算或未返回结果
   */
  Object calculate(Map<String, Object> params) {
    if (params.containsKey("draft_id")) {
      if (JsonUtils.str(params, "reference").isBlank() || JsonUtils.str(params, "expected_edit_token").isBlank()) {
        throw GatewayException.invalid("请刷新草稿后再试算");
      }
    } else if (JsonUtils.list(params.get("items")).isEmpty() || JsonUtils.str(params, "currency").isBlank()) {
      throw GatewayException.invalid("试算需要商品和结算币种");
    }
    var input = params.containsKey("draft_id")
        ? editInput(params, editableDraft(params), true) : pricingInput(params);
    var data = query.apply("""
        mutation CsDraftCalculate($input: DraftOrderInput!) {
          draftOrderCalculate(input: $input) {
            calculatedDraftOrder { %s }
            userErrors { field }
          }
        }
        """.formatted(PRICES), Map.of("input", input));
    var errors = JsonUtils.list(JsonUtils.at(data, "draftOrderCalculate.userErrors"));
    if (!errors.isEmpty()) {
      var field = createField(JsonUtils.list(JsonUtils.at(errors.getFirst(), "field")));
      throw GatewayException.invalid(field + "未通过 Shopify 试算，请核对后重试");
    }
    Object prices = JsonUtils.at(data, "draftOrderCalculate.calculatedDraftOrder");
    if (prices == null) {
      throw new GatewayException(502, "upstream_error", "Shopify 未返回草稿试算结果", false);
    }
    return result("prices", prices);
  }

  Object create(Map<String, Object> p) {
    var input = pricingInput(p);
    input.put("note", p.get("note"));
    input.put("tags", draftTags(p));
    return mutation("draftOrderCreate", """
        mutation CsDraftCreate($input: DraftOrderInput!) {
          draftOrderCreate(input: $input) { draftOrder { %s } userErrors { message field } }
        }
        """.formatted(RECEIPT), Map.of("input", input));
  }

  /**
   * 防止 Shopify 异步计税完成后，使用旧金额发送账单或确认收款。
   * @param draft 操作前读取的 Shopify 回执
   * @param params 客服核对过的金额和币种，旧调用未传金额时沿用版本校验
   * @throws GatewayException 计税尚未完成或金额发生变化
   */
  private static void verifyPrices(Map<String, Object> draft, Map<String, Object> params) {
    if (Boolean.FALSE.equals(draft.get("ready"))) {
      throw GatewayException.invalid("Shopify 仍在计算草稿金额，请稍后刷新");
    }
    if (params.containsKey("expected_tax_exempt")
        && !Objects.equals(params.get("expected_tax_exempt"), draft.get("taxExempt"))) {
      throw GatewayException.invalid("草稿收税设置已变化，请刷新后重新核对");
    }
    if (!params.containsKey("expected_currency")) {
      return;
    }
    var fields = Map.of("expected_tax", "totalTaxSet", "expected_total", "totalPriceSet");
    for (var field : fields.entrySet()) {
      var money = JsonUtils.map(JsonUtils.at(draft, field.getValue() + ".presentmentMoney"));
      String expected = JsonUtils.str(params, field.getKey());
      String actual = JsonUtils.str(money, "amount");
      if (!Objects.equals(params.get("expected_currency"), money.get("currencyCode"))
          || expected.isBlank() || actual.isBlank() || new BigDecimal(expected).compareTo(new BigDecimal(actual)) != 0) {
        throw GatewayException.invalid("草稿税费或含税总额已变化，请刷新后重新核对");
      }
    }
  }

  Object finalize(String action, Map<String, Object> p) {
    String id = JsonUtils.str(p, "draft_id");
    var draft = exactDraft(JsonUtils.str(p, "reference"), id);
    if (draft.isEmpty()) throw GatewayException.invalid("无法确认目标草稿属于当前 CS 请求");
    if ("COMPLETED".equals(draft.get("status"))) return result("draft", draft);
    if (!Objects.equals(p.get("expected_updated_at"), draft.get("updatedAt")))
      throw GatewayException.invalid("草稿已变化，请刷新并核对后再执行");
    verifyPrices(draft, p);
    if (action.equals("invoice")) {
      if (!JsonUtils.str(p, "email").equalsIgnoreCase(JsonUtils.str(draft, "email")))
        throw GatewayException.invalid("草稿收件邮箱已变化，请重新核对");
      if (draft.get("invoiceSentAt") != null) return result("draft", draft);
      return mutation("draftOrderInvoiceSend", """
          mutation CsDraftInvoice($id: ID!, $email: EmailInput!) {
            draftOrderInvoiceSend(id: $id, email: $email) { draftOrder { %s } userErrors { message field } }
          }
          """.formatted(RECEIPT), Map.of("id", id, "email", Map.of("to", p.get("email"))));
    }
    return mutation("draftOrderComplete", """
        mutation CsDraftPaid($id: ID!) {
          draftOrderComplete(id: $id, paymentPending: false) {
            draftOrder { %s } userErrors { message field }
          }
        }
        """.formatted(RECEIPT), Map.of("id", id));
  }

  Object delete(Map<String, Object> p) {
    if (!Boolean.TRUE.equals(p.get("confirm"))) throw GatewayException.invalid("请先确认删除草稿");
    String id = JsonUtils.str(p, "draft_id");
    var draft = exactDraft(JsonUtils.str(p, "reference"), id);
    if (draft.isEmpty()) throw GatewayException.invalid("Shopify 中找不到这份草稿，请刷新状态");
    String status = JsonUtils.str(draft, "status");
    if (!List.of("OPEN", "INVOICE_SENT").contains(status) || draft.get("order") != null)
      throw GatewayException.invalid("只能删除尚未转成正式订单的草稿");
    if (!Objects.equals(p.get("expected_updated_at"), draft.get("updatedAt")))
      throw GatewayException.invalid("草稿已变化，请刷新并核对后再删除");
    var payload = JsonUtils.map(query.apply("""
        mutation CsDraftDelete($input: DraftOrderDeleteInput!) {
          draftOrderDelete(input: $input) { deletedId userErrors { message field } }
        }
        """, Map.of("input", Map.of("id", id))).get("draftOrderDelete"));
    var errors = JsonUtils.list(payload.get("userErrors"));
    if (!errors.isEmpty()) throw GatewayException.invalid(JsonUtils.str(JsonUtils.map(errors.getFirst()), "message"));
    if (!id.equals(payload.get("deletedId")))
      throw new GatewayException(502, "upstream_error", "Shopify 未确认删除目标草稿", false);
    return result("deleted_id", id);
  }

  private Map<String, Object> exactDraft(String reference, String id) {
    var data = query.apply("""
        query DraftBeforeAction($id: ID!) { draftOrder(id: $id) { %s } }
        """.formatted(RECEIPT), Map.of("id", id));
    if (!data.containsKey("draftOrder"))
      throw new GatewayException(502, "upstream_error", "Shopify 未返回草稿状态", false);
    if (data.get("draftOrder") == null) return Map.of();
    var draft = JsonUtils.map(data.get("draftOrder"));
    if (!id.equals(draft.get("id")) || !JsonUtils.list(draft.get("tags")).contains(tag(reference)))
      throw GatewayException.invalid("无法确认目标草稿属于当前 CS 请求");
    return draft;
  }

  private Map<String, Object> mutation(String field, String document, Map<String, Object> variables) {
    var payload = JsonUtils.map(query.apply(document, variables).get(field));
    var errors = JsonUtils.list(payload.get("userErrors"));
    if (!errors.isEmpty()) {
      var first = JsonUtils.map(errors.getFirst());
      String message = JsonUtils.str(first, "message");
      if (field.equals("draftOrderCreate")) {
        String label = createField(JsonUtils.list(first.get("field")));
        message = label + (message.isBlank() ? "未通过 Shopify 校验" : " · " + message);
      }
      throw GatewayException.invalid(message);
    }
    var draft = JsonUtils.map(payload.get("draftOrder"));
    if (JsonUtils.str(draft, "id").isBlank())
      throw new GatewayException(502, "upstream_error", "Shopify 未返回草稿回执", false);
    return result("draft", draft);
  }

  private Map<String, Object> result(Object... fields) {
    var response = JsonUtils.obj(fields);
    response.put("store", store);
    response.put("mock", false);
    return response;
  }

  private static List<Map<String, Object>> nodes(Map<String, Object> data, String field) {
    return JsonUtils.list(JsonUtils.map(data.get(field)).get("nodes")).stream().map(JsonUtils::map).toList();
  }

  private static String search(String field, String value) {
    return field + ":\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
  }

  private static String tag(String reference) {
    return "cs-draft-" + reference;
  }

  private static Map<String, Object> money(Object price, String currency) {
    return JsonUtils.obj("amount", price, "currencyCode", currency);
  }
}
