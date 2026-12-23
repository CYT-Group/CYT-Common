package group.cyt.common.module.adapter.docusign;

import static group.cyt.common.core.util.JsonUtils.at;
import static group.cyt.common.core.util.JsonUtils.integer;
import static group.cyt.common.core.util.JsonUtils.list;
import static group.cyt.common.core.util.JsonUtils.map;
import static group.cyt.common.core.util.JsonUtils.obj;
import static group.cyt.common.core.util.JsonUtils.read;
import static group.cyt.common.core.util.JsonUtils.sha;
import static group.cyt.common.core.util.JsonUtils.str;
import static group.cyt.common.core.util.JsonUtils.write;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.module.credential.service.CredentialService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * DocuSign 发签归属登记与 Connect 回调事件可靠投递服务。
 *
 * 发签归属与事件投递共用环境、账号与信封编号；通过数据库唯一约束实现回调去重，并借助尝试次数租约实现多实例安全接管与空闲退避轮询。
 *
 * @author linjiapeng
 * @date 2026-12-15 17:05:55
 */
@Service
public class DocusignDelivery {
  private static final Logger log = LoggerFactory.getLogger(DocusignDelivery.class);
  private static final long IDLE_BACKOFF_MS = 30_000L;
  private static final Set<String> STATES =
      Set.of("sent", "delivered", "completed", "declined", "voided");
  private static final List<String> ROUTE =
      List.of("system", "business_type", "business_id", "request_id");

  private final GatewayStore store;
  private final CredentialService credentials;
  private final DocusignPublisher publisher;
  private final AtomicLong nextScheduledPollAt = new AtomicLong();

  /**
   * 构造 DocuSign 投递服务。
   *
   * @param store JDBC 持久化仓库
   * @param credentials 凭据服务
   * @param publisher Pub/Sub 事件发布器
   */
  public DocusignDelivery(
      GatewayStore store, CredentialService credentials, DocusignPublisher publisher) {
    this.store = store;
    this.credentials = credentials;
    this.publisher = publisher;
  }

  /**
   * 解析当前生效的 DocuSign 环境（prod 或 demo）。
   *
   * @return 规范化后的环境名称
   * @throws GatewayException 配置值非法时抛出 503
   */
  public String environment() {
    return switch (credentials.resolve("DOCUSIGN_ENV", "").trim().toLowerCase(Locale.ROOT)) {
      case "prod", "production" -> "prod";
      case "", "demo" -> "demo";
      default -> throw GatewayException.config("DocuSign 环境无效");
    };
  }

  /**
   * 读取必填的 DocuSign 账号标识。
   *
   * @return 账号标识
   */
  public String account() {
    return credentials.required("DOCUSIGN_ACCOUNT_ID", "");
  }

  /**
   * 在调用上游发签前预占信封归属记录，以唯一约束拦截重复请求。
   *
   * @param env DocuSign 环境
   * @param account DocuSign 账号
   * @param system 调用方系统标识
   * @param params 发签参数
   * @return 预占记录主键 ID
   * @throws GatewayException 重复发签抛出 409，配置缺失抛出 503，红人签署人超过一名抛出 422
   */
  public long reserve(String env, String account, String system, Map<String, Object> params) {
    credentials.required("DOCUSIGN_HMAC_KEY", "");
    if (!publisher.enabled()) {
      throw GatewayException.config("未配置 DocuSign 事件主题");
    }
    String recipient = null;
    for (Object item : list(params.get("recipients"))) {
      var signer = map(item);
      if ("Influencer".equals(signer.get("role_name"))) {
        if (recipient != null) {
          throw GatewayException.invalid("同一信封仅支持一名红人");
        }
        recipient = str(signer, "recipient_id");
      }
    }
    try {
      return store.insert(
          "docusign_envelopes",
          obj(
              "environment",
              env,
              "account_id",
              account,
              "view_recipient",
              recipient,
              "system",
              system,
              "business_type",
              params.get("business_type"),
              "business_id",
              params.get("business_id"),
              "request_id",
              params.get("request_id")));
    } catch (DuplicateKeyException error) {
      throw new GatewayException(409, "duplicate_request", "请先核对原发签请求", false);
    }
  }

  /**
   * 上游发签成功后将外部信封编号与初始状态回填至预占记录。
   *
   * @param id 预占记录主键
   * @param envelope 上游返回的信封编号
   * @param status 初始信封状态
   * @throws GatewayException 回填行数非 1 或编号为空时抛出 502
   */
  public void bind(long id, String envelope, String status) {
    int updated =
        envelope.isBlank()
            ? 0
            : store.update(
                "UPDATE docusign_envelopes SET envelope_id=?, status=? WHERE id=? AND envelope_id IS NULL",
                envelope,
                status,
                id);
    if (updated != 1) {
      throw new GatewayException(502, "envelope_unconfirmed", "信封归属待确认", false);
    }
  }

