package group.cyt.common.module.gateway.service;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.BinaryUpload;
import group.cyt.common.core.persistence.GatewayCache;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.AdapterDispatcher;
import group.cyt.common.module.adapter.lingxing.CsAmazonRefund;
import group.cyt.common.module.adapter.portal.PortalDirectoryAdapter;
import group.cyt.common.module.adapter.support.TestWritePolicy;
import group.cyt.common.module.auth.service.AuthenticationService;
import group.cyt.common.module.grant.service.AuthorizationService;
import group.cyt.common.module.grant.service.NasDirectoryGrant;
import group.cyt.common.module.grant.service.QuotaService;
import group.cyt.common.module.registry.model.OperationDefinition;
import group.cyt.common.module.registry.service.OperationRegistry;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 统一网关调用执行管道。
 *
 * 所有公开接口调用、批量调用与后台管理模拟调用均经过同一条鉴权、配额、参数校验、幂等占位、限时外呼及调用日志流水线。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@Service
public class GatewayExecutor {
  private static final Logger log = LoggerFactory.getLogger(GatewayExecutor.class);
  private static final Set<String> VERIFIED_RMA_READERS =
      Set.of("tiktok.returns.list", "cs.rma.list");

  private record AuthorizationResult(String effectiveQuota, Map<String, Object> validated) {}

  private record IdempotencyClaim(Long id, Map<String, Object> replayResponse) {}

  private final ExecutorService upstreamExecutor = Executors.newVirtualThreadPerTaskExecutor();
  private final OperationRegistry registry;
  private final AuthorizationService authorization;
  private final QuotaService quota;
  private final AdapterDispatcher adapters;
  private final GatewayStore store;
  private final CallLogService logs;
  private final TestWritePolicy writePolicy;
  private final GatewayCache cache;

  /**
   * 构造执行管道（关闭本地配置缓存，供独立单元测试使用）。
   *
   * @param registry 操作目录注册表
   * @param authorization 授权校验服务
   * @param quota 配额限流服务
   * @param adapters 平台适配器分发器
   * @param store JDBC 持久化仓库
   * @param logs 调用日志服务
   * @param writePolicy 写操作回写策略
   */
  public GatewayExecutor(
      OperationRegistry registry,
      AuthorizationService authorization,
      QuotaService quota,
      AdapterDispatcher adapters,
      GatewayStore store,
      CallLogService logs,
      TestWritePolicy writePolicy) {
    this(
        registry,
        authorization,
        quota,
        adapters,
        store,
        logs,
        writePolicy,
        GatewayCache.disabled());
  }

  /**
   * Spring 注入构造函数，启用共享短期配置缓存。
   *
   * @param registry 操作目录注册表
   * @param authorization 授权校验服务
   * @param quota 配额限流服务
   * @param adapters 平台适配器分发器
   * @param store JDBC 持久化仓库
   * @param logs 调用日志服务
   * @param writePolicy 写操作回写策略
   * @param cache 网关短期配置缓存
   */
  @Autowired
  public GatewayExecutor(
      OperationRegistry registry,
      AuthorizationService authorization,
      QuotaService quota,
      AdapterDispatcher adapters,
      GatewayStore store,
      CallLogService logs,
      TestWritePolicy writePolicy,
      GatewayCache cache) {
    this.registry = registry;
    this.authorization = authorization;
    this.quota = quota;
    this.adapters = adapters;
    this.store = store;
    this.logs = logs;
    this.writePolicy = writePolicy;
    this.cache = cache == null ? GatewayCache.disabled() : cache;
  }

  /**
   * 执行常规 JSON 网关操作。
   *
   * @param system 已认证的调用方系统标识
   * @param key 操作标识或兼容别名
   * @param params 调用参数
   * @param idempotencyKey 可选幂等键
   * @param traceId 可选链路标识，为空时自动生成
   * @return 符合 ok/data/meta 契约的响应 Map
   */
  public Map<String, Object> execute(
      String system,
      String key,
      Map<String, Object> params,
      String idempotencyKey,
      String traceId) {
    return execute(system, key, params, idempotencyKey, traceId, null, null);
  }

