package group.cyt.common.core.http;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.ObjectMapper;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import okhttp3.ConnectionPool;
import okhttp3.FormBody;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 统一上游 HTTP 客户端。
 *
 * 集中管理超时、连接池复用、响应体上限、禁止自动重定向以及脱敏故障日志，所有第三方与内部上游调用均经由此类发出。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@Component
public class UpstreamHttp {
  private static final Logger log = LoggerFactory.getLogger(UpstreamHttp.class);
  private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
  private static final int MAX_BYTES = 16 * 1024 * 1024;
  // 原始 MIME 含附件的两层 Base64；普通 JSON 上限不足以容纳真实 Gmail 邮件。
  private static final int GMAIL_RAW_MAX_BYTES = 96 * 1024 * 1024;
  private static final Set<String> METHODS_REQUIRING_BODY = Set.of("POST", "PUT", "PATCH");
  private static final ObjectMapper GMAIL_RAW_JSON = JsonUtils.MAPPER.copy();

  static {
    // 只放宽受信 Gmail 原文响应；业务请求和其他上游仍保留原解析限制。
    GMAIL_RAW_JSON
        .getFactory()
        .setStreamReadConstraints(
            StreamReadConstraints.builder().maxStringLength(GMAIL_RAW_MAX_BYTES).build());
  }

  /**
   * 上游 HTTP 原始响应封装。
   *
   * @param status HTTP 状态码
   * @param headers 大小写不敏感的响应头集合
   * @param body 响应体字节数组
   */
  public record ResponseData(int status, Map<String, String> headers, byte[] body) {}

  private final OkHttpClient client =
      new OkHttpClient.Builder()
          // 放大空闲连接池以适配多上游高并发访问，减少频繁 TLS 握手和 Cloud NAT 端口消耗。
          .connectionPool(new ConnectionPool(64, 5, TimeUnit.MINUTES))
          .connectTimeout(Duration.ofSeconds(10))
          .readTimeout(Duration.ofSeconds(30))
          .callTimeout(Duration.ofSeconds(40))
          .followRedirects(false)
          .followSslRedirects(false)
          .retryOnConnectionFailure(false)
          // 被取消的调用可能在连接池残留半开 HTTP/2 连接，定期 ping 以便 OkHttp 主动驱逐坏连接。
          .pingInterval(Duration.ofSeconds(15))
          .build();

  /**
   * 发送 JSON 请求并解析上游 JSON 响应。
   *
   * @param method HTTP 方法
   * @param url 目标完整地址
   * @param headers 请求头
   * @param body 可选请求体对象，非空时按 UTF-8 JSON 序列化
   * @param timeout 超时时间（秒，限制在 1–120 秒）
   * @return 解析后的 JSON 对象
   * @throws GatewayException 上游超时、连接失败、返回非 2xx 或 JSON 非法时抛出
   */
  public Object json(
      String method, String url, Map<String, String> headers, Object body, double timeout) {
    byte[] requestBytes =
        body == null ? null : JsonUtils.write(body).getBytes(StandardCharsets.UTF_8);
    byte[] responseBytes = raw(method, url, headers, requestBytes, timeout, null);
    if (isGmailRaw(method, HttpUrl.get(url))) {
      try {
        return GMAIL_RAW_JSON.readValue(responseBytes, Object.class);
      } catch (IOException error) {
        throw new GatewayException(502, "upstream_error", "Gmail 原始邮件响应 JSON 无效", false);
      }
    }
    return JsonUtils.parse(new String(responseBytes, StandardCharsets.UTF_8));
  }

  /**
   * 以默认 30 秒超时发送 JSON 请求并将响应转为 Map。
   *
   * @param method HTTP 方法
   * @param url 目标地址
   * @param headers 请求头
   * @param body 可选请求体对象
   * @return 响应 JSON 对象 Map
   */
  public Map<String, Object> object(
      String method, String url, Map<String, String> headers, Object body) {
    return JsonUtils.map(json(method, url, headers, body, 30));
  }

  /**
   * 发送表单 POST 请求并解析 JSON 响应。
   *
   * @param url 目标地址
   * @param values 表单键值
   * @param headers 请求头
   * @return 解析后的 JSON 对象
   */
  public Object form(String url, Map<String, String> values, Map<String, String> headers) {
    FormBody.Builder formBuilder = new FormBody.Builder();
    values.forEach(formBuilder::add);
    Request request =
        new Request.Builder()
            .url(url)
            .headers(Headers.of(headers))
            .post(formBuilder.build())
            .build();
    return execute(client, request, true);
  }