  /**
   * 判断指定信封是否归属于目标调用方系统。
   *
   * @param env DocuSign 环境
   * @param account DocuSign 账号
   * @param system 调用方系统标识
   * @param envelope 信封编号
   * @return 归属匹配返回 true
   */
  public boolean owns(String env, String account, String system, String envelope) {
    var row = owner(env, account, envelope);
    return row != null && system.equals(row.get("system"));
  }

  /**
   * 批量过滤出归属于指定调用方系统的信封编号集合。
   *
   * @param env DocuSign 环境
   * @param account DocuSign 账号
   * @param system 调用方系统标识
   * @param upstream 上游返回的信封列表
   * @return 当前系统拥有的信封编号集合
   */
  public Set<String> ownedIds(String env, String account, String system, List<Object> upstream) {
    if (upstream.isEmpty()) {
      return Set.of();
    }
    var args = new ArrayList<Object>(List.of(env, account, system));
    upstream.forEach(entry -> args.add(str(map(entry), "envelopeId")));
    String placeholders = String.join(",", Collections.nCopies(upstream.size(), "?"));
    var ids = new HashSet<String>();
    for (var row :
        store.rows(
            "SELECT envelope_id FROM docusign_envelopes WHERE environment=? AND account_id=? "
                + "AND system=? AND envelope_id IN ("
                + placeholders
                + ")",
            args.toArray())) {
      ids.add(str(row, "envelope_id"));
    }
    return ids;
  }

  /**
   * 查询允许生成嵌入式签署链接的红人 recipient_id。
   *
   * @param env DocuSign 环境
   * @param account DocuSign 账号
   * @param system 调用方系统标识
   * @param envelope 信封编号
   * @return 登记的红人 recipient_id
   * @throws GatewayException 无权访问或未登记可嵌入签署人时抛出 403
   */
  public String viewRecipient(String env, String account, String system, String envelope) {
    var row = owner(env, account, envelope);
    if (row == null || !system.equals(row.get("system")) || str(row, "view_recipient").isBlank()) {
      throw GatewayException.forbidden("信封没有登记可嵌入签署的红人");
    }
    return str(row, "view_recipient");
  }

  /**
   * 生成写入 DocuSign 信封自定义字段的归属路由元数据。
   *
   * @param system 调用方系统标识
   * @param params 发签参数
   * @return 自定义文本字段列表
   */
  public static List<Map<String, Object>> fields(String system, Map<String, Object> params) {
    return ROUTE.stream()
        .map(
            fieldName ->
                obj(
                    "name",
                    "cyt_" + fieldName,
                    "show",
                    "false",
                    "value",
                    "system".equals(fieldName) ? system : params.get(fieldName)))
        .toList();
  }

  /**
   * 接收并持久化 DocuSign Connect 回调事件；先凭唯一约束落库去重再确认响应，并立即唤醒投递任务。
   *
   * @param payload 已验签的回调 JSON 体
   * @param trace 链路标识
   * @return 处理结果（accepted / duplicate / ignored）
   */
  public String receive(Map<String, Object> payload, String trace) {
    var data = map(payload.get("data"));
    var summary = map(data.get("envelopeSummary"));
    String env = environment();
    String account = account();
    if (!account.equalsIgnoreCase(str(data, "accountId"))) {
      throw GatewayException.forbidden("DocuSign 回调账号不匹配");
    }
    String event = str(payload, "event");
    if (!event.startsWith("envelope-") || !STATES.contains(event.substring(9))) {
      return "ignored";
    }
    String status = event.substring(9);
    String envelope = str(data, "envelopeId");
    if (!envelope.matches("[a-zA-Z0-9_-]{1,128}")
        || !envelope.equals(str(summary, "envelopeId", envelope))) {
      throw GatewayException.invalid("无效信封编号");
    }
    String changed = str(summary, "statusChangedDateTime");
    String occurred = changed.isBlank() ? str(payload, "generatedDateTime") : changed;
    // 重试时 generatedDateTime 可能变化，去重键仅使用稳定业务字段组合。
    String eventKey = sha(write(List.of(env, account, envelope, status, changed)));
    try {
      store.insert(
          "docusign_events",
          obj(
              "event_id",
              eventKey,
              "trace_id",
              trace,
              "environment",
              env,
              "account_id",
              account,
              "envelope_id",
              envelope,
              "status",
              status,
              "occurred_at",
              occurred.isBlank() ? GatewayStore.now() : GatewayStore.timestamp(occurred),
              "hints",
              write(hints(data, summary))));
      nextScheduledPollAt.set(0L);
      return "accepted";
    } catch (DuplicateKeyException duplicate) {
      return "duplicate";
    }
  }

