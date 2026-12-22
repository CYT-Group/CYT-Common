package group.cyt.common.module.gateway.service;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.BinaryUpload;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.AdapterDispatcher;
import group.cyt.common.module.adapter.lingxing.CsAmazonRefund;
import group.cyt.common.module.adapter.portal.PortalDirectoryAdapter;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.grant.service.*;
import group.cyt.common.module.registry.model.OperationDefinition;
import group.cyt.common.module.registry.service.OperationRegistry;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/** All public, batch and admin-simulation routes use this pipeline. */
@Service
public class GatewayExecutor {
  private static final Set<String> VERIFIED_RMA_READERS = Set.of("tiktok.returns.list", "cs.rma.list");
  private final ExecutorService upstreamExecutor = Executors.newVirtualThreadPerTaskExecutor();
  private final OperationRegistry registry;
  private final AuthorizationService authorization;
  private final QuotaService quota;
  private final AdapterDispatcher adapters;
  private final GatewayStore store;
  private final CallLogService logs;
  private final TestWritePolicy writePolicy;

  public GatewayExecutor(
      OperationRegistry registry,
      AuthorizationService authorization,
      QuotaService quota,
      AdapterDispatcher adapters,
      GatewayStore store,
      CallLogService logs,
      TestWritePolicy writePolicy) {
    this.registry = registry;
    this.authorization = authorization;
    this.quota = quota;
    this.adapters = adapters;
    this.store = store;
    this.logs = logs;
    this.writePolicy = writePolicy;
  }

  public Map<String, Object> execute(
      String system,
      String key,
      Map<String, Object> params,
      String idempotencyKey,
      String traceId) {
    return execute(system, key, params, idempotencyKey, traceId, null, null);
  }

  public Map<String, Object> executeUpload(
      String system, Map<String, Object> params, BinaryUpload source, String traceId) {
    return execute(system, "nas.objects.upload", params, null, traceId, source, null);
  }

  public void executeShareDownload(
      String system, Map<String, Object> params, String traceId, HttpServletResponse output) {
    execute(system, "nas.shares.download", params, null, traceId, null, output);
  }

  public Object simulationReadiness(String key, boolean portalSnapshot) {
    var operation = registry.get(key);
    boolean mock = adapters.mock(operation);
    var blockers = new LinkedHashMap<String, String>();
    var snapshotCallers = new ArrayList<String>();
    var snapshotParams = Map.<String, Object>of("snapshot", Map.of());
    boolean directoryList = PortalDirectoryAdapter.usesSnapshot(operation, snapshotParams);
    if (!operation.rawBinary() && (!mock || directoryList)) {
      for (var row : store.rows("SELECT key FROM gateway_system WHERE enabled=true ORDER BY id")) {
        String system = JsonUtils.str(row, "key");
        if (!authorization.allowed(system, operation)) continue;
        boolean snapshot = directoryList
            && (portalSnapshot || PortalDirectoryAdapter.financeDirectory(system, operation.key()));
        if (mock && !snapshot) continue;
        if (snapshot) snapshotCallers.add(system);
        try {
          adapters.checkSimulationConfiguration(operation, snapshot ? snapshotParams : Map.of(), system);
        } catch (GatewayException error) {
          if (!error.type.equals("not_configured")) throw error;
          blockers.put(system, error.getMessage());
        }
      }
    }
    return JsonUtils.obj("mock", mock, "blockers", blockers, "snapshot_callers", snapshotCallers);
  }