  /**
   * 发送原始字节请求并返回上游响应字节。
   *
   * @param method HTTP 方法
   * @param url 目标地址
   * @param headers 请求头
   * @param body 可选请求体字节
   * @param timeout 超时时间（秒）
   * @param pinned 可选固定的 DNS 解析地址列表，用于 SSRF 防护场景
   * @return 响应字节数组
   */
  public byte[] raw(
      String method,
      String url,
      Map<String, String> headers,
      byte[] body,
      double timeout,
      List<InetAddress> pinned) {
    return exchange(method, url, headers, body, timeout, pinned).body();
  }

  /**
   * 执行上游请求并在收到非 2xx 时原样返回，供调用方按错误体分类上游或代理故障。
   *
   * @param method HTTP 方法
   * @param url 目标地址
   * @param headers 请求头
   * @param body 可选请求体字节
   * @param timeout 超时时间（秒）
   * @return 原始响应状态、响应头和字节体
   */
  public ResponseData quietExchange(
      String method, String url, Map<String, String> headers, byte[] body, double timeout) {
    return quietExchange(method, url, headers, body, timeout, null);
  }

  /**
   * 通过可选代理执行上游请求，非 2xx 响应直接返回而不抛出异常。
   *
   * @param method HTTP 方法
   * @param url 目标地址
   * @param headers 请求头
   * @param body 可选请求体字节
   * @param timeout 超时时间（秒）
   * @param proxy 可选网络代理
   * @return 原始响应状态、响应头和字节体
   * @throws GatewayException 网络超时返回 504，连接异常返回 502
   */
  public ResponseData quietExchange(
      String method,
      String url,
      Map<String, String> headers,
      byte[] body,
      double timeout,
      Proxy proxy) {
    var clientBuilder = client.newBuilder().callTimeout(boundedCallTimeout(timeout));
    if (proxy != null) {
      clientBuilder.proxy(proxy);
    }
    RequestBody requestBody =
        buildRequestBody(method, body, headers.getOrDefault("Content-Type", JSON.toString()));
    Request request =
        new Request.Builder()
            .url(url)
            .headers(Headers.of(headers))
            .method(method, requestBody)
            .build();
    try (Response response = clientBuilder.build().newCall(request).execute()) {
      Map<String, String> responseHeaders = collectHeaders(response);
      byte[] bytes =
          response.body() == null
              ? new byte[0]
              : response.body().byteStream().readNBytes(MAX_BYTES + 1);
      return new ResponseData(response.code(), responseHeaders, bytes);
    } catch (InterruptedIOException error) {
      logFailure(method, request.url(), 504, error);
      throw new GatewayException(504, "upstream_timeout", "上游调用超时", true);
    } catch (IOException error) {
      logFailure(method, request.url(), 502, error);
      throw new GatewayException(502, "upstream_error", "上游连接失败", true);
    }
  }

  /**
   * 打开表单流式响应而不把文件内容整块缓存在内存中；调用方负责关闭返回的 Response。
   *
   * @param url 目标地址
   * @param headers 请求头，需包含 Content-Type
   * @param form 表单原始字节
   * @param timeout 超时时间（秒）
   * @return 未关闭的 OkHttp 响应对象
   * @throws GatewayException 网络超时返回 504，连接失败返回 502
   */
  public Response openForm(String url, Map<String, String> headers, byte[] form, double timeout) {
    Request request =
        new Request.Builder()
            .url(url)
            .headers(Headers.of(headers))
            .post(RequestBody.create(form, MediaType.get(headers.get("Content-Type"))))
            .build();
    OkHttpClient upstream = client.newBuilder().callTimeout(boundedCallTimeout(timeout)).build();
    try {
      return upstream.newCall(request).execute();
    } catch (InterruptedIOException error) {
      logFailure("POST", request.url(), 504, error);
      throw new GatewayException(504, "upstream_timeout", "上游调用超时", true);
    } catch (IOException error) {
      logFailure("POST", request.url(), 502, error);
      throw new GatewayException(502, "upstream_error", "上游连接失败", true);
    }
  }