  /**
   * 执行群晖 NAS 原始二进制流上传操作。
   *
   * @param system 已认证的调用方系统标识
   * @param params 上传查询参数
   * @param source 一次性二进制输入源
   * @param traceId 可选链路标识
   * @return 上传结果响应 Map
   */
  public Map<String, Object> executeUpload(
      String system, Map<String, Object> params, BinaryUpload source, String traceId) {
    return execute(system, "nas.objects.upload", params, null, traceId, source, null);
  }

  /**
   * 执行群晖分享原件流式下载，直接写入 HTTP 响应流。
   *
   * @param system 已认证的调用方系统标识
   * @param params 下载参数
   * @param traceId 可选链路标识
   * @param output HTTP 响应对象
   */
  public void executeShareDownload(
      String system, Map<String, Object> params, String traceId, HttpServletResponse output) {
    execute(system, "nas.shares.download", params, null, traceId, null, output);
  }

  /**
   * 检查指定操作在管理后台调试台中的可用性与各调用方配置阻塞项。
   *
   * @param key 操作标识
   * @param portalSnapshot 是否按门户快照模式检查通讯录
   * @return 模拟状态、阻塞原因及快照调用方清单
   */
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
        if (!authorization.allowed(system, operation)) {
          continue;
        }
        boolean snapshot =
            directoryList
                && (portalSnapshot || PortalDirectoryAdapter.financeDirectory(system, operation.key()));
        if (mock && !snapshot) {
          continue;
        }
        if (snapshot) {
          snapshotCallers.add(system);
        }
        try {
          adapters.checkSimulationConfiguration(
              operation, snapshot ? snapshotParams : Map.of(), system);
        } catch (GatewayException error) {
          if (!"not_configured".equals(error.type)) {
            throw error;
          }
          blockers.put(system, error.getMessage());
        }
      }
    }
    return JsonUtils.obj("mock", mock, "blockers", blockers, "snapshot_callers", snapshotCallers);
  }

  /**
   * 顺序执行批量调用，单批限制 1–100 项，每项复用单次调用完整管道。
   *
   * @param system 已认证的调用方系统标识
   * @param calls 批量调用项列表
   * @param stopOnError 遇错是否立即中止后续项
   * @return 包含 batch_id、成功/失败统计及逐项结果的响应对象
   */
  public Object batch(String system, List<Map<String, Object>> calls, boolean stopOnError) {
    if (calls == null || calls.isEmpty() || calls.size() > 100) {
      throw GatewayException.invalid("批量调用必须包含 1–100 项");
    }
    String batchId = JsonUtils.random(24);
    List<Map<String, Object>> results = new ArrayList<>();
    int succeeded = 0;
    for (var item : calls) {
      String operationKey = JsonUtils.str(item, "operation");
      try {
        var response =
            execute(
                system,
                operationKey,
                JsonUtils.map(item.get("params")),
                JsonUtils.str(item, "idempotency_key"),
                null);
        response.put("operation", operationKey);
        results.add(response);
        succeeded++;
      } catch (GatewayException error) {
        var failure = error.payload();
        failure.put("operation", operationKey);
        results.add(failure);
        if (stopOnError) {
          break;
        }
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

  /**
   * 优雅关闭上游执行器，等待在途调用最多 6 秒后再强制中断，避免 Cloud Run 切流停机引发 503。
   */
  @PreDestroy
  public void close() {
    upstreamExecutor.shutdown();
    try {
      if (!upstreamExecutor.awaitTermination(6, TimeUnit.SECONDS)) {
        upstreamExecutor.shutdownNow();
      }
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      upstreamExecutor.shutdownNow();
    }
  }

  private Map<String, Object> execute(
      String system,
      String key,
      Map<String, Object> params,
      String idempotencyKey,
      String traceId,
      BinaryUpload source,
      HttpServletResponse download) {
    String trace = resolveTraceId(traceId);
    if (idempotencyKey != null && idempotencyKey.length() > 128) {
      throw GatewayException.invalid("幂等键过长");
    }
    long startNanos = System.nanoTime();
    String currentKey = key;
    String platform = "unknown";
    boolean mock = false;
    Long claimId = null;
    Map<String, Object> effectiveParams = params;
    String effectiveIdempotencyKey = idempotencyKey;
    try {
      OperationDefinition operation = registry.get(currentKey);
      currentKey = operation.key();
      platform = operation.platform();
      effectiveParams =
          enforceEntryPolicies(
              system, currentKey, platform, effectiveParams, effectiveIdempotencyKey, operation);
      mock = adapters.mock(operation, effectiveParams);
      effectiveIdempotencyKey =
          resolveRequiredIdempotencyKey(operation, mock, effectiveParams, effectiveIdempotencyKey);
      verifySystemEnabled(system);
      AuthorizationResult authResult =
          authorizeAndValidate(system, operation, effectiveParams);
      Map<String, Object> validated = authResult.validated();

      boolean amazonRefund = CsAmazonRefund.OP.equals(currentKey);
      String amazonApproval = null;
      if (amazonRefund) {
        CsAmazonRefund.requireExecution(
            writePolicy, system, mock, validated, effectiveIdempotencyKey);
        amazonApproval = effectiveIdempotencyKey;
        // 每笔原始亚马逊订单仅允许发起一次上游退款，避免不同审批单号重复退款。
        effectiveIdempotencyKey = "cs-amazon-order:" + JsonUtils.str(validated, "amazonOrderId");
      }
      boolean csOrderWriteback =
          authorizeCsOrderWriteback(
              system,
              currentKey,
              mock,
              effectiveIdempotencyKey,
              validated,
              amazonRefund);
      enforceBinaryAndRefundRules(operation, currentKey, validated, csOrderWriteback, source, download);

      if ((amazonRefund || operation.idempotent())
          && effectiveIdempotencyKey != null
          && !effectiveIdempotencyKey.isBlank()) {
        String paramsHash =
            computeParamsHash(
                platform, operation, mock, amazonRefund, amazonApproval, validated);
        IdempotencyClaim claim =
            claimIdempotency(
                system,
                currentKey,
                platform,
                effectiveIdempotencyKey,
                paramsHash,
                trace,
                startNanos,
                validated,
                mock,
                csOrderWriteback);
        if (claim.replayResponse() != null) {
          return claim.replayResponse();
        }
        claimId = claim.id();
      }

      Object data =
          executeWithRetry(
              operation, validated, system, trace, source, download, csOrderWriteback);
      if (claimId != null) {
        store.update(
            "UPDATE gateway_idempotency SET response_json=?,state='complete' WHERE id=?",
            JsonUtils.write(data),
            claimId);
      }
      long latencyMs = elapsed(startNanos);
      logs.record(
          trace,
          system,
          currentKey,
          platform,
          latencyMs,
          validated,
          data,
          mock,
          effectiveIdempotencyKey,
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
              elapsed(startNanos),
              "platform",
              platform,
              "quota",
              authResult.effectiveQuota(),
              "mock",
              mock,
              "model",
              null,
              "cost_usd",
              null));
    } catch (GatewayException error) {
      error.trace = trace;
      if (claimId != null) {
        markFailed(claimId);
      }
      long latencyMs = elapsed(startNanos);
      if (error.status >= 500) {
        error.logged = true;
        log.error(
            "Gateway execution failed, traceId={} system={} operation={} platform={} status={} errorType={} code={} latencyMs={}",
            safeLogToken(trace),
            safeLogToken(system),
            safeLogToken(currentKey),
            safeLogToken(platform),
            error.status,
            safeLogToken(error.type),
            safeLogToken(error.code),
            latencyMs);
      }
      logs.record(
          trace,
          system,
          currentKey,
          platform,
          latencyMs,
          effectiveParams,
          null,
          mock,
          effectiveIdempotencyKey,
          error);
      throw error;
    } catch (RuntimeException error) {
      if (claimId != null) {
        markFailed(claimId);
      }
      long latencyMs = elapsed(startNanos);
      var gatewayError = new GatewayException(500, "internal_error", "网关执行失败", false);
      gatewayError.trace = trace;
      gatewayError.logged = true;
      log.error(
          "Unexpected gateway execution failure, traceId={} system={} operation={} platform={} exceptionType={} origin={} latencyMs={}",
          safeLogToken(trace),
          safeLogToken(system),
          safeLogToken(currentKey),
          safeLogToken(platform),
          error.getClass().getSimpleName(),
          originFrame(error),
          latencyMs);
      logs.record(
          trace,
          system,
          currentKey,
          platform,
          latencyMs,
          effectiveParams,
          null,
          mock,
          effectiveIdempotencyKey,
          gatewayError);
      throw gatewayError;
    }
  }

  private static String resolveTraceId(String traceId) {
    String trace =
        traceId == null || traceId.isBlank()
            ? UUID.randomUUID().toString().replace("-", "")
            : traceId;
    if (trace.length() > 40 || !trace.matches("[A-Za-z0-9_.-]+")) {
      throw GatewayException.invalid("X-Trace-Id 无效");
    }
    return trace;
  }

  private Map<String, Object> enforceEntryPolicies(
      String system,
      String key,
      String platform,
      Map<String, Object> params,
      String idempotencyKey,
      OperationDefinition operation) {
    if (VERIFIED_RMA_READERS.contains(key) && AuthenticationService.usesDevIdentity()) {
      throw GatewayException.unauth("读取售后数据需要 API Key 或服务账号身份令牌");
    }
    if (key.startsWith("wecom.wedoc.") && AuthenticationService.authenticatedApiKeyId().isBlank()) {
      throw GatewayException.forbidden("企微文档需要服务端 API Key");
    }
    if ("wecom.wedoc.read_content".equals(key) && idempotencyKey != null) {
      throw GatewayException.invalid("正文读取不接受幂等键");
    }
    if ("tencentdocs".equals(platform)) {
      if (!"cyt_cloud_tencent_prod".equals(system)
          || AuthenticationService.authenticatedApiKeyId().isBlank()) {
        throw GatewayException.forbidden("需要畅韵云正式服务的专用凭据");
      }
      if (idempotencyKey != null) {
        throw GatewayException.invalid("令牌操作不接受幂等键");
      }
      if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
          && attrs.getResponse() != null) {
        attrs.getResponse().setHeader("Cache-Control", "no-store");
      }
    }
    Map<String, Object> resolvedParams = params;
    if (PortalDirectoryAdapter.financeDirectory(system, key)) {
      if (resolvedParams == null || resolvedParams.isEmpty()) {
        resolvedParams = Map.of("snapshot", Map.of());
      }
      if (!PortalDirectoryAdapter.usesSnapshot(operation, resolvedParams)) {
        throw GatewayException.forbidden("财务通讯录仅允许读取授权范围内的快照");
      }
    }
    return resolvedParams;
  }

  private static String resolveRequiredIdempotencyKey(
      OperationDefinition operation,
      boolean mock,
      Map<String, Object> params,
      String idempotencyKey) {
    if (!mock
        && "docusign.envelopes.create".equals(operation.key())
        && (params == null
            || JsonUtils.str(params, "business_type").isBlank()
            || JsonUtils.str(params, "business_id").isBlank()
            || JsonUtils.str(params, "request_id").isBlank())) {
      throw GatewayException.invalid("发签需要 business_type、business_id 和 request_id");
    }
    boolean requiresIdempotency =
        (!mock && "docusign.envelopes.create".equals(operation.key()))
            || (operation.tags() != null && operation.tags().contains("idempotency_required"));
    if (!requiresIdempotency) {
      return idempotencyKey;
    }
    String requestId = JsonUtils.str(params == null ? Map.of() : params, "request_id");
    String resolved =
        idempotencyKey == null || idempotencyKey.isBlank() ? requestId : idempotencyKey;
    if (resolved.isBlank() || resolved.length() > 128) {
      throw GatewayException.invalid("此写操作需要 request_id 或 Idempotency-Key，重试必须使用相同值");
    }
    if (!requestId.isBlank() && !requestId.equals(resolved)) {
      throw GatewayException.invalid("request_id 与 Idempotency-Key 必须一致");
    }
    return resolved;
  }

  private void verifySystemEnabled(String system) {
    // 认证阶段已校验过同一系统启用状态时直接复用，否则走短期缓存，避免单请求重复查库。
    if (AuthenticationService.isVerifiedSystem(system)) {
      return;
    }
    Boolean active =
        cache.getSystemEnabled(
            system,
            () -> {
              var row = store.one("SELECT enabled FROM gateway_system WHERE key=?", system);
              return row != null && JsonUtils.bool(row.get("enabled"));
            });
    if (!Boolean.TRUE.equals(active)) {
      throw GatewayException.forbidden("系统未注册或已停用");
    }
  }

  private AuthorizationResult authorizeAndValidate(
      String system, OperationDefinition operation, Map<String, Object> params) {
    boolean directoryCaller = NasDirectoryGrant.caller(system);
    Map<String, Object> validated = directoryCaller ? registry.validate(operation, params) : null;
    String effectiveQuota =
        directoryCaller
            ? authorization.checkDirectory(
                system, operation, validated, AuthenticationService.authenticatedApiKeyId())
            : authorization.check(system, operation);
    quota.consume(system + ":" + operation.key(), effectiveQuota);
    consumePlatformQuota(operation.platform());
    if (!directoryCaller) {
      validated = registry.validate(operation, params);
    }
    // 兼容入口也必须通过 OA 精确授权，并共享该操作配额。
    if (PortalDirectoryAdapter.requestsOrganization(operation, validated)) {
      var organization = registry.get(PortalDirectoryAdapter.ORGANIZATION);
      String organizationQuota = authorization.check(system, organization);
      quota.consume(system + ":" + organization.key(), organizationQuota);
      consumePlatformQuota(organization.platform());
    }
    return new AuthorizationResult(effectiveQuota, validated);
  }

  private boolean authorizeCsOrderWriteback(
      String system,
      String key,
      boolean mock,
      String idempotencyKey,
      Map<String, Object> validated,
      boolean amazonRefund) {
    String apiKeyId = AuthenticationService.authenticatedApiKeyId();
    if (amazonRefund
        || writePolicy.authorizeCsLiveRefund(
            system, key, JsonUtils.str(validated, "store").trim(), apiKeyId)) {
      return true;
    }
    return switch (key) {
      case TestWritePolicy.WINIT_QUOTE_DRAFT ->
          writePolicy.authorizeCsWinitDraft(system, apiKeyId, mock, idempotencyKey, validated);
      case TestWritePolicy.WINIT_RETURN_CREATE ->
          writePolicy.authorizeCsWinitCreate(system, apiKeyId, mock, idempotencyKey, validated);
      case "shopify.orders.update", "shopify.orders.release_hold" ->
          writePolicy.authorizeCsOrderUpdate(
              system, JsonUtils.str(validated, "store").trim(), apiKeyId);
      case "shopify.orders.cancel" ->
          writePolicy.authorizeCsOrderCancel(
              system, JsonUtils.str(validated, "store").trim(), apiKeyId);
      case "shopify.draft_orders.create",
          "shopify.draft_orders.update_items",
          "shopify.draft_orders.invoice",
          "shopify.draft_orders.complete",
          "shopify.draft_orders.delete" ->
          writePolicy.authorizeCsDraftOrder(system, JsonUtils.str(validated, "store"), apiKeyId);
      default -> false;
    };
  }

  private static void enforceBinaryAndRefundRules(
      OperationDefinition operation,
      String key,
      Map<String, Object> validated,
      boolean csOrderWriteback,
      BinaryUpload source,
      HttpServletResponse download) {
    if (TestWritePolicy.SHOPIFY_REFUND_CREATE.equals(key)) {
      if ("original".equals(validated.get("refund_target"))) {
        validated.remove("refund_target");
      }
      if ("store_credit".equals(validated.get("refund_target")) && !csOrderWriteback) {
        throw GatewayException.forbidden("订单店铺余额退款需要 CS 正式退款专用调用密钥");
      }
    }
    if (operation.rawBinary() && source == null) {
      throw GatewayException.invalid("此操作只支持 PUT 原始文件流，不能通过 JSON、批量或管理 JSON 调试调用");
    }
    if (operation.binaryResponse() && download == null) {
      throw GatewayException.invalid("群晖原件下载须通过专用 HTTP 入口调用");
    }
    if (source != null) {
      source.prepare();
    }
  }

  private String computeParamsHash(
      String platform,
      OperationDefinition operation,
      boolean mock,
      boolean amazonRefund,
      String amazonApproval,
      Map<String, Object> validated) {
    String hash = JsonUtils.sha(JsonUtils.write(JsonUtils.sorted(validated)));
    if (amazonRefund) {
      hash = JsonUtils.sha(amazonApproval + ":" + hash);
    }
    if ("docusign".equals(platform)
        || (operation.tags() != null && operation.tags().contains("business"))) {
      hash = JsonUtils.sha(hash + ":" + mock + ":" + adapters.environment());
    }
    return hash;
  }

  private Map<String, Object> findClaim(String system, String idempotencyKey) {
    return store.one(
        "SELECT operation, params_hash, state, response_json FROM gateway_idempotency WHERE system=? AND key=?",
        system, idempotencyKey);
  }

  private IdempotencyClaim claimIdempotency(
      String system,
      String key,
      String platform,
      String idempotencyKey,
      String paramsHash,
      String trace,
      long startNanos,
      Map<String, Object> validated,
      boolean mock,
      boolean csOrderWriteback) {
    Map<String, Object> existing;
    var approval = csOrderWriteback && TestWritePolicy.WINIT_RETURN_CREATE.equals(key)
        ? TestWritePolicy.winitRetry(idempotencyKey) : null;
    if (approval != null) {
      String original = approval.group("original");
      String attempt = approval.group("attempt");
      // 同一审批始终共用一行。失败时保留最近已消费的核对编号，成功时由正式回执覆盖。
      // 条件更新一次完成抢占，避免并发重发，外呼不持有数据库锁。
      var claimed = store.one(
          """
          UPDATE gateway_idempotency SET state='pending', response_json=?
          WHERE system=? AND key=? AND operation=? AND params_hash=? AND state='uncertain'
            AND COALESCE(CAST(CAST(response_json AS jsonb)->>'retry_after' AS numeric), 0)
                < CAST(? AS numeric)
          RETURNING id
          """,
          JsonUtils.write(JsonUtils.obj("retry_after", attempt)), system, original, key, paramsHash, attempt);
      if (claimed != null) {
        return new IdempotencyClaim(((Number) claimed.get("id")).longValue(), null);
      }
      existing = findClaim(system, original);
      if (existing == null) {
        throw new GatewayException(409, "idempotency_conflict", "未找到原审批建单记录，请先核对", false);
      }
    } else {
      try {
        long id = store.insert("gateway_idempotency", JsonUtils.obj(
            "system", system, "key", idempotencyKey, "operation", key,
            "response_json", "{}", "params_hash", paramsHash, "state", "pending"));
        return new IdempotencyClaim(id, null);
      } catch (DuplicateKeyException duplicate) {
        existing = findClaim(system, idempotencyKey);
        if (existing == null) {
          throw duplicate;
        }
      }
    }
    if (!key.equals(existing.get("operation")) || !paramsHash.equals(existing.get("params_hash"))) {
      throw new GatewayException(409, "idempotency_conflict", "同一幂等键对应了不同操作或参数", false);
    }
    if (!"complete".equals(JsonUtils.str(existing, "state"))) {
      throw new GatewayException(
          409, "idempotency_in_progress", "幂等请求正在执行或结果待确认，请先查询原调用结果", false);
    }
    Object replayedData = JsonUtils.parse(JsonUtils.str(existing, "response_json"));
    logs.record(
        trace,
        system,
        key,
        platform,
        elapsed(startNanos),
        validated,
        JsonUtils.obj("replayed", true),
        mock,
        idempotencyKey,
        null);
    Map<String, Object> replayResponse =
        JsonUtils.obj(
            "ok",
            true,
            "data",
            replayedData,
            "meta",
            JsonUtils.obj(
                "trace_id",
                trace,
                "latency_ms",
                elapsed(startNanos),
                "platform",
                platform,
                "mock",
                mock,
                "idempotent_replay",
                true));
    return new IdempotencyClaim(null, replayResponse);
  }

  private Object executeWithRetry(
      OperationDefinition operation,
      Map<String, Object> validated,
      String system,
      String trace,
      BinaryUpload source,
      HttpServletResponse download,
      boolean csOrderWriteback) {
    // 写操作超时后自动重试可能造成上游重复副作用，因此只有只读操作允许自动退避重试。
    int attempts = operation.readOnly() ? Math.max(1, Math.min(5, operation.retryMax())) : 1;
    Object data = null;
    for (int attempt = 0; attempt < attempts; attempt++) {
      try {
        if (download == null) {
          data = invokeWithTimeout(operation, validated, system, source, csOrderWriteback);
        } else {
          download.setHeader("X-Trace-Id", trace);
          data = adapters.downloadShare(operation, validated, system, download);
        }
        break;
      } catch (GatewayException error) {
        if (!error.retryable || attempt == attempts - 1) {
          throw error;
        }
        try {
          Thread.sleep(300L * (1L << attempt));
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new GatewayException(503, "interrupted", "请求已中断", true);
        }
      }
    }
    return data;
  }

  private void consumePlatformQuota(String platform) {
    for (var spec : registry.contract().path("platforms")) {
      if (spec.path("platform").asText().equals(platform)
          && !spec.path("platform_quota").isNull()) {
        quota.consume("platform:" + platform, spec.path("platform_quota").asText());
      }
    }
  }

  private Object invokeWithTimeout(
      OperationDefinition operation,
      Map<String, Object> params,
      String system,
      BinaryUpload source,
      boolean csOrderWriteback) {
    double timeoutSeconds = source == null ? operation.timeoutSeconds() : source.timeoutSeconds();
    if (source == null && adapters.usesWecomMemberSearchSnapshot(operation, system)) {
      timeoutSeconds = Math.min(8.0, timeoutSeconds);
    }
    Future<Object> future =
        upstreamExecutor.submit(
            () -> {
              if (source != null) {
                return adapters.upload(operation, params, system, source);
              }
              if (csOrderWriteback) {
                return adapters.invokeCsOrderWriteback(operation, params, system);
              }
              return adapters.invoke(operation, params, system);
            });
    try {
      return future.get(Math.max(1L, (long) (timeoutSeconds * 1000.0)), TimeUnit.MILLISECONDS);
    } catch (TimeoutException error) {
      future.cancel(true);
      if (source != null) {
        source.cancel();
      }
      throw new GatewayException(504, "upstream_timeout", "操作执行超时", source == null);
    } catch (InterruptedException error) {
      future.cancel(true);
      if (source != null) {
        source.cancel();
      }
      Thread.currentThread().interrupt();
      throw new GatewayException(503, "interrupted", "请求已中断", source == null);
    } catch (ExecutionException error) {
      if (source != null) {
        source.cancel();
      }
      if (error.getCause() instanceof GatewayException gatewayError) {
        throw gatewayError;
      }
      if (error.getCause() instanceof RuntimeException runtimeError) {
        throw runtimeError;
      }
      throw new GatewayException(502, "upstream_error", "上游执行失败", false);
    }
  }

  private void markFailed(long id) {
    try {
      store.update(
          "UPDATE gateway_idempotency SET state='uncertain' WHERE id=? AND state='pending'", id);
    } catch (Exception error) {
      // 即使更新失败，原 pending 状态仍会阻止相同幂等键重复产生副作用。
      log.warn(
          "Failed to mark idempotency record uncertain, id={} type={}",
          id,
          error.getClass().getSimpleName());
    }
  }

  private static long elapsed(long startNanos) {
    return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
  }

  private static String safeLogToken(String value) {
    if (value == null || value.isBlank()) {
      return "-";
    }
    String cleaned = value.replaceAll("[\\r\\n\\t]+", " ").trim();
    return cleaned.length() > 128 ? cleaned.substring(0, 128) : cleaned;
  }

  private static String originFrame(Throwable error) {
    for (StackTraceElement frame : error.getStackTrace()) {
      if (frame.getClassName().startsWith("group.cyt.common.")) {
        return frame.getClassName() + "#" + frame.getMethodName() + ":" + frame.getLineNumber();
      }
    }
    StackTraceElement[] frames = error.getStackTrace();
    if (frames.length == 0) {
      return "-";
    }
    return frames[0].getClassName()
        + "#"
        + frames[0].getMethodName()
        + ":"
        + frames[0].getLineNumber();
  }
}
