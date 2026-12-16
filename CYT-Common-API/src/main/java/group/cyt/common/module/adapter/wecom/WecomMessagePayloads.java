package group.cyt.common.module.adapter.wecom;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 固定应用消息类型与图片临时素材，绝不接受上游路径或远程图片下载地址。 */
public final class WecomMessagePayloads {
  private WecomMessagePayloads() {}

  private static final Set<String> TYPES =
      Set.of("textcard", "news", "image", "template_card", "mpnews");

  public static boolean supports(String key) {
    return key.startsWith("messages.send_")
        && TYPES.contains(key.substring("messages.send_".length()));
  }

  public static Map<String, Object> body(String key, Map<String, Object> p, int agent) {
    if (!supports(key)) throw GatewayException.invalid("未知应用消息类型");
    String type = key.substring("messages.send_".length());
    List<Object> users = JsonUtils.list(p.get("to_users"));
    if (users.isEmpty()
        || users.size() > 100
        || users.stream()
            .anyMatch(
                v -> !(v instanceof String s) || !s.matches("[A-Za-z0-9][A-Za-z0-9_.@-]{0,63}")))
      throw GatewayException.invalid("收件人须为1至100个独立成员账号，不接受群发语法");
    Object payload =
        switch (type) {
          case "image" -> JsonUtils.obj("media_id", text(p, "media_id", 1024, true));
          case "textcard" ->
              JsonUtils.obj(
                  "title",
                  text(p, "title", 128, true),
                  "description",
                  text(p, "description", 512, true),
                  "url",
                  url(p.get("url")),
                  "btntxt",
                  text(p, "btntxt", 24, false));
          case "news", "mpnews" ->
              JsonUtils.obj("articles", articles(p.get("articles"), type.equals("mpnews")));
          case "template_card" -> template(p.get("card"));
          default -> throw GatewayException.invalid("未知应用消息类型");
        };
    var result =
        JsonUtils.obj(
            "touser",
            String.join("|", users.stream().map(Object::toString).toList()),
            "msgtype",
            type,
            "agentid",
            agent,
            type,
            payload);
    for (String option :
        List.of("safe", "enable_id_trans", "enable_duplicate_check", "duplicate_check_interval"))
      if (p.get(option) != null) result.put(option, p.get(option));
    return result;
  }

  private static List<Map<String, Object>> articles(Object raw, boolean mpnews) {
    List<Object> values = JsonUtils.list(raw);
    if (values.isEmpty() || values.size() > 8) throw GatewayException.invalid("图文消息须为1至8篇");
    var result = new ArrayList<Map<String, Object>>();
    for (Object value : values) {
      var source = JsonUtils.map(value);
      var article = JsonUtils.obj("title", text(source, "title", 128, true));
      if (mpnews) {
        article.put("thumb_media_id", text(source, "thumb_media_id", 1024, true));
        article.put("content", text(source, "content", 666 * 1024, true));
        for (String field : List.of("author", "digest"))
          if (source.get(field) != null) article.put(field, text(source, field, 2048, false));
        if (source.get("content_source_url") != null)
          article.put("content_source_url", url(source.get("content_source_url")));
      } else {
        article.put("url", url(source.get("url")));
        article.put("picurl", url(source.get("picurl")));
        if (source.get("description") != null)
          article.put("description", text(source, "description", 2048, false));
      }
      result.add(article);
    }
    return result;
  }

  private static Map<String, Object> template(Object raw) {
    var card = new LinkedHashMap<>(JsonUtils.map(raw));
    if (!"text_notice".equals(card.get("card_type")))
      throw GatewayException.invalid("仅支持 text_notice 模板卡片");
    if (!card.keySet().stream()
        .allMatch(
            Set.of(
                    "card_type",
                    "source",
                    "main_title",
                    "emphasis_content",
                    "sub_title_text",
                    "horizontal_content_list",
                    "jump_list",
                    "card_action")
                ::contains)) throw GatewayException.invalid("模板卡片包含未知字段");
    text(JsonUtils.map(card.get("main_title")), "title", 128, true);
    var action = JsonUtils.map(card.get("card_action"));
    if (JsonUtils.integer(action.get("type"), 0) != 1)
      throw GatewayException.invalid("模板卡片仅支持URL跳转");
    url(action.get("url"));
    for (Object value : JsonUtils.list(card.get("jump_list"))) url(JsonUtils.map(value).get("url"));
    return card;
  }

  private static String text(Map<String, Object> values, String field, int max, boolean required) {
    Object raw = values.get(field);
    if (raw == null && !required) return "";
    if (!(raw instanceof String value)
        || required && value.isBlank()
        || value.getBytes(StandardCharsets.UTF_8).length > max)
      throw GatewayException.invalid(field + "为空、类型不符或超过UTF-8字节上限");
    return value;
  }

  private static String url(Object raw) {
    if (!(raw instanceof String value)
        || value.length() > 2048
        || value.contains("\\")
        || value.codePoints().anyMatch(c -> c <= 32 || c == 127))
      throw GatewayException.invalid("链接无效");
    try {
      URI uri = URI.create(value);
      if (!Set.of("https", "http").contains(uri.getScheme())
          || uri.getHost() == null
          || uri.getUserInfo() != null) throw new IllegalArgumentException();
    } catch (RuntimeException error) {
      throw GatewayException.invalid("链接须为HTTP或HTTPS绝对地址");
    }
    return value;
  }

  public record Image(String filename, String contentType, byte[] bytes) {}

  public static Image image(Map<String, Object> p) {
    String filename = text(p, "filename", 120, true),
        mime = text(p, "content_type", 32, true),
        encoded = text(p, "content_base64", 2800000, true);
    if (!filename.matches("[A-Za-z0-9_.-]{1,120}") || filename.startsWith("."))
      throw GatewayException.invalid("素材文件名不能包含路径或控制字符");
    byte[] bytes;
    try {
      bytes = Base64.getDecoder().decode(encoded);
    } catch (IllegalArgumentException error) {
      throw GatewayException.invalid("图片不是合法Base64");
    }
    boolean valid =
        switch (mime) {
          case "image/png" ->
              bytes.length >= 8
                  && Arrays.equals(
                      Arrays.copyOf(bytes, 8), new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10})
                  && filename.toLowerCase(Locale.ROOT).endsWith(".png");
          case "image/jpeg" ->
              bytes.length >= 3
                  && bytes[0] == (byte) 255
                  && bytes[1] == (byte) 216
                  && bytes[2] == (byte) 255
                  && filename.toLowerCase(Locale.ROOT).matches(".*\\.jpe?g");
          case "image/gif" ->
              bytes.length >= 6
                  && Set.of("GIF87a", "GIF89a")
                      .contains(new String(bytes, 0, 6, StandardCharsets.US_ASCII))
                  && filename.toLowerCase(Locale.ROOT).endsWith(".gif");
          default -> false;
        };
    if (!valid || bytes.length == 0 || bytes.length > 2 * 1024 * 1024)
      throw GatewayException.invalid("临时图片须为真实PNG/JPEG/GIF且不超过2MB，MIME/扩展名须一致");
    return new Image(filename, mime, bytes);
  }
}