  /**
   * 执行上游 HTTP 请求，非 2xx 时按统一策略映射为网关异常。
   *
   * @param method HTTP 方法
   * @param url 目标地址
   * @param headers 请求头
   * @param body 可选请求体字节
   * @param timeout 超时时间（秒）
   * @param pinned 可选固定的 DNS 解析地址列表
   * @return 成功响应数据
   */
  public ResponseData exchange(
      String method,
      String url,
      Map<String, String> headers,
      byte[] body,
      double timeout,
      List<InetAddress> pinned) {
    var clientBuilder = client.newBuilder().callTimeout(boundedCallTimeout(timeout));
    if (pinned != null) {
      String expectedHost = URI.create(url).getHost();
      clientBuilder.dns(
          hostName -> {
            if (!hostName.equals(expectedHost)) {
              throw new UnknownHostException("Unexpected DNS host");
            }
            return pinned;
          });
    }
    String contentType =
        headers.entrySet().stream()
            .filter(entry -> entry.getKey().equalsIgnoreCase("Content-Type"))
            .map(Map.Entry::getValue)
            .findFirst()
            .orElse(JSON.toString());
    RequestBody requestBody = buildRequestBody(method, body, contentType);
    Request request =
        new Request.Builder()
            .url(url)
            .headers(Headers.of(headers))
            .method(method, requestBody)
            .build();
    return receive(clientBuilder.build(), request);
  }

  /**
   * 单次流式上传文件到预签名目标，不跟随重定向、不落地字节数组、不泄露上游错误正文。
   *
   * @param url 上传目标地址
   * @param headers 上传请求头
   * @param source 一次性二进制上传流源
   * @return 上传成功响应头与状态
   * @throws GatewayException 传输未完整、超时或上游返回非 2xx 时抛出
   */
  public ResponseData upload(String url, Map<String, String> headers, BinaryUpload source) {
    source.verifyEmpty();
    Duration duration = Duration.ofMillis(Math.max(1L, (long) (source.timeoutSeconds() * 1000)));
    OkHttpClient http =
        client
            .newBuilder()
            .callTimeout(duration)
            .readTimeout(duration)
            .writeTimeout(duration)
            .connectTimeout(duration)
            .build();
    RequestBody body =
        new RequestBody() {
          @Override
          public MediaType contentType() {
            return MediaType.get(source.contentType());
          }

          @Override
          public long contentLength() {
            return source.length();
          }

          @Override
          public boolean isOneShot() {
            return true;
          }

          @Override
          public void writeTo(BufferedSink sink) throws IOException {
            if (source.length() > 0) {
              source.writeTo(sink.outputStream());
            }
          }
        };
    Request request = new Request.Builder().url(url).headers(Headers.of(headers)).put(body).build();
    var call = http.newCall(request);
    source.onCancel(call::cancel);
    try (Response response = call.execute()) {
      if (!source.completed()) {
        throw GatewayException.invalid("文件尚未完整接收");
      }
      int status = response.code();
      if (status < 200 || status >= 300) {
        if (status != 429) {
          log.warn(
              "Upstream upload returned non-2xx HTTP status, host={} path={} upstreamStatus={}",
              request.url().host(),
              request.url().encodedPath(),
              status);
        }
        var error =
            new GatewayException(
                status == 429 ? 429 : 502,
                status == 429 ? "rate_limited" : "upstream_error",
                "上游返回 HTTP " + status,
                false);
        error.code = "UPSTREAM_HTTP_" + status;
        throw error;
      }
      return new ResponseData(status, collectHeaders(response), new byte[0]);
    } catch (InterruptedIOException error) {
      if (source.failure() != null) {
        throw source.failure();
      }
      logFailure("PUT", request.url(), 504, error);
      throw new GatewayException(504, "upstream_timeout", "文件上传超时", false);
    } catch (IOException error) {
      if (source.failure() != null) {
        throw source.failure();
      }
      logFailure("PUT", request.url(), 502, error);
      throw new GatewayException(502, "upstream_error", "文件上传连接失败", false);
    }
  }

  /**
   * 按非空参数拼接 URL 查询串。
   *
   * @param url 基础地址
   * @param params 查询参数映射，空值与空白字符串自动忽略
   * @return 拼接后的完整地址
   */
  public static String query(String url, Map<String, ?> params) {
    HttpUrl parsed = HttpUrl.get(url);
    var urlBuilder = parsed.newBuilder();
    params.forEach(
        (key, value) -> {
          if (value != null && !value.toString().isBlank()) {
            urlBuilder.addQueryParameter(key, value.toString());
          }
        });
    return urlBuilder.build().toString();
  }

