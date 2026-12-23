package group.cyt.common.core.exception;

import group.cyt.common.core.util.JsonUtils;
import java.util.Map;

/**
 * 统一网关业务异常。
 *
 * 封装对外 HTTP 状态码、稳定错误类型、可重试标记以及可选错误码和明细，由全局异常处理器统一转换为标准错误体。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
public class GatewayException extends RuntimeException {
  /** 对应的 HTTP 状态码。 */
  public final int status;

  /** 稳定的网关错误类型标识，供业务调用方程序化判断。 */
  public final String type;

  /** 是否允许调用方在退避后安全重试。 */
  public final boolean retryable;

  /** 链路追踪标识，用于关联响应与日志。 */
  public String trace;

  /** 可选细分错误码，例如上游 HTTP 状态映射码。 */
  public String code;

  /** 可选结构化错误明细，禁止包含凭据或内部堆栈。 */
  public Object detail;

  /** 可选建议重试等待秒数，限流时映射为 Retry-After 响应头。 */
  public Integer retryAfter;

  /** 标记该 5xx 异常是否已在边界记录日志，避免同一请求重复输出错误日志。 */
  public boolean logged;

  /**
   * 构造网关异常。
   *
   * @param status HTTP 状态码
   * @param type 稳定错误类型标识
   * @param message 面向调用方的脱敏错误提示
   * @param retryable 是否允许重试
   */
  public GatewayException(int status, String type, String message, boolean retryable) {
    super(message);
    this.status = status;
    this.type = type;
    this.retryable = retryable;
  }

  /**
   * 附加结构化错误明细。
   *
   * @param detailObj 可序列化的脱敏错误明细
   * @return 当前异常实例
   */
  public GatewayException detail(Object detailObj) {
    this.detail = detailObj;
    return this;
  }

  /**
   * 附加细分错误码。
   *
   * @param errorCode 业务或上游细分错误码
   * @return 当前异常实例
   */
  public GatewayException code(String errorCode) {
    this.code = errorCode;
    return this;
  }

  /**
   * 组装符合网关统一契约的失败响应体。
   *
   * @return 包含 ok=false 与 error 对象的响应 Map
   */
  public Map<String, Object> payload() {
    Map<String, Object> errorBody =
        JsonUtils.obj("type", type, "message", getMessage(), "retryable", retryable);
    if (trace != null) {
      errorBody.put("trace_id", trace);
    }
    if (code != null) {
      errorBody.put("code", code);
    }
    if (detail != null) {
      errorBody.put("detail", detail);
    }
    if (retryAfter != null) {
      errorBody.put("retry_after", retryAfter);
    }
    return JsonUtils.obj("ok", false, "error", errorBody);
  }

  /**
   * 创建 422 参数校验失败异常。
   *
   * @param message 错误说明
   * @return 422 业务异常
   */
  public static GatewayException invalid(String message) {
    return new GatewayException(422, "invalid_params", message, false);
  }

  /**
   * 创建 403 权限不足异常。
   *
   * @param message 错误说明
   * @return 403 业务异常
   */
  public static GatewayException forbidden(String message) {
    return new GatewayException(403, "forbidden", message, false);
  }

  /**
   * 创建 401 身份未认证异常。
   *
   * @param message 错误说明
   * @return 401 业务异常
   */
  public static GatewayException unauth(String message) {
    return new GatewayException(401, "unauthenticated", message, false);
  }

  /**
   * 创建 404 资源不存在异常。
   *
   * @param message 错误说明
   * @return 404 业务异常
   */
  public static GatewayException missing(String message) {
    return new GatewayException(404, "not_found", message, false);
  }

  /**
   * 创建 503 服务或上游配置缺失异常。
   *
   * @param message 错误说明
   * @return 503 配置异常
   */
  public static GatewayException config(String message) {
    return new GatewayException(503, "not_configured", message, false);
  }
}
