package group.cyt.common.module.grant.service;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Directory callers have no ordinary operation grants, including on older gateway versions. */
public final class NasDirectoryGrant {
  private NasDirectoryGrant() {}

  public static boolean caller(String system) {
    return system.startsWith("nasdir_");
  }

  static final Set<String> OPERATIONS = Set.of(
      "nas.objects.list", "nas.objects.stat", "nas.objects.read_head", "nas.objects.presign_get",
      "nas.objects.copy", "nas.objects.delete", "nas.objects.upload", "nas.objects.thumbnails");

  static boolean validScope(String bucket, String prefix) {
    return bucket.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")
        && prefix.length() <= 499 && prefix.endsWith("/") && clean(prefix.substring(0, prefix.length() - 1));
  }

  private static boolean clean(String path) {
    return !path.isEmpty() && !path.contains("\\") && !path.contains("%")
        && path.codePoints().noneMatch(Character::isISOControl)
        && java.util.Arrays.stream(path.split("/", -1)).noneMatch(s -> s.isEmpty() || s.equals(".") || s.equals(".."));
  }

  private static boolean object(String prefix, Object key) {
    return key instanceof String k && k.startsWith(prefix) && clean(k);
  }

  static boolean permits(String op, String bucket, String prefix, Map<String, Object> p) {
    if (!validScope(bucket, prefix)) return false;
    if (op.equals("nas.objects.copy"))
      return bucket.equals(p.get("source_bucket")) && bucket.equals(p.get("dest_bucket"))
          && (p.get("bucket") == null || bucket.equals(p.get("bucket")))
          && object(prefix, p.get("source_key")) && object(prefix, p.get("dest_key"));
    if (!bucket.equals(p.get("bucket"))) return false;
    return switch (op) {
      case "nas.objects.list" -> p.get("prefix") instanceof String dir && dir.startsWith(prefix)
          && clean(dir.endsWith("/") ? dir.substring(0, dir.length() - 1) : dir);
      case "nas.objects.presign_get", "nas.objects.thumbnails" -> p.get("keys") instanceof List<?> keys && !keys.isEmpty()
          && keys.stream().allMatch(k -> object(prefix, k));
      case "nas.objects.stat", "nas.objects.read_head", "nas.objects.upload", "nas.objects.delete" ->
          object(prefix, p.get("key"));
      default -> false;
    };
  }
}
