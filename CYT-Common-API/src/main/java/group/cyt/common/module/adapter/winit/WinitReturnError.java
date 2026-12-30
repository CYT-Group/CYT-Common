package group.cyt.common.module.adapter.winit;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 万邑通退货错误的公开回执。按值隐藏客户资料及凭证，不保存上游原始报文。
 *
 * @author Codex
 * @date 2026-12-30 10:51:38
 */
public final class WinitReturnError {
  /** 可包含业务原因的响应字段，禁止遍历请求快照及其他任意属性。 */
  private static final List<String> FIELDS =
      List.of(
          "msg", "message", "reason", "reasons", "errorMsg", "errorMessage", "errorReason",
          "failReason", "failureReason", "rejectReason", "unavailableReason", "reasonDesc",
          "errorDesc", "errorInfo", "errorList", "errorDetail", "errorMsgs", "failMsg", "subMsg", "errors", "errorDetails", "error", "detail", "details",
          "data", "result", "results");

  /** 按整段语义识别业务说明，不逐词过滤商品、规格、国家和处理建议。 */
  private static final Pattern BUSINESS =
      Pattern.compile(
          "(?i)商品|产品|条码|编码|规格|型号|下单|建单|退货|订单|出库单|仓库|收货仓|退货仓|渠道|服务|运费|价格|报价|限制|限重|限长|重量|尺寸|包裹|包材|外箱|长宽|长度|宽度|高度|"
              + "最长边|次长边|最短边|体积|实重|毛重|周长|围长|电池|带电|危险品|敏感货|液体|锂电|磁性|禁运|违禁|揽收|取件|品名|纯电|超重|超长|国家|地区|区域|数量|单品|面单|物流|"
              + "权限|授权|承运|配送|派送|偏远|材积|申报|进口|出口|报关|清关|海关|关税|税率|备案|注册|审核|认证|资质|有效期|币种|库存|保质期|分类|资料|属性|状态|系统|操作|"
              + "不合法|无权限|参数|范围|不属于|不对|未填|未找到|未提供|未完成|不可|只允许|生效|当前|复核|暂不能|校对|未在|报备|前往|建议|尚未|暂不|暂时|仅支持|仍需|方可|激活|受理|提交|设置|添加|填写|登记|启用|绑定|验证|检查|处理|不足|超限|过长|过短|不匹配|不存在|"
              + "失败|错误|校验|有误|无效|拒绝|异常|过期|超时|重复|已存在|格式|必填|为空|不在|不能|不允许|不符|不支持|不正确|不合法|不完整|未通过|未开通|未维护|未设置|未配置|"
              + "不一致|超过|超出|无法|缺少|缺失|必须|组成|大于|小于|不满足|不接受|请|补充|完善|补齐|维护|重新|重试|联系|确认|核对|"
              + "country|warehouse|weight|dimension|length|width|height|girth|batter|dangerous|hazard|merchandise|sku|product|parcel|package|limit|channel|carrier|service|"
              + "customs|declar|import|export|registr|register|approv|review|status|inventory|restriction|invalid|required|missing|empty|incorrect|format|support|exceed|"
              + "failed|error|unavailable|denied|expired|duplicate|please|cannot|must|not |already |unable|too (?:long|short)");

  /** 先处理凭证和链接，避免分隔符将签名、Cookie 或带空格的密钥拆开。 */
  private static final Pattern CREDENTIAL =
      Pattern.compile(
          "(?i)(?<![a-z0-9._%+-])[a-z0-9._%+-]+@[a-z0-9.-]+|https?://[^\\s，；。！]+|(?<![a-z0-9])(?:bearer|basic)\\s+[^\\s，；。！,;]+|eyJ[a-z0-9_-]+\\.[a-z0-9_-]+\\.[a-z0-9_-]+|"
              + "(?:(?<![a-z])(?:(?:(?:access|refresh|auth|app|api|session|id|user|x)[ _-]?)?token|(?:client|app|api|access)?[ _-]?secret(?:[ _-]?key)?|"
              + "(?:client|app|api|access|private|secret|x-api)[ _-]?key(?:[ _-]?id)?|client[ _-]?id|(?:client[ _-]?)?sign(?:ature)?|password|passwd|authorization|cookie|session[ _-]?id)"
              + "(?![a-z])|密钥|密码|令牌|签名|凭证)[\"\\x27]?\\s*(?:[:：=为是]|\\s+(?!(?:is |must |required|invalid|expired))|[\\[【(（])"
              + "\\s*(?:\"[^\"\\r\\n]*\"|\\x27[^\\x27\\r\\n]*\\x27|(?:bearer|basic)\\s+[^\\s，；。！,;]+|[^\\r\\n，；。！,;]+?(?= *(?:不匹配|不允许|无法|未通过|请|导致| is | must )|[，；。！,;\\r\\n]|$))");

