package group.cyt.common.module.adapter.aliexpress;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * 财务只读服务固定地址。使用运行身份即时领取 ID 令牌，禁止重定向或记录请求头、响应正文。
 *
 * @author Codex
 * @date 2026-12-22 19:34:20
 */
@Component
final class AliexpressCsClient {
    private static final String ROOT = "https://cyt-ae-cs-api-wmemf5uxya-uc.a.run.app";
    private static final URI IDENTITY = URI.create("http://metadata.google.internal/computeMetadata/v1/instance/"
            + "service-accounts/default/identity?audience=" + URLEncoder.encode(ROOT, StandardCharsets.UTF_8));
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    Object get(String resource, Map<String, String> query, String token) {
        var identityRequest = HttpRequest.newBuilder(IDENTITY).timeout(Duration.ofSeconds(3))
                .header("Metadata-Flavor", "Google").GET().build();
        var identity = send(identityRequest);
        if (identity.statusCode() != 200 || identity.body().isBlank()) {
            throw GatewayException.config("速卖通服务身份尚未就绪");
        }
        var request = HttpRequest.newBuilder(endpoint(resource, query)).timeout(Duration.ofSeconds(8))
                .header("X-Serverless-Authorization", "Bearer " + identity.body().strip())
                .header("Authorization", "Bearer " + token.strip()).GET().build();
        var response = send(request);
        if (response.statusCode() == 503) {
            try {
                Thread.sleep(350);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw unavailable();
            }
            response = send(request);
        }
        if (response.statusCode() == 429) {
            var limited = new GatewayException(429, "rate_limited", "速卖通共享额度已用完", true);
            limited.retryAfter = Math.max(1, JsonUtils.integer(response.headers().firstValue("Retry-After").orElse("60"), 60));
            throw limited;
        }
        if (response.statusCode() == 401 || response.statusCode() == 403) {
            throw GatewayException.forbidden("请核对速卖通身份、店铺及资源授权");
        }
        if (response.statusCode() == 400 || response.statusCode() == 422) {
            throw GatewayException.invalid("请核对筛选条件或从首页重新查询");
        }
        if (response.statusCode() != 200) {
            throw unavailable();
        }
        Map<String, Object> envelope;
        try {
            envelope = JsonUtils.read(response.body());
        } catch (GatewayException invalid) {
            throw invalidResponse();
        }
        if (envelope == null || !Boolean.TRUE.equals(envelope.get("success"))) {
            throw invalidResponse();
        }
        return envelope.get("data");
    }

    static URI endpoint(String resource, Map<String, String> query) {
        String encoded = query.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        return URI.create(ROOT + "/api/v1/aliexpress-cs/" + resource + (encoded.isEmpty() ? "" : "?" + encoded));
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException failed) {
            throw unavailable();
        }
    }

    static GatewayException invalidResponse() {
        return new GatewayException(502, "invalid_response", "速卖通响应校验失败", false);
    }

    private static GatewayException unavailable() {
        return new GatewayException(503, "upstream_unavailable", "速卖通只读服务暂不可用", true);
    }
}