  /**
   * 定时轮询投递入口：空闲时自动退避至 30 秒降低数据库查询频率，新回调到达时立即唤醒。
   */
  @Scheduled(fixedDelayString = "${DOCUSIGN_DELIVERY_DELAY_MS:3000}")
  public void scheduledDispatch() {
    if (!publisher.enabled()) {
      return;
    }
    long now = System.currentTimeMillis();
    if (now < nextScheduledPollAt.get()) {
      return;
    }
    boolean processed = dispatchBatch();
    nextScheduledPollAt.set(processed ? 0L : now + IDLE_BACKOFF_MS);
  }

  /**
   * 立即执行一轮待投递事件派发。
   */
  public void dispatch() {
    dispatchBatch();
  }

  private boolean dispatchBatch() {
    if (!publisher.enabled()) {
      return false;
    }
    String env = environment();
    String account = account();
    var rows =
        store.rows(
            """
            SELECT * FROM docusign_events
            WHERE environment=? AND account_id=?
              AND state='pending' AND next_attempt <= CURRENT_TIMESTAMP
            ORDER BY next_attempt, id
            LIMIT 25
            """,
            env,
            account);
    if (rows.isEmpty()) {
      return false;
    }
    for (var row : rows) {
      int attempt = integer(row.get("attempts"), 0) + 1;
      Object id = row.get("id");
      // 以尝试次数和租约抢占，进程退出后其他实例可安全接管，外部网络发布不持有数据库事务。
      int claimed =
          store.update(
              """
              UPDATE docusign_events SET attempts=attempts+1, next_attempt=?
              WHERE id=? AND state='pending' AND attempts=? AND next_attempt <= CURRENT_TIMESTAMP
              """,
              after(90L),
              id,
              attempt - 1);
      if (claimed != 1) {
        continue;
      }
      String failure = "unmatched";
      try {
        var owner = owner(env, account, str(row, "envelope_id"));
        if (owner != null) {
          var hints = read(str(row, "hints"));
          if (!owner.entrySet().containsAll(hints.entrySet())) {
            fail(row, attempt, "conflict");
            continue;
          }
          String status = str(row, "status");
          var event = obj("version", "1.0", "event_type", "envelope." + status);
          for (String name : ROUTE) {
            event.put(name, owner.get(name));
          }
          for (String name :
              List.of(
                  "environment", "event_id", "trace_id", "envelope_id", "status", "occurred_at")) {
            event.put(name, row.get(name));
          }
          failure = "failed";
          String messageId = publisher.publish(event);
          store.atomic(
              () -> {
                int marked =
                    store.update(
                        """
                        UPDATE docusign_events
                        SET state='published', published_at=CURRENT_TIMESTAMP, message_id=?
                        WHERE id=? AND state='pending' AND attempts=?
                        """,
                        messageId,
                        id,
                        attempt);
                if (marked == 1) {
                  store.update(
                      """
                      UPDATE docusign_envelopes SET status=?
                      WHERE id=?
                        AND status NOT IN ('completed','declined','voided')
                        AND NOT (status='delivered' AND ?='sent')
                      """,
                      status,
                      owner.get("id"),
                      status);
                }
                return true;
              });
          continue;
        }
      } catch (RuntimeException error) {
        log.warn(
            "DocuSign event delivery failed, eventId={} type={}",
            row.get("event_id"),
            error.getClass().getSimpleName());
      }
      fail(row, attempt, failure);
    }
    return true;
  }

  private Map<String, Object> owner(String env, String account, String envelope) {
    return store.one(
        "SELECT * FROM docusign_envelopes WHERE environment=? AND account_id=? AND envelope_id=?",
        env,
        account,
        envelope);
  }

  private static Map<String, Object> hints(Map<String, Object> data, Map<String, Object> summary) {
    Map<String, Object> result = new LinkedHashMap<>();
    for (var source : List.of(summary, data)) {
      for (var entry : list(at(source, "customFields.textCustomFields"))) {
        var field = map(entry);
        String key = str(field, "name");
        if (!key.startsWith("cyt_") || !ROUTE.contains(key.substring(4))) {
          continue;
        }
        String value = str(field, "value");
        if (value.length() > 128) {
          throw GatewayException.invalid("回调归属字段无效");
        }
        result.merge(key.substring(4), value, (left, right) -> left.equals(right) ? left : "");
      }
    }
    return result;
  }

  private void fail(Map<String, Object> row, int attempt, String reason) {
    String state = attempt >= 15 || "conflict".equals(reason) ? reason : "pending";
    store.update(
        """
        UPDATE docusign_events SET state=?, next_attempt=?
        WHERE id=? AND state='pending' AND attempts=?
        """,
        state,
        after(Math.min(1800L, 2L << Math.min(14, attempt))),
        row.get("id"),
        attempt);
    if (!"pending".equals(state)) {
      log.error(
          "DocuSign event requires attention, eventId={} state={}", row.get("event_id"), state);
    }
  }

  private static Timestamp after(long seconds) {
    return Timestamp.from(Instant.now().plusSeconds(seconds));
  }
}