  /** 处理未标明字段名的邮箱、国际电话号码和长串凭据。 */
  private static final Pattern CONTACT =
      Pattern.compile(
          "(?i)((?:商品编码|产品编码|条码|规格|型号|sku|productCode|merchandiseCode)[ :：=（(\\[【]*[a-z0-9._-]+)|"
              + "(?<![a-z0-9])\\+?\\d(?:[\\s().-]*\\d){7,17}(?![a-z0-9])|"
              + "(?<![a-z0-9])[a-f0-9]{32,}(?![a-z0-9])");

  /** 识别隐私字段名，保留字段自身及后面的格式要求。 */
  private static final Pattern FIELD =
      Pattern.compile(
          "(?i)(?:(?:收件人|发件人|寄件人|收货人|买家|客户|用户|联系人)?(?:姓名|名字|电话(?:号码)?|手机(?:号码|号)?|邮箱|电子邮件|地址[12]?|街道|门牌号?|城市|州省|省份|邮编|邮政编码|税号|身份证号?)|"
              + "收件人|发件人|寄件人|收货人|买家|联系人|请联系(?!万邑通|客服|管理员|技术|仓库|运营|服务|卖家)|客户名称|客户编号|(?:客户|卖家|原|退货|出库)?订单号|运单号|跟踪号|物流单号|"
              + "(?<!product )(?<!merchandise )(?<!channel )(?<![a-z])(?:(?:buyer|sender|receiver|recipient|consignee|contact|customer|user|shipping)[ _-]?)?(?:full[ _-]?name|(?:first|last)[ _-]?name|name|phone(?:number)?|"
              + "mobile|tel(?:ephone)?|e-?mail|address(?:[ _-]?line)?[12]?|street|house[ _-]?(?:no|number)|city|state|province|post[ _-]?code|postal[ _-]?code|zip(?:[ _-]?code)?|"
              + "vat(?:[ _-]?(?:no|number|id))?|tax[ _-]?(?:id|no)|(?:customer|seller|shipping|express|tracking|order)[ _-]?(?:order[ _-]?)?(?:no|number|id)|"
              + "buyer|receiver|recipient|sender|consignee)(?![a-z]))"
              + "(?:(?:校验失败|验证失败|格式错误|不合法|无效|错误|有误|不正确| is invalid| invalid)(?=\\s|[:：=【(\\[（]))?");

  /** 区分实际值和校验语句，脱敏后仍保留具体失败条件。 */
  private static final Pattern RULE =
      Pattern.compile(
          "(?i)与邮编|与国家|与寄件|所填|中不能|中不得|中不允许|和邮箱|与城市|和邮编|应包含|超长|国家|的地址|缺少|不足|未设置|未配置|需填写|应为|应当|为必填项|未填|已被|不对|格式|长度|字符|"
              + "不能为空|必填|为必填|不允许|不在|不是|不符|不支持|不正确|不合法|不完整|不能|不可|不一致|不匹配|不属于|无效|有误|异常|错误|校验|缺失|未通过|不存在|"
              + "已存在|重复|无法|过长|过短|超过|超出|必须|只能|需要|由\\d|为[空必]|为空|限制|要求|未填写|未提供|未找到|未维护|请|导致|"
              + "(?<![a-z0-9_-])(?:is|are|was|does|must|should|cannot|can not|invalid|required|missing|exceeds?|length|format|not|too|has|failed|please)\\b");