  /**
   * 对 URL 路径段进行 UTF-8 编码，空格按 %20 转义。
   *
   * @param value 路径段原值
   * @return 编码后的路径段
   */
  public static String segment(Object value) {
    return URLEncoder.encode(Objects.toString(value, ""), StandardCharsets.UTF_8)
        .replace("+", "%20");
  }

  private Object execute(OkHttpClient http, Request request, boolean parseJson) {
    byte[] bytes = receive(http, request).body();
    return parseJson ? JsonUtils.parse(new String(bytes, StandardCharsets.UTF_8)) : bytes;
  }

  private ResponseData receive(OkHttpClient http, Request request) {
    try (Response response = http.newCall(request).execute()) {
      int status = response.code();
      if (status < 200 || status >= 300) {
        throw classifyNon2xx(request, response, status);
      }
      Map<String, String> responseHeaders = collectHeaders(response);
      if (response.body() == null) {
        return new ResponseData(status, responseHeaders, new byte[0]);
      }
      try (InputStream input = response.body().byteStream()) {
        int limit = responseLimit(request);
        byte[] bytes = input.readNBytes(limit + 1);
        if (bytes.length > limit) {
          var error = new GatewayException(502, "upstream_error", "上游响应超过大小限制", false);
          error.code = "UPSTREAM_RESPONSE_TOO_LARGE";
          throw error;
        }
        return new ResponseData(status, responseHeaders, bytes);
      }
    } catch (GatewayException error) {
      throw error;
    } catch (InterruptedIOException error) {
      logFailure(request.method(), request.url(), 504, error);
      throw new GatewayException(504, "upstream_timeout", "上游调用超时", true);
    } catch (IOException error) {
      logFailure(request.method(), request.url(), 502, error);
      throw new GatewayException(502, "upstream_error", "上游连接失败", true);
    }
  }

  private static GatewayException classifyNon2xx(Request request, Response response, int status)
      throws IOException {
    if ("gmail.googleapis.com".equals(request.url().host())) {
      byte[] errorBody =
          response.body() == null ? new byte[0] : response.body().byteStream().readNBytes(65537);
      return GmailFailure.classify(status, errorBody, response.header("Retry-After"));
    }
    var exception =
        new GatewayException(
            status == 429 ? 429 : 502,
            status == 429 ? "rate_limited" : "upstream_error",
            "上游返回 HTTP " + status,
            status == 429 || status >= 500);
    exception.code = "UPSTREAM_HTTP_" + status;
    if (status == 429) {
      exception.retryAfter = JsonUtils.integer(response.header("Retry-After"), 1);
    } else {
      log.warn(
          "Upstream returned non-2xx HTTP status, method={} host={} path={} upstreamStatus={}",
          request.method(),
          request.url().host(),
          request.url().encodedPath(),
          status);
    }
    return exception;
  }

  private static RequestBody buildRequestBody(String method, byte[] body, String contentType) {
    if (body != null) {
      return RequestBody.create(body, MediaType.get(contentType));
    }
    if (METHODS_REQUIRING_BODY.contains(method)) {
      return RequestBody.create(new byte[0], JSON);
    }
    return null;
  }

  private static Duration boundedCallTimeout(double timeoutSeconds) {
    long boundedMillis = (long) (Math.max(1.0, Math.min(120.0, timeoutSeconds)) * 1000.0);
    return Duration.ofMillis(boundedMillis);
  }

  private static Map<String, String> collectHeaders(Response response) {
    Map<String, String> responseHeaders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    for (String key : response.headers().names()) {
      responseHeaders.put(key, response.header(key));
    }
    return responseHeaders;
  }

  private static void logFailure(String method, HttpUrl url, int mappedStatus, Exception error) {
    log.warn(
        "Upstream HTTP transport failure, method={} host={} path={} mappedStatus={} exceptionType={}",
        method,
        url.host(),
        url.encodedPath(),
        mappedStatus,
        error.getClass().getSimpleName());
  }

  private static int responseLimit(Request request) {
    return isGmailRaw(request.method(), request.url()) ? GMAIL_RAW_MAX_BYTES : MAX_BYTES;
  }

  private static boolean isGmailRaw(String method, HttpUrl url) {
    return "GET".equals(method)
        && url.isHttps()
        && "gmail.googleapis.com".equals(url.host())
        && url.port() == 443
        && url.encodedPath().matches("/gmail/v1/users/me/messages/[^/]+")
        && "raw".equals(url.queryParameter("format"));
  }
}
