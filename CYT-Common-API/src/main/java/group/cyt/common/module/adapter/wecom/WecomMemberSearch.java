package group.cyt.common.module.adapter.wecom;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.text.Normalizer;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Projects the member picker response from app-visible directory rows. */
public final class WecomMemberSearch {
  private WecomMemberSearch() {}

  public static String keyword(Map<String, Object> params) {
    String keyword = params.get("keyword") instanceof String value ? normalize(value) : "";
    if (keyword.isBlank()) throw GatewayException.invalid("请输入要搜索的成员姓名");
    return keyword;
  }

  static boolean matches(String name, String keyword) {
    return normalize(name).contains(keyword);
  }

  public static Map<String, Object> find(
      String keyword,
      Collection<Map<String, Object>> rows,
      Map<Integer, String> visibleDepartments) {
    record Member(String userid, String name, String normalizedName, Set<Integer> departments) {}
    Map<String, Member> matches = new LinkedHashMap<>();
    for (var row : rows) {
      String userid = JsonUtils.str(row, "userid");
      String name = JsonUtils.str(row, "name");
      String normalizedName = normalize(name);
      if (userid.isBlank() || !normalizedName.contains(keyword)) continue;
      Member member =
          matches.computeIfAbsent(
              userid, id -> new Member(id, name, normalizedName, new TreeSet<>()));
      for (Object id : JsonUtils.list(row.get("department"))) {
        int department = JsonUtils.integer(id, 0);
        if (visibleDepartments.containsKey(department)) member.departments().add(department);
      }
    }
    var users =
        matches.values().stream()
            .sorted(
                Comparator.<Member>comparingInt(m -> rank(m.normalizedName(), keyword))
                    .thenComparing(Member::normalizedName)
                    .thenComparing(Member::userid))
            .map(
                m ->
                    JsonUtils.obj(
                        "userid", m.userid(),
                        "name", m.name(),
                        "departments",
                            m.departments().stream()
                                .map(
                                    id ->
                                        JsonUtils.obj("id", id, "name", visibleDepartments.get(id)))
                                .toList()))
            .toList();
    return JsonUtils.obj("users", users, "total", users.size());
  }

  private static String normalize(String value) {
    return Normalizer.normalize(value, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
  }

  private static int rank(String name, String keyword) {
    if (name.equals(keyword)) return 0;
    return name.startsWith(keyword) ? 1 : 2;
  }
}