  /** 单独替换括号、引号里的隐私值，避免抹掉后续业务规则。 */
  private static final Pattern WRAPPED =
      Pattern.compile(
          "(?i)(\\s*[\"\\x27]?\\s*[:：=为是]?\\s*[\\[【(（\"\\x27])[^】\\])）\"\\x27]*([】\\])）\"\\x27])");

  /** 保留值之前的分隔符。 */
  private static final Pattern SEPARATOR =
      Pattern.compile(
          "(?i)\\s*(?:[:：=]|[为是](?![空必]))?\\s*");

  /** 省略只含隐私值的分句。 */
  private static final Pattern PRIVATE_ONLY =
      Pattern.compile(
          "(?i)(?:请联系|联系人|邮政编码|(?:客户|卖家|原|退货|出库)?订单号)[\\s:：=为是【】\\[\\]()（）*]+");

  /** 复核不能凭复合回执中的单个字段放行。 */
  private static final Pattern CONFLICT =
      Pattern.compile(
          "(?i)重复|已存在|超时|权限|duplicate|already exists|timeout|denied");

  /** 请求快照、原始结构和控制字符不能作为业务原因透传。 */
  private static final Pattern SNAPSHOT =
      Pattern.compile(
          "(?i)[\\x00-\\x08\\x0b\\x0c\\x0e-\\x1f{}]|</?[a-z]|(?:request|payload|headers?|请求参数|请求报文)\\s*[:：=]");

  /** 剥离原因前缀。 */
  private static final Pattern PREFIX =
      Pattern.compile(
          "^(?:不通过|失败)?原因[:：] *");

  /** 仅描述失败类型的前缀不占用具体原因的展示空间。 */
  private static final Pattern GENERIC =
      Pattern.compile(
          "(?i)^(?:winit|万邑通)?(?:产品|渠道)?限制(?:校验)?(?:(?:不|未)通过)?$|^(?:不通过|失败)?原因[:：]?$");

  /** 已去重的原因，按上游业务字段顺序排列。 */
  private final LinkedHashSet<String> parts = new LinkedHashSet<>();

  /** 只在当前调用中使用的请求回显匹配器。 */
  private final List<Pattern> echoes = new java.util.ArrayList<>();

  /** 限制异常响应的遍历规模。 */
  private int remaining = 64;

  /** 每次上游异常独立收集。 */
  private WinitReturnError() {}

  /**
   * 构造可传给调用方的错误，保留原错误码、重试策略和安全的业务说明。
   *
   * @param response 上游错误回执
   * @param hint 网关配置提示
   * @param request 本次发送的签名报文
   * @return 已脱敏的异常
   */
  static GatewayException failure(
      Map<String, Object> response, String hint, Map<String, Object> request) {
    String code = JsonUtils.str(response, "code").strip();
    if (!code.matches("0[0-9]{10}")) code = "";
    String reason = code.isEmpty() ? "" : describe(response, request);
    String message = "万邑通返回 code=" + code + ": " + reason;
    if (hint != null) message += "（" + hint + "）";
    var detail = JsonUtils.obj("code", code, "msg", reason);
    // 草稿自助复核只允许依据原始、完整的字段校验，不能让裁剪后的片段改变判断。
    String original = JsonUtils.str(response, "msg").strip().replaceFirst("[。.]$", "");
    if (!reason.equals(original) || CONFLICT.matcher(original).find()) {
      detail.put("validationBlocked", true);
    }
    return new GatewayException(502, "upstream_error", message, hint == null)
        .code(code)
        .detail(detail);
  }

  /**
   * 提取业务原因，日志写入前也走相同边界。
   *
   * @param value 上游响应或已投影的错误明细
   * @return 可展示的短文本，无可用原因时为空串
   */
  public static String describe(Object value) {
    return describe(value, Map.of());
  }

  /**
   * 按本次实际发送的字段识别没有标签的客户资料和签名，不保留请求快照。
   *
   * @param value 回执或渠道不可用说明
   * @param request 本次请求参数
   * @return 脱敏后的业务说明
   */
  static String describe(Object value, Map<String, Object> request) {
    var error = new WinitReturnError();
    error.protect(request);
    if (request.get("data") instanceof Map<?, ?> data) error.protect(data);
    error.collect(value, 0);
    String text = String.join("，", error.parts);
    return text.substring(0, Math.min(2048, text.length()));
  }

