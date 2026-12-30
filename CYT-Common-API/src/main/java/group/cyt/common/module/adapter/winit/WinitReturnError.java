package group.cyt.common.module.adapter.winit;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 万邑通退货错误的公开回执。只保留业务词、计量值和限制条件，不保存上游原始报文。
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

  /** 退货校验相关主题。 */
  private static final Pattern TOPIC =
      Pattern.compile(
          "(?i)商品|产品|条码|编码|下单|退货|订单|出库单|仓库|收货仓|渠道|服务|运费|价格|报价|限制|限重|限长|重量|尺寸|包裹|包材|外箱|长宽|长度|宽度|高度|"
              + "最长边|次长边|最短边|体积|实重|毛重|周长|围长|电池|带电|危险品|敏感货|液体|锂电|磁性|禁运|违禁|揽收|取件|品名|纯电|超重|超长|邮编|邮政编码|地址|"
              + "门牌|电话格式|电话长度|姓名长度|城市|州省|省份|国家|地区|区域|税号|数量|单品|面单|物流|权限|授权|承运|配送|派送|偏远|材积|VAT|buyer|postcode|postal|"
              + "zip|city|state|country|address|houseNo|warehouse|weight|dimension|length|width|"
              + "height|girth|batter|dangerous|hazard|merchandise|sku|product|parcel|package|limit|"
              + "channel|carrier|service");

  /** 允许展示的业务词汇，数字只能出现在明确的计量值、限值或规则长度中。 */
  private static final Pattern TOKEN =
      Pattern.compile(
          "(?i)(?:重量|限重|长度|宽度|高度|周长|体积|实重|最长边|限制值|限值|上限|下限|最大值|最小值|超过|大于|小于|计费重|材积重|体积重|周围长|长|宽|高)(?:为|"
              + "是)?[ :：\\[【(（]*[0-9]{1,4}(?:\\.[0-9]{1,4})?(?![0-9.])|"
              + "(?<![a-z0-9.])[0-9]{1,4}(?:\\.[0-9]{1,4})?(?= *(?:kg|cm|mm|lb|g|m)(?![a-z0-9])|"
              + " *(?:公斤|千克|克|厘米|毫米|米|位|个|字符|件))|万邑通|校验项|当前|本次|实际|下单|建单|订单号|原订单|订单|原单|出库单|单品|品类|商品|货物|货品|特货|危险品类别|特殊属性|内电|含电|配套电池|含磁|超尺寸|"
              + "产品|货件|品名|品种|条码|编码|属性|类型|类别|退货|可退|已退|入库|出库|上架|处理|方式|策略|规则|规格|型号|仓库|收货仓|退货仓|目的仓|仓储|海外仓|"
              + "仓别|目的地|始发地|始发国|目的国|发货|寄件人?|收件人?|发件人?|收件方|寄件方|收货|买家|德国|英国|美国|国家|代码|地区|区域|范围|覆盖|偏远|城市|州省|"
              + "省份|邮编|邮政|电话格式|电话长度|姓名长度|门牌号|门牌|街道|地址|税号|格式|数字|字符|组成|位数字|位数|必填项|必填|字段|数量|总数|件数|重量段|重量区间|库存|面单|物流|渠道|"
              + "服务|运输|运费|价格|报价|计价|承运|派送|配送|揽收|取件|送达|派件|分区|邮区|服务区|禁寄|禁运|停运|偏远地区|快递|可用|不可用|不可达|开通|存在|找到|重复|超时|状态|未提交|取消|撤销|原始|申请|"
              + "权限|授权|不通过原因|限制|起始|最小值|最大值|超出范围|限重|限长|重量|计费|尺寸|包裹|包材|外箱|整箱|长度|宽度|高度|最长边|次长边|最短边|单边|三边|体积|实重|毛重|净重|周长|"
              + "围长|材积|边长|长宽高|长宽|宽高|最大|最小|最高|最低|上限|下限|阈值|千克|公斤|厘米|毫米|电池|锂电池|锂电|带电|纯电|内置|配套|配电|带有|危险品|"
              + "危险|敏感货|液体|粉末|磁性|带磁|普货|特殊|特性|分类|易燃|违禁品|禁运品|超重|超长|超限|超出|超过|超标|大于|小于|高于|低于|等于|少于|多于|至少|"
              + "至多|最多|最少|不足|区间|均|过大|过小|过高|过低|过长|过短|支持|符合|满足|允许|拒绝|禁止|通过|校验|验证|审核|无效|有误|错误|不合规|不合格|不接受|正确|"
              + "合法|异常|失败|成功|缺少|不能为空|为空|有效|适用|一致|相符|匹配|可选|可达|需要|要求|必须|只能|包含|含有|之和|总和|合计|以及|或者|其中|原因|"
              + "以下|如下|无法|不能|不得|没有|不可|不|未|无|非|禁|与|为|是|和|或|在|的|由|值|该|此|已|有|含|可|需|仅|至|按|且|内|外|长|宽|高|重|限|"
              + "总|单|件|个|位|克|米|倍|(?<=[0-9])(?:kg|lb|cm|mm|g|m)(?![a-z0-9_])|(?<![a-z0-9_])(?:sku|"
              + "winit|dhl|ups|fedex|UN348[01]|UN309[01]|OSF[0-9]{9}|vat(?:no|number)?|"
              + "buyer(?:country|postcode|city|state)|zip|post|postal|postcode|country|city|state|"
              + "address[12]?|houseNo|warehouseCode|(?:winit)?productCode|customerOrderNo|"
              + "handleStrategy|handleMethod|package(?:length|width|height|weight)|product|"
              + "merchandise(?:code)?|code|does|exists?|is|are|no|not|allowed|supported|support|"
              + "available|unavailable|lithium|battery|batteries|dangerous|goods|hazardous|package|"
              + "parcel|weight|dimensions?|length|width|height|girth|limits?|exceeds?|exceeded|the|"
              + "max(?:imum)?|min(?:imum)?|of|for|this|channel|carrier|service|delivery|area|to|in|"
              + "must|be|less|greater|than|invalid|valid|cannot|empty|required|missing|already|"
              + "duplicate|timeout|denied|kg|lb|cm|mm|g|m)(?![a-z0-9_])|[ \\[\\]【】()（）:：≤≥=×%+*/-]");

  /** 联系方式和凭据先整体移除，避免其中的业务词被误当成原因。 */
  private static final Pattern PRIVATE =
      Pattern.compile(
          "(?i)(?:[a-z0-9._%+-]+@[a-z0-9.-]+|https?://\\S+|(?:(?:access[_-]?)?token|"
              + "(?:client[_-]?)?secret|password|authorization|(?:client[_-]?)?sign(?:ature)?|(?:app|"
              + "api)[_-]?key|name|phone|email|姓名|联系人|密钥|密码|令牌|签名|电话|手机|邮箱)\\s*[:：= ]\\s*.*)");

  /** 忽略只包含地址等字段值而没有校验说明的片段。 */
  private static final Pattern PRIVATE_ONLY =
      Pattern.compile(
          "(?i)^(?:寄件人?|发件人?|收件人?|买家)?(?:地址[12]?|门牌号?|街道|城市|邮编|邮政编码|税号|VATNo|postcode|"
              + "buyerPostcode|address[12]?|houseNo)(?:街道|门牌号?|[* :：=0-9\\[\\]【】/-])*$");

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

  /** 限制异常响应的遍历规模。 */
  private int remaining = 64;

  /** 每次上游异常独立收集。 */
  private WinitReturnError() {}

  /**
   * 构造可传给调用方的错误，保留原错误码、重试策略和安全的业务说明。
   *
   * @param response 上游错误回执
   * @param hint 网关配置提示
   * @return 已脱敏的异常
   */
  static GatewayException failure(Map<String, Object> response, String hint) {
    String code = JsonUtils.str(response, "code").strip();
    if (!code.matches("0[0-9]{10}")) code = "";
    String reason = code.isEmpty() ? "" : describe(response);
    String message = "万邑通返回 code=" + code + ": " + reason;
    if (hint != null) message += "（" + hint + "）";
    var detail = JsonUtils.obj("code", code, "msg", reason);
    // 草稿自助复核只允许依据原始、完整的字段校验，不能让裁剪后的片段改变判断。
    String original = JsonUtils.str(response, "msg").strip().replaceFirst("[。.]$", "");
    if (!reason.equals(original)) {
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
    var error = new WinitReturnError();
    error.collect(value, 0);
    String text = String.join("，", error.parts);
    return text.substring(0, Math.min(320, text.length()));
  }

  /**
   * 在限定层数内查找错误文本。
   *
   * @param value 当前节点
   * @param depth 嵌套层数
   */
  private void collect(Object value, int depth) {
    if (remaining-- <= 0 || parts.size() >= 12) return;
    if (value instanceof String text) {
      for (String part : text.substring(0, Math.min(2048, text.length())).split("[。；;\\r\\n，,！!]+")) {
        if (parts.size() >= 12) break;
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
   * 将业务词之间无法确认的值统一打码，不允许自由文本落入日志或接口。
   *
   * @param part 单条原始原因
   */
  private void addPart(String part) {
    if (!TOPIC.matcher(part).find()) return;
    String text = PRIVATE.matcher(PREFIX.matcher(part).replaceFirst("")).replaceAll("***");
    if (GENERIC.matcher(text.replace("***", "").strip()).matches()) return;
    var tokens = TOKEN.matcher(text);
    var safe = new StringBuilder();
    int end = 0;
    while (tokens.find()) {
      if (tokens.start() != end) safe.append("***");
      safe.append(tokens.group());
      end = tokens.end();
    }
    if (end < text.length()) safe.append("***");
    if (TOPIC.matcher(safe).find() && !PRIVATE_ONLY.matcher(safe).matches()) {
      parts.add(safe.toString().strip());
    }
  }
}
