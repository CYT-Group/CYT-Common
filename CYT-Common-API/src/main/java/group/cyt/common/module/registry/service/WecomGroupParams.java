package group.cyt.common.module.registry.service;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

/** 在申请幂等键之前校验企微按字节计量的限制，模拟和真实调用共用。 */
public final class WecomGroupParams {
  private static final Set<String> OPERATIONS =
      Set.of("wecom.group.send_text", "wecom.group.send_markdown", "wecom.group.send_image");
  public static final String GROUP_PATTERN = "^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$";
  public static final int TEXT_BYTES = 2048;
  public static final int MARKDOWN_BYTES = 4096;
  private static final int IMAGE_BYTES = 2 * 1024 * 1024;
  public static final int MAX_BASE64_LENGTH = 4 * ((IMAGE_BYTES + 2) / 3);
  private static final byte[] PNG_HEADER = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};

  private WecomGroupParams() {}

  public static boolean supports(String key) {
    return OPERATIONS.contains(key);
  }

  static void validate(String key, Map<String, Object> params) {
    if (key.equals("wecom.group.send_image")) {
      imageBytes(params);
      return;
    }
    int limit = key.equals("wecom.group.send_text") ? TEXT_BYTES : MARKDOWN_BYTES;
    String content = JsonUtils.str(params, "content");
    if (content.isBlank() || content.getBytes(StandardCharsets.UTF_8).length > limit)
      throw GatewayException.invalid("群通知正文不能为空，UTF-8 编码后最多 " + limit + " 字节");
  }

  public static byte[] imageBytes(Map<String, Object> params) {
    byte[] bytes;
    try {
      bytes = Base64.getDecoder().decode(JsonUtils.str(params, "content_base64"));
    } catch (IllegalArgumentException error) {
      throw GatewayException.invalid("群通知图片不是合法 Base64");
    }
    boolean png =
        bytes.length > PNG_HEADER.length
            && Arrays.equals(bytes, 0, PNG_HEADER.length, PNG_HEADER, 0, PNG_HEADER.length);
    boolean jpeg =
        bytes.length > 3
            && bytes[0] == (byte) 0xff
            && bytes[1] == (byte) 0xd8
            && bytes[2] == (byte) 0xff;
    if ((!png && !jpeg) || bytes.length > IMAGE_BYTES)
      throw GatewayException.invalid("群通知图片须为 PNG 或 JPEG，且不超过 2 MiB");
    return bytes;
  }
}
