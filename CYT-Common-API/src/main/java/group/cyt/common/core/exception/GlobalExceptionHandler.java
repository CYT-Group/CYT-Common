package group.cyt.common.core.exception;

import group.cyt.common.core.util.JsonUtils;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 全局 REST 异常处理器。
 *
 * 将网关异常、参数校验异常、数据约束异常及未知异常转换为统一 JSON 错误体，并确保所有 5xx 响应在边界恰好记录一次脱敏英文日志。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@RestControllerAdvice
public class GlobalExceptionHandler {
  private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

  /**
   * 处理已知网关业务异常，按需补充链路标识与 Retry-After 头。
   *
   * @param exception 网关业务异常
   * @return 统一错误响应
   */
  @ExceptionHandler(GatewayException.class)
  public ResponseEntity<?> gateway(GatewayException exception) {
    if (exception.trace == null) {
      exception.trace = UUID.randomUUID().toString().replace("-", "");
    }
    if (exception.status >= 500 && !exception.logged) {
      exception.logged = true;
      log.error(
          "Gateway HTTP 5xx response, traceId={} status={} errorType={} code={}",
          sanitizeLogToken(exception.trace),
          exception.status,
          sanitizeLogToken(exception.type),
          sanitizeLogToken(exception.code));
    }
    var response = ResponseEntity.status(exception.status).header("X-Trace-Id", exception.trace);
    if (exception.retryAfter != null) {
      response.header("Retry-After", exception.retryAfter.toString());
    }
    return response.body(exception.payload());
  }

  /**
   * 处理 Bean Validation 入参校验失败异常。
   *
   * @param exception 参数校验异常
   * @return 422 参数错误响应
   */
  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<?> validation(MethodArgumentNotValidException exception) {
    return gateway(
        GatewayException.invalid("请求参数无效")
            .detail(
                exception.getBindingResult().getFieldErrors().stream()
                    .map(
                        fieldError ->
                            JsonUtils.obj(
                                "field",
                                fieldError.getField(),
                                "message",
                                fieldError.getDefaultMessage()))
                    .toList()));
  }

  /**
   * 处理请求体不可读或非法参数异常。
   *
   * @param exception 请求解析或参数异常
   * @return 422 参数错误响应
   */
  @ExceptionHandler({HttpMessageNotReadableException.class, IllegalArgumentException.class})
  public ResponseEntity<?> invalid(Exception exception) {
    return gateway(GatewayException.invalid("请求格式或参数无效"));
  }

  /**
   * 处理数据库唯一性或完整性约束冲突异常。
   *
   * @param exception 数据完整性异常
   * @return 409 冲突响应
   */
  @ExceptionHandler(DataIntegrityViolationException.class)
  public ResponseEntity<?> conflict(DataIntegrityViolationException exception) {
    return gateway(new GatewayException(409, "conflict", "数据重复或不符合约束", false));
  }

  /**
   * 处理未匹配到路由或静态资源的请求异常。
   *
   * @param exception 路由或资源不存在异常
   * @return 404 不存在响应
   */
  @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
  public ResponseEntity<?> notFound(Exception exception) {
    return gateway(GatewayException.missing("接口或资源不存在"));
  }

  /**
   * 处理不支持的 HTTP 方法异常。
   *
   * @param exception 方法不支持异常
   * @return 405 方法不允许响应
   */
  @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
  public ResponseEntity<?> method(Exception exception) {
    return gateway(new GatewayException(405, "method_not_allowed", "HTTP 方法不支持", false));
  }

  /**
   * 处理请求参数类型不匹配或缺少必填查询参数异常。
   *
   * @param exception 参数绑定异常
   * @return 422 参数错误响应
   */
  @ExceptionHandler({
    MethodArgumentTypeMismatchException.class,
    MissingServletRequestParameterException.class
  })
  public ResponseEntity<?> parameter(Exception exception) {
    return gateway(GatewayException.invalid("请求参数类型无效或缺少必填参数"));
  }

  /**
   * 兜底处理未预期的服务端异常，禁止向调用方暴露内部堆栈或原始消息。
   *
   * @param exception 未知异常
   * @return 500 内部错误响应
   */
  @ExceptionHandler(Exception.class)
  public ResponseEntity<?> unexpected(Exception exception) {
    String traceId = UUID.randomUUID().toString().replace("-", "");
    log.error(
        "Unhandled request failure, traceId={} exceptionType={} origin={}",
        traceId,
        exception.getClass().getSimpleName(),
        originFrame(exception));
    var gatewayError = new GatewayException(500, "internal_error", "服务暂时无法完成请求", false);
    gatewayError.trace = traceId;
    gatewayError.logged = true;
    return gateway(gatewayError);
  }

  private static String sanitizeLogToken(String value) {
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
