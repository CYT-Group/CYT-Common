package group.cyt.common.module.adapter.docusign;

import static group.cyt.common.core.util.JsonUtils.*;

import group.cyt.common.core.config.GatewaySettings;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.module.adapter.support.TokenCache;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.stereotype.Component;

/** 使用 Cloud Run 绑定的服务账号发布，凭据不进入业务配置。 */
@Component
public class DocusignPublisher {
  private final GatewaySettings settings;
  private final TokenCache cache;
  private final UpstreamHttp http;

  public DocusignPublisher(GatewaySettings settings, TokenCache cache, UpstreamHttp http) {
    this.settings = settings;
    this.cache = cache;
    this.http = http;
  }

  private String topic() {
    String topic = settings.get("DOCUSIGN_PUBSUB_TOPIC").trim();
    if (!topic.isEmpty()
        && !topic.matches("projects/[a-z0-9-]+/topics/[a-zA-Z][a-zA-Z0-9_.~-]{2,254}"))
      throw GatewayException.config("DocuSign Pub/Sub 主题路径无效");
    return topic;
  }

  public boolean enabled() {
    return !topic().isEmpty();
  }

  public String publish(Map<String, Object> event) {
    String path = topic();
    if (path.isBlank()) throw GatewayException.config("未设置 DocuSign 事件主题");
    String token =
        cache.get(
            "docusign:pubsub:metadata",
            false,
            () ->
                map(
                    http.json(
                        "GET",
                        "http://metadata.google.internal/computeMetadata/v1/instance/service-accounts/default/token",
                        Map.of("Metadata-Flavor", "Google"),
                        null,
                        5)));
    var attributes =
        obj(
            "system",
            event.get("system"),
            "environment",
            event.get("environment"),
            "event_type",
            event.get("event_type"),
            "event_id",
            event.get("event_id"));
    String data = Base64.getEncoder().encodeToString(write(event).getBytes(StandardCharsets.UTF_8));
    var response =
        http.json(
            "POST",
            "https://pubsub.googleapis.com/v1/" + path + ":publish",
            Map.of("Authorization", "Bearer " + token),
            obj("messages", List.of(obj("attributes", attributes, "data", data))),
            10);
    if (!(at(response, "messageIds.0") instanceof String id) || id.isBlank())
      throw new IllegalStateException("Pub/Sub 未确认消息");
    return id;
  }
}