  private Map<String, Object> execute(
      String system,
      String key,
      Map<String, Object> params,
      String idempotencyKey,
      String traceId,
      BinaryUpload source, HttpServletResponse download) {
    String trace =
        traceId == null || traceId.isBlank()
            ? UUID.randomUUID().toString().replace("-", "")
            : traceId;
    if (trace.length() > 40 || !trace.matches("[A-Za-z0-9_.-]+"))
      throw GatewayException.invalid("X-Trace-Id 无效");
    if (idempotencyKey != null && idempotencyKey.length() > 128)
      throw GatewayException.invalid("幂等键过长");
    long start = System.nanoTime();
    String platform = "unknown";
    boolean mock = false;
    Long claim = null;
    Object data = null;
    try {
      var op = registry.get(key);
      key = op.key();
      platform = op.platform();
      if (VERIFIED_RMA_READERS.contains(key) && AuthenticationService.usesDevIdentity())
        throw GatewayException.unauth("读取售后数据需要 API Key 或服务账号身份令牌");
      if (key.startsWith("wecom.wedoc.") && AuthenticationService.authenticatedApiKeyId().isBlank())
        throw GatewayException.forbidden("企微文档需要服务端 API Key");
      if (key.equals("wecom.wedoc.read_content") && idempotencyKey != null)
        throw GatewayException.invalid("正文读取不接受幂等键");
      if (platform.equals("tencentdocs")) {
        if (!system.equals("cyt_cloud_tencent_prod") || AuthenticationService.authenticatedApiKeyId().isBlank())
          throw GatewayException.forbidden("需要畅韵云正式服务的专用凭据");
        if (idempotencyKey != null) throw GatewayException.invalid("令牌操作不接受幂等键");
        if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
            instanceof org.springframework.web.context.request.ServletRequestAttributes attrs && attrs.getResponse() != null)
          attrs.getResponse().setHeader("Cache-Control", "no-store");
      }
      if (PortalDirectoryAdapter.financeDirectory(system, key)) {
        if (params == null || params.isEmpty()) params = Map.of("snapshot", Map.of());
        if (!PortalDirectoryAdapter.usesSnapshot(op, params))
          throw GatewayException.forbidden("财务通讯录仅允许读取授权范围内的快照");
      }
      mock = adapters.mock(op, params);
      if (!mock && key.equals("docusign.envelopes.create")
          && (params == null || JsonUtils.str(params, "business_type").isBlank()
              || JsonUtils.str(params, "business_id").isBlank() || JsonUtils.str(params, "request_id").isBlank()))
        throw GatewayException.invalid("发签需要 business_type、business_id 和 request_id");
      if ((!mock && key.equals("docusign.envelopes.create"))
          || (op.tags() != null && op.tags().contains("idempotency_required"))) {
        String requestId = JsonUtils.str(params == null ? Map.of() : params, "request_id");
        if (idempotencyKey == null || idempotencyKey.isBlank()) idempotencyKey = requestId;
        if (idempotencyKey.isBlank() || idempotencyKey.length() > 128)
          throw GatewayException.invalid("此写操作需要 request_id 或 Idempotency-Key，重试必须使用相同值");
        if (!requestId.isBlank() && !requestId.equals(idempotencyKey))
          throw GatewayException.invalid("request_id 与 Idempotency-Key 必须一致");
      }
      var enabled = store.one("SELECT enabled FROM gateway_system WHERE key=?", system);
      if (enabled == null || !JsonUtils.bool(enabled.get("enabled")))
        throw GatewayException.forbidden("系统未注册或已停用");
      boolean directory = NasDirectoryGrant.caller(system);
      var validated = directory ? registry.validate(op, params) : null;
      String effectiveQuota = directory
          ? authorization.checkDirectory(system, op, validated, AuthenticationService.authenticatedApiKeyId())
          : authorization.check(system, op);
      quota.consume(system + ":" + key, effectiveQuota);
      consumePlatformQuota(platform);
      if (!directory) validated = registry.validate(op, params);
      // 兼容入口也必须通过 OA 精确授权，并共享该操作配额。
      if (PortalDirectoryAdapter.requestsOrganization(op, validated)) {
        var organization = registry.get(PortalDirectoryAdapter.ORGANIZATION);
        String organizationQuota = authorization.check(system, organization);
        quota.consume(system + ":" + organization.key(), organizationQuota);
        consumePlatformQuota(organization.platform());
      }
      boolean amazon = CsAmazonRefund.OP.equals(key);
      String amazonApproval = null;
      if (amazon) {
        CsAmazonRefund.requireExecution(writePolicy, system, mock, validated, idempotencyKey);
        amazonApproval = idempotencyKey;
        // One upstream attempt per original order, even if a second approval has a different ID.
        idempotencyKey = "cs-amazon-order:" + JsonUtils.str(validated, "amazonOrderId");
      }
      boolean csOrderWriteback = amazon || writePolicy.authorizeCsLiveRefund(
              system, key, JsonUtils.str(validated, "store").trim(),
              AuthenticationService.authenticatedApiKeyId())
          || switch (key) {
        case TestWritePolicy.WINIT_QUOTE_DRAFT -> writePolicy.authorizeCsWinitDraft(
            system, AuthenticationService.authenticatedApiKeyId(), mock, idempotencyKey, validated);
        case TestWritePolicy.WINIT_RETURN_CREATE -> writePolicy.authorizeCsWinitCreate(
            system, AuthenticationService.authenticatedApiKeyId(), mock, idempotencyKey, validated);
        case "shopify.orders.update", "shopify.orders.release_hold" -> writePolicy.authorizeCsOrderUpdate(
                  system, JsonUtils.str(validated, "store").trim(),
                  AuthenticationService.authenticatedApiKeyId());
        case "shopify.orders.cancel" -> writePolicy.authorizeCsOrderCancel(
                  system, JsonUtils.str(validated, "store").trim(),
                  AuthenticationService.authenticatedApiKeyId());
        case "shopify.draft_orders.create", "shopify.draft_orders.update_items",
             "shopify.draft_orders.invoice", "shopify.draft_orders.complete", "shopify.draft_orders.delete" ->
            writePolicy.authorizeCsDraftOrder(system, JsonUtils.str(validated, "store"),
                  AuthenticationService.authenticatedApiKeyId());
        default -> false;
      };
      if (TestWritePolicy.SHOPIFY_REFUND_CREATE.equals(key)) {
        if ("original".equals(validated.get("refund_target"))) validated.remove("refund_target");
        if ("store_credit".equals(validated.get("refund_target")) && !csOrderWriteback)
          throw GatewayException.forbidden("订单店铺余额退款需要 CS 正式退款专用调用密钥");
      }
      if (op.rawBinary() && source == null)
        throw GatewayException.invalid("此操作只支持 PUT 原始文件流，不能通过 JSON、批量或管理 JSON 调试调用");
      if (op.binaryResponse() && download == null)
        throw GatewayException.invalid("群晖原件下载须通过专用 HTTP 入口调用");
      if (source != null) source.prepare();
      String hash = JsonUtils.sha(JsonUtils.write(JsonUtils.sorted(validated)));
      if (amazon) hash = JsonUtils.sha(amazonApproval + ":" + hash);
      if (platform.equals("docusign") || (op.tags() != null && op.tags().contains("business")))
        hash = JsonUtils.sha(hash + ":" + mock + ":" + adapters.environment());
      if ((amazon || op.idempotent()) && idempotencyKey != null && !idempotencyKey.isBlank()) {
        try {
          claim =
              store.insert(
                  "gateway_idempotency",
                  JsonUtils.obj(
                      "system",
                      system,
                      "key",
                      idempotencyKey,
                      "operation",
                      key,
                      "response_json",
                      "{}",
                      "params_hash",
                      hash,
                      "state",
                      "pending"));
        } catch (DuplicateKeyException e) {
          var old =
              store.one(
                  "SELECT * FROM gateway_idempotency WHERE system=? AND key=?",
                  system,
                  idempotencyKey);
          if (old == null) throw e;
          if (!key.equals(old.get("operation")) || !hash.equals(old.get("params_hash")))
            throw new GatewayException(409, "idempotency_conflict", "同一幂等键对应了不同操作或参数", false);
          if (!JsonUtils.str(old, "state").equals("complete"))
            throw new GatewayException(
                409, "idempotency_in_progress", "幂等请求正在执行或结果待确认，请先查询原调用结果", false);
          data = JsonUtils.parse(JsonUtils.str(old, "response_json"));
          logs.record(
              trace,
              system,
              key,
              platform,
              elapsed(start),
              validated,
              JsonUtils.obj("replayed", true),
              mock,
              idempotencyKey,
              null);
          return JsonUtils.obj(
              "ok",
              true,
              "data",
              data,
              "meta",
              JsonUtils.obj(
                  "trace_id",
                  trace,
                  "latency_ms",
                  elapsed(start),
                  "platform",
                  platform,
                  "mock",
                  mock,
                  "idempotent_replay",
                  true));
        }
      }
      int attempts = Math.max(1, Math.min(5, op.retryMax()));
      // Retrying a write after a timeout can duplicate upstream effects. Only read operations retry
      // automatically.
      if (!op.readOnly()) attempts = 1;
      for (int attempt = 0; attempt < attempts; attempt++) {
        try {
          if (download == null) {
            data = invokeWithTimeout(op, validated, system, source, csOrderWriteback);
          } else {
            download.setHeader("X-Trace-Id", trace);
            data = adapters.downloadShare(op, validated, system, download);
          }
          break;
        } catch (GatewayException e) {
          if (!e.retryable || attempt == attempts - 1) throw e;
          try {
            Thread.sleep(300L * (1L << attempt));
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new GatewayException(503, "interrupted", "请求已中断", true);
          }
        }
      }
      if (claim != null)
        store.update(
            "UPDATE gateway_idempotency SET response_json=?,state='complete' WHERE id=?",
            JsonUtils.write(data),
            claim);
      logs.record(
          trace,
          system,
          key,
          platform,
          elapsed(start),
          validated,
          data,
          mock,
          idempotencyKey,
          null);
      return JsonUtils.obj(
          "ok",
          true,
          "data",
          data,
          "meta",
          JsonUtils.obj(
              "trace_id",
              trace,
              "latency_ms",
              elapsed(start),
              "platform",
              platform,
              "quota",
              effectiveQuota,
              "mock",
              mock,
              "model",
              null,
              "cost_usd",
              null));
    } catch (GatewayException error) {
      error.trace = trace;
      if (claim != null) markFailed(claim);
      logs.record(
          trace, system, key, platform, elapsed(start), params, null, mock, idempotencyKey, error);
      throw error;
    } catch (RuntimeException error) {
      if (claim != null) markFailed(claim);
      var ex = new GatewayException(500, "internal_error", "网关执行失败", false);
      ex.trace = trace;
      logs.record(
          trace, system, key, platform, elapsed(start), params, null, mock, idempotencyKey, ex);
      throw ex;
    }
  }

  private void consumePlatformQuota(String platform) {
    for (var p : registry.contract().path("platforms"))
      if (p.path("platform").asText().equals(platform) && !p.path("platform_quota").isNull())
        quota.consume("platform:" + platform, p.path("platform_quota").asText());
  }

  private Object invokeWithTimeout(
      OperationDefinition op, Map<String, Object> params, String system, BinaryUpload source,
      boolean csOrderWriteback) {
    double timeout = source == null ? op.timeoutSeconds() : source.timeoutSeconds();
    if (source == null && adapters.usesWecomMemberSearchSnapshot(op, system))
      timeout = Math.min(8, timeout);
    Future<Object> future =
        upstreamExecutor.submit(
            () -> {
              if (source != null) return adapters.upload(op, params, system, source);
              if (csOrderWriteback) return adapters.invokeCsOrderWriteback(op, params, system);
              return adapters.invoke(op, params, system);
            });
    try {
      return future.get(Math.max(1, (long) (timeout * 1000)), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      if (source != null) source.cancel();
      throw new GatewayException(504, "upstream_timeout", "操作执行超时", source == null);
    } catch (InterruptedException e) {
      future.cancel(true);
      if (source != null) source.cancel();
      Thread.currentThread().interrupt();
      throw new GatewayException(503, "interrupted", "请求已中断", source == null);
    } catch (ExecutionException e) {
      if (source != null) source.cancel();
      if (e.getCause() instanceof GatewayException gateway) throw gateway;
      if (e.getCause() instanceof RuntimeException runtime) throw runtime;
      throw new GatewayException(502, "upstream_error", "上游执行失败", false);
    }
  }

  @PreDestroy
  public void close() {
    upstreamExecutor.shutdownNow();
  }

  private void markFailed(long id) {
    try {
      store.update(
          "UPDATE gateway_idempotency SET state='uncertain' WHERE id=? AND state='pending'", id);
    } catch (Exception ignored) {
      /* pending also blocks a duplicate side effect */
    }
  }

  public Object batch(String system, List<Map<String, Object>> calls, boolean stopOnError) {
    if (calls == null || calls.isEmpty() || calls.size() > 100)
      throw GatewayException.invalid("批量调用必须包含 1–100 项");
    String batchId = JsonUtils.random(24);
    List<Map<String, Object>> results = new ArrayList<>();
    int succeeded = 0;
    for (var item : calls) {
      String key = JsonUtils.str(item, "operation");
      try {
        var r =
            execute(
                system,
                key,
                JsonUtils.map(item.get("params")),
                JsonUtils.str(item, "idempotency_key"),
                null);
        r.put("operation", key);
        results.add(r);
        succeeded++;
      } catch (GatewayException e) {
        var r = e.payload();
        r.put("operation", key);
        results.add(r);
        if (stopOnError) break;
      }
    }
    return JsonUtils.obj(
        "ok",
        true,
        "data",
        JsonUtils.obj(
            "batch_id",
            batchId,
            "total",
            calls.size(),
            "succeeded",
            succeeded,
            "failed",
            results.size() - succeeded,
            "results",
            results),
        "meta",
        JsonUtils.obj("trace_id", batchId, "batch", true));
  }

  private static long elapsed(long start) {
    return Duration.ofNanos(System.nanoTime() - start).toMillis();
  }
}
