package group.cyt.common.module.adapter.docusign;

import static group.cyt.common.core.util.JsonUtils.*;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.module.credential.service.CredentialService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.slf4j.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 发签归属和 Connect 事件共用相同的环境、账号和信封编号。 */
@Service
public class DocusignDelivery {
  private static final Logger log = LoggerFactory.getLogger(DocusignDelivery.class);
  private static final Set<String> STATES =
      Set.of("sent", "delivered", "completed", "declined", "voided");
  private static final List<String> ROUTE =
      List.of("system", "business_type", "business_id", "request_id");
  private final GatewayStore store;
  private final CredentialService credentials;
  private final DocusignPublisher publisher;

  public DocusignDelivery(
      GatewayStore store, CredentialService credentials, DocusignPublisher publisher) {
    this.store = store;
    this.credentials = credentials;
    this.publisher = publisher;
  }

  public String environment() {
    return switch (credentials.resolve("DOCUSIGN_ENV", "").trim().toLowerCase(Locale.ROOT)) {
      case "prod", "production" -> "prod";
      case "", "demo" -> "demo";
      default -> throw GatewayException.config("DocuSign 环境无效");
    };
  }

  public String account() {
    return credentials.required("DOCUSIGN_ACCOUNT_ID", "");
  }

  public long reserve(String env, String account, String system, Map<String, Object> params) {
    credentials.required("DOCUSIGN_HMAC_KEY", "");
    if (!publisher.enabled()) throw GatewayException.config("未配置 DocuSign 事件主题");
    String recipient = null;
    for (Object item : list(params.get("recipients"))) {
      var signer = map(item);
      if ("Influencer".equals(signer.get("role_name"))) {
        if (recipient != null) throw GatewayException.invalid("同一信封仅支持一名红人");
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
    } catch (DuplicateKeyException e) {
      throw new GatewayException(409, "duplicate_request", "请先核对原发签请求", false);
    }
  }

  public void bind(long id, String envelope, String status) {
    if (envelope.isBlank()
        || store.update(
                "UPDATE docusign_envelopes SET envelope_id=?, status=? WHERE id=? AND envelope_id IS NULL",
                envelope,
                status,
                id)
            != 1) throw new GatewayException(502, "envelope_unconfirmed", "信封归属待确认", false);
  }

  private Map<String, Object> owner(String env, String account, String envelope) {
    return store.one(
        "SELECT * FROM docusign_envelopes WHERE environment=? AND account_id=? AND envelope_id=?",
        env,
        account,
        envelope);
  }

  public boolean owns(String env, String account, String system, String envelope) {
    var row = owner(env, account, envelope);
    return row != null && system.equals(row.get("system"));
  }

  public Set<String> ownedIds(String env, String account, String system, List<Object> upstream) {
    if (upstream.isEmpty()) return Set.of();
    var args = new ArrayList<>(List.of(env, account, system));
    upstream.forEach(entry -> args.add(str(map(entry), "envelopeId")));
    String placeholders = String.join(",", Collections.nCopies(upstream.size(), "?"));
    var ids = new HashSet<String>();
    for (var row :
        store.rows(
            "SELECT envelope_id FROM docusign_envelopes WHERE environment=? AND account_id=? AND system=? AND envelope_id IN ("
                + placeholders
                + ")",
            args.toArray())) ids.add(str(row, "envelope_id"));
    return ids;
  }

  public String viewRecipient(String env, String account, String system, String envelope) {
    var row = owner(env, account, envelope);
    if (row == null || !system.equals(row.get("system")) || str(row, "view_recipient").isBlank())
      throw GatewayException.forbidden("信封没有登记可嵌入签署的红人");
    return str(row, "view_recipient");
  }

  public static List<Map<String, Object>> fields(String system, Map<String, Object> params) {
    return ROUTE.stream()
        .map(
            k ->
                obj(
                    "name",
                    "cyt_" + k,
                    "show",
                    "false",
                    "value",
                    k.equals("system") ? system : params.get(k)))
        .toList();
  }

  private static Map<String, Object> hints(Map<String, Object> data, Map<String, Object> summary) {
    Map<String, Object> result = new LinkedHashMap<>();
    for (var source : List.of(summary, data)) {
      for (var entry : list(at(source, "customFields.textCustomFields"))) {
        var field = map(entry);
        String key = str(field, "name");
        if (!key.startsWith("cyt_") || !ROUTE.contains(key.substring(4))) continue;
        String value = str(field, "value");
        if (value.length() > 128) throw GatewayException.invalid("回调归属字段无效");
        result.merge(key.substring(4), value, (a, b) -> a.equals(b) ? a : "");
      }
    }
    return result;
  }

  // 先用唯一约束持久化，再向 Connect 确认。重试时 generatedDateTime 可能变化。
  public String receive(Map<String, Object> payload, String trace) {
    var data = map(payload.get("data"));
    var summary = map(data.get("envelopeSummary"));
    String env = environment(), account = account();
    if (!account.equalsIgnoreCase(str(data, "accountId")))
      throw GatewayException.forbidden("DocuSign 回调账号不匹配");
    String event = str(payload, "event");
    if (!event.startsWith("envelope-") || !STATES.contains(event.substring(9))) return "ignored";
    String status = event.substring(9);
    String envelope = str(data, "envelopeId");
    if (!envelope.matches("[a-zA-Z0-9_-]{1,128}")
        || !envelope.equals(str(summary, "envelopeId", envelope)))
      throw GatewayException.invalid("无效信封编号");
    String changed = str(summary, "statusChangedDateTime");
    String occurred = changed.isBlank() ? str(payload, "generatedDateTime") : changed;
    String key = sha(write(List.of(env, account, envelope, status, changed)));
    try {
      store.insert(
          "docusign_events",
          obj(
              "event_id",
              key,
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
      return "accepted";
    } catch (DuplicateKeyException duplicate) {
      return "duplicate";
    }
  }

  @Scheduled(fixedDelayString = "${DOCUSIGN_DELIVERY_DELAY_MS:3000}")
  public void dispatch() {
    if (!publisher.enabled()) return;
    String env = environment(), account = account();
    for (var row :
        store.rows(
            """
        SELECT * FROM docusign_events WHERE environment=? AND account_id=?
        AND state='pending' AND next_attempt <= CURRENT_TIMESTAMP ORDER BY next_attempt,id LIMIT 25
        """,
            env,
            account)) {
      int attempt = integer(row.get("attempts"), 0) + 1;
      Object id = row.get("id");
      // 以尝试次数和租约抢占，进程退出后其他实例可以接管，网络调用不持有事务。
      if (store.update(
              """
          UPDATE docusign_events SET attempts=attempts+1,next_attempt=?
          WHERE id=? AND state='pending' AND attempts=? AND next_attempt <= CURRENT_TIMESTAMP
          """,
              after(90),
              id,
              attempt - 1)
          != 1) continue;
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
          for (String name : ROUTE) event.put(name, owner.get(name));
          for (String name :
              List.of(
                  "environment", "event_id", "trace_id", "envelope_id", "status", "occurred_at"))
            event.put(name, row.get(name));
          failure = "failed";
          String messageId = publisher.publish(event);
          store.atomic(
              () -> {
                if (store.update(
                        """
                UPDATE docusign_events SET state='published',published_at=CURRENT_TIMESTAMP,message_id=?
                WHERE id=? AND state='pending' AND attempts=?
                """,
                        messageId,
                        id,
                        attempt)
                    == 1) {
                  store.update(
                      """
                  UPDATE docusign_envelopes SET status=? WHERE id=?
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
        log.warn("DocuSign 事件 {} 投递异常 {}", row.get("event_id"), error.getClass().getSimpleName());
      }
      fail(row, attempt, failure);
    }
  }

  private void fail(Map<String, Object> row, int attempt, String reason) {
    String state = attempt >= 15 || reason.equals("conflict") ? reason : "pending";
    store.update(
        """
        UPDATE docusign_events SET state=?,next_attempt=? WHERE id=? AND state='pending' AND attempts=?
        """,
        state,
        after(Math.min(1800, 2L << Math.min(14, attempt))),
        row.get("id"),
        attempt);
    if (!state.equals("pending")) log.error("DocuSign 事件 {} 待处理 {}", row.get("event_id"), state);
  }

  private static Timestamp after(long seconds) {
    return Timestamp.from(Instant.now().plusSeconds(seconds));
  }
}