  /**
   * 将本次请求中的隐私值按字面量匹配，防止同一值在无字段名的消息里回显。
   *
   * @param fields 网关签名参数或退货参数
   */
  private void protect(Map<?, ?> fields) {
    for (String key : List.of("app_key", "client_id", "client_sign", "sign", "email", "name",
        "phone", "address1", "address2", "buyerCity", "buyerState", "buyerPostcode", "city",
        "state", "postcode", "vatNo", "VATNo", "shippingNo", "customerOrderNo", "sellerOrderNo",
        "trackingNo", "expressNo", "receiverName", "collectionAddress", "outboundOrderNo")) {
      if (!(fields.get(key) instanceof String raw)) continue;
      String text = raw.strip();
      if (text.length() < 2 || text.length() > 2048) continue;
      echoes.add(Pattern.compile("(?iu)(?<![a-z0-9])" + Pattern.quote(text) + "(?![a-z0-9])"));
    }
  }

  /**
   * 在限定层数内查找错误文本。
   *
   * @param value 当前节点
   * @param depth 嵌套层数
   */
  private void collect(Object value, int depth) {
    if (remaining-- <= 0 || parts.size() >= 64) return;
    if (value instanceof String text) {
      String message = SNAPSHOT.split(text.substring(0, Math.min(2048, text.length())), 2)[0];
      for (Pattern echo : echoes) message = echo.matcher(message).replaceAll("***");
      message = CREDENTIAL.matcher(message.replaceAll("[ \\t]+", " ")).replaceAll("***");
      for (String part : message.split("[。；;\\r\\n，,！!]+")) {
        if (parts.size() >= 64) break;
        addPart(part.strip());
      }
    } else if (depth < 6 && value instanceof Map<?, ?> fields) {
      for (String key : FIELDS) {
        if (fields.containsKey(key)) collect(fields.get(key), depth + 1);
      }
    } else if (depth < 6 && value instanceof List<?> entries) {
      for (Object entry : entries.subList(0, Math.min(12, entries.size()))) {
        collect(entry, depth + 1);
      }
    }
  }

  /**
   * 提取完整业务分句，日志二次处理不能再损失 SKU 和校验要求。
   *
   * @param part 单条原始原因
   */
  private void addPart(String part) {
    String text = PREFIX.matcher(part).replaceFirst("");
    if (text.isEmpty() || GENERIC.matcher(text).matches()) return;
    String masked = CONTACT.matcher(text).replaceAll(match -> match.group(1) == null ? "***" : match.group(1));
    String safe = maskFields(masked).strip();
    if (PRIVATE_ONLY.matcher(safe).matches()) return;
    if (BUSINESS.matcher(safe).find() && !GENERIC.matcher(safe.replace("***", "").strip()).matches()) {
      parts.add(safe);
    }
  }

  /**
   * 只遮盖隐私字段的实际内容，保留字段名称和校验条件。
   *
   * @param text 已移除凭证、邮箱和电话的文字
   * @return 脱敏后的单条原因
   */
  private static String maskFields(String text) {
    var result = new StringBuilder();
    var field = FIELD.matcher(text);
    int start = 0;
    while (field.find(start)) {
      result.append(text, start, field.end());
      start = field.end();
      var wrapped = WRAPPED.matcher(text).region(start, text.length());
      if (wrapped.lookingAt()) {
        result.append(wrapped.group(1)).append("***").append(wrapped.group(2));
        start = wrapped.end();
        continue;
      }
      var separator = SEPARATOR.matcher(text).region(start, text.length());
      separator.lookingAt();
      int value = separator.end();
      var rule = RULE.matcher(text);
      int end = rule.find(value) ? rule.start() : text.length();
      if (end == value) continue;
      result.append(text, start, value).append("***");
      if (Character.isWhitespace(text.charAt(end - 1))) result.append(' ');
      start = end;
    }
    return result.append(text, start, text.length()).toString();
  }
}
