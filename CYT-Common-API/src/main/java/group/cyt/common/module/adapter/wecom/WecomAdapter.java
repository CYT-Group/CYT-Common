package group.cyt.common.module.adapter.wecom;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.http.UpstreamHttp;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.adapter.PlatformAdapter;
import group.cyt.common.module.adapter.support.TokenCache;
import group.cyt.common.module.adapter.wecom.WecomMemberSearchSnapshots.DepartmentMembers;
import group.cyt.common.module.adapter.wecom.WecomMemberSearchSnapshots.Directory;
import group.cyt.common.module.credential.service.CredentialService;
import group.cyt.common.module.grant.service.QuotaService;
import group.cyt.common.module.registry.model.OperationDefinition;
import group.cyt.common.module.registry.service.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class WecomAdapter implements PlatformAdapter {
  private record Context(
      String app,
      String corp,
      String secret,
      String contactSecret,
      int agent,
      String base,
      Map<String, String> headers) {}

  private record DepartmentSearchKey(String system, String credential, Set<Integer> departments) {}

  private record DepartmentSearchResult(
      Map<Integer, List<Map<String, Object>>> members, long expiresAt) {}

  private record SearchScope(
      Set<Integer> departments,
      Map<Integer, String> names,
      Set<String> directMembers,
      Map<String, Set<String>> taggedMembers) {
    String key(String credential) {
      return JsonUtils.sha(JsonUtils.write(
          List.of("v1", credential, new TreeSet<>(departments), new TreeSet<>(directMembers),
              new TreeSet<>(taggedMembers.keySet()))));
    }
  }

  private static final Duration MEMBER_SEARCH_CACHE_TTL = Duration.ofSeconds(60);
  private static final int MEMBER_SEARCH_CACHE_SIZE = 128;
  private final SequencedMap<DepartmentSearchKey, DepartmentSearchResult> departmentSearchCache =
      new LinkedHashMap<>();
  // The same lock protects cached results and in-flight scans for a given key.
  private final Map<DepartmentSearchKey, CompletableFuture<Map<Integer, List<Map<String, Object>>>>> departmentSearches =
      new HashMap<>();

  private final CredentialService credentials;
  private final UpstreamHttp http;
  private final TokenCache cache;
  private final OperationRegistry registry;
  private final WecomMemberSearchSnapshots searchSnapshots;
  private final WecomGroupMessages groupMessages;
  // 所有通讯录请求共享上限，避免多个调用方各自放大并发。
  private final ExecutorService directoryPool = Executors.newFixedThreadPool(20, task -> {
    Thread thread = new Thread(task, "wecom-directory-detail");
    thread.setDaemon(true);
    return thread;
  });
  // 企微会限制同一企业对单个接口的并发，姓名搜索会扫描多个部门。
  private final ExecutorService memberSearchPool = Executors.newFixedThreadPool(
      2, Thread.ofPlatform().daemon(true).name("wecom-member-search-", 0).factory());
  private final ExecutorService memberSearchTags = Executors.newFixedThreadPool(
      2, Thread.ofPlatform().daemon(true).name("wecom-member-search-tags-", 0).factory());

  @PreDestroy
  public void close() {
    memberSearchTags.shutdownNow();
    memberSearchPool.shutdownNow();
    directoryPool.shutdownNow();
  }

  public WecomAdapter(
      CredentialService credentials,
      UpstreamHttp http,
      TokenCache cache,
      OperationRegistry registry) {
    this(credentials, http, cache, registry, null);
  }

  public WecomAdapter(
      CredentialService credentials,
      UpstreamHttp http,
      TokenCache cache,
      OperationRegistry registry,
      WecomMemberSearchSnapshots searchSnapshots) {
    this(credentials, http, cache, registry, searchSnapshots,
        new WecomGroupMessages(credentials, http, QuotaService.inMemory()));
  }

  @Autowired
  public WecomAdapter(
      CredentialService credentials,
      UpstreamHttp http,
      TokenCache cache,
      OperationRegistry registry,
      WecomMemberSearchSnapshots searchSnapshots,
      WecomGroupMessages groupMessages) {
    this.credentials = credentials;
    this.http = http;
    this.cache = cache;
    this.registry = registry;
    this.searchSnapshots = searchSnapshots;
    this.groupMessages = groupMessages;
  }

  public boolean supports(String platform) {
    return platform.equals("wecom");
  }

  @Override
  public void checkSimulationConfiguration(OperationDefinition op, String system) {
    if (treeOnly(op, system)) {
      treeContext(system);
      return;
    }
    if (WecomGroupParams.supports(op.key())) {
      groupMessages.checkConfiguration(system);
      return;
    }
    if (meetingRoomAction(op.key().substring(6)) != null) {
      meetingRoomContext(system);
      return;
    }
    Context c = context(Map.of(), system);
    if (op.key().equals("wecom.directory.search_users")) requireSearchAgent(c);
  }

  public Object invoke(OperationDefinition op, Map<String, Object> p, String system) {
    if (treeOnly(op, system)) {
      // 操作注册表会为省略的 app 补入 null。不得允许调用方切换应用。
      if (!Set.of("department_id", "fetch_child", "app").containsAll(p.keySet()) || p.get("app") != null
          || JsonUtils.integer(p.get("department_id"), 1) != 1
          || JsonUtils.integer(p.get("fetch_child"), 1) != 0)
        throw GatewayException.forbidden("该系统实时查询仅允许根部门的部门树，成员请使用授权快照");
      return companyTree(treeContext(system));
    }
    if (WecomGroupParams.supports(op.key())) return groupMessages.send(op.key(), p, system);
    if (op.key().equals("wecom.wedoc.create_doc") || op.key().equals("wecom.wedoc.read_content")) {
      if (!"portal".equals(system) && !"cyt_cloud_tencent_prod".equals(system))
        throw GatewayException.forbidden("需要门户或畅韵云文档专用身份");
      // 文档操作使用门户网站的应用授权，调用记录及配额仍归属实际调用方。
      if (op.key().equals("wecom.wedoc.read_content")) return readDocument(context(Map.of(), "portal"), p);
      return createDocument(context(Map.of(), "portal"), p);
    }
    String key = op.key().substring(6);
    String roomAction = meetingRoomAction(key);
    if (roomAction != null) {
      if (p.containsKey("app") && !system.equals(p.get("app")))
        throw GatewayException.forbidden("不能指定其他系统的企业微信应用");
      Context room = meetingRoomContext(system);
      return WecomMeetingRooms.invoke(
          roomAction, p, (path, body) -> call(room, "POST", path, Map.of(), body, false));
    }
    Context c = context(p, system);
    if (key.equals("journals.list")
        && ParameterRules.epoch(p.get("endtime")) <= ParameterRules.epoch(p.get("starttime")))
      throw GatewayException.invalid("汇报结束时间须晚于开始时间");
    if (key.equals("journals.list"))
      return call(
          c,
          "POST",
          "/oa/journal/get_record_list",
          Map.of(),
          JsonUtils.obj(
              "starttime",
              p.get("starttime"),
              "endtime",
              p.get("endtime"),
              "cursor",
              p.get("cursor"),
              "limit",
              p.get("limit"),
              "filters",
              List.of(JsonUtils.obj("key", "template_id", "value", p.get("template_id")))),
          false);
    if (key.equals("journals.get"))
      return call(
          c,
          "POST",
          "/oa/journal/get_record_detail",
          Map.of(),
          JsonUtils.obj("journaluuid", p.get("journaluuid")),
          false);
    if (key.equals("agents.list")) {
      var result = call(c, "GET", "/agent/list", Map.of(), null, false);
      result.put("current_app", JsonUtils.obj("corpid", c.corp(), "agentid", c.agent()));
      return result;
    }
    if (key.equals("js_sdk.signature")) {
      String url = JsonUtils.str(p, "url");
      try {
        var uri = java.net.URI.create(url);
        if (uri.getHost() == null
            || uri.getRawFragment() != null
            || uri.getRawUserInfo() != null
            || !Set.of("http", "https").contains(uri.getScheme()))
          throw new IllegalArgumentException();
      } catch (Exception error) {
        throw GatewayException.invalid("JS-SDK签名URL无效");
      }
      if (c.agent() <= 0) throw GatewayException.config("请配置企微应用 AgentId");
      Context ticketContext = c;
      String ticket =
          cache.get(
              "wecom-agent-ticket:" + c.corp() + ":" + c.secret(),
              false,
              () -> {
                var response =
                    call(
                        ticketContext,
                        "GET",
                        "/ticket/get",
                        JsonUtils.obj("type", "agent_config"),
                        null,
                        false);
                return JsonUtils.obj(
                    "access_token",
                    response.get("ticket"),
                    "expires_in",
                    response.get("expires_in"));
              });
      long timestamp = Instant.now().getEpochSecond();
      String nonce = UUID.randomUUID().toString().replace("-", "");
      String raw =
          "jsapi_ticket="
              + ticket
              + "&noncestr="
              + nonce
              + "&timestamp="
              + timestamp
              + "&url="
              + url;
      try {
        return JsonUtils.obj(
            "corpid",
            c.corp(),
            "agentid",
            c.agent(),
            "timestamp",
            timestamp,
            "nonceStr",
            nonce,
            "signature",
            java.util.HexFormat.of()
                .formatHex(
                    java.security.MessageDigest.getInstance("SHA-1")
                        .digest(raw.getBytes(StandardCharsets.UTF_8))));
      } catch (java.security.NoSuchAlgorithmException error) {
        throw new IllegalStateException(error);
      }
    }
    if (key.equals("checkin.get_day_data")) {
      long start = Long.parseLong(JsonUtils.str(p, "starttime"));
      long end = Long.parseLong(JsonUtils.str(p, "endtime"));
      ZoneOffset zone = ZoneOffset.ofHours(8);
      if (end < start || end - start > 30L * 86400
          || !Instant.ofEpochSecond(start).atOffset(zone).toLocalTime().equals(LocalTime.MIDNIGHT)
          || !Instant.ofEpochSecond(end).atOffset(zone).toLocalTime().equals(LocalTime.MIDNIGHT)) {
        throw GatewayException.invalid("打卡日报范围需为北京时间零点且最多 31 天");
      }
      var users = JsonUtils.list(p.get("useridlist"));
      if (users.stream().anyMatch(user -> user.toString().getBytes(StandardCharsets.UTF_8).length > 64)) {
        throw GatewayException.invalid("企微账号超过 64 字节");
      }
      return call(c, "POST", "/checkin/getcheckin_daydata", Map.of(),
          JsonUtils.obj("starttime", start, "endtime", end, "useridlist", users), false);
    }
    if (key.startsWith("hr.")) {
      String prefix = c.app().equals("default") ? "WEWORK" : "WEWORK_APP_" + c.app().toUpperCase(Locale.ROOT);
      String hrSecret = credentials.resolve(prefix + "_HR_SECRET", system);
      if (hrSecret.isBlank()) {
        hrSecret = credentials.requiresDedicated("wecom", system)
            ? credentials.raw("WEWORK_" + CredentialService.accountKey(system) + "_HR_SECRET")
            : credentials.resolve("WEWORK_HR_SECRET", system);
      }
      if (!hrSecret.isBlank()) c = new Context(c.app(), c.corp(), hrSecret, c.contactSecret(), c.agent(), c.base(), c.headers());
      if (key.equals("hr.get_fields"))
        return call(c, "GET", "/hr/get_fields", Map.of(), null, false);
      if (key.equals("hr.get_staff_info"))
        return call(c, "POST", "/hr/get_staff_info", Map.of(),
            JsonUtils.obj("userid", p.get("userid"), "get_all", false, "fieldids", p.get("fieldids")), false);
      throw GatewayException.invalid("未知企微花名册操作");
    }
    if (key.equals("auth.access_token"))
      return JsonUtils.obj(
          "errcode",
          0,
          "errmsg",
          "ok",
          "access_token",
          token(c, false, JsonUtils.bool(p.get("refresh"))),
          "expires_in",
          7080,
          "cached",
          !JsonUtils.bool(p.get("refresh")));
    if (key.startsWith("wedrive.")) return wedrive(c, key.substring(8), p);
    if (key.equals("directory.search_users")) return searchDirectoryUsers(c, p, system);
    if (key.startsWith("directory.")) return directory(c, key, p);
    if (key.equals("users.get"))
      return call(c, "GET", "/user/get", JsonUtils.obj("userid", p.get("userid")), null, false);
    if (key.equals("users.resolve_code"))
      return call(c, "GET", "/auth/getuserinfo", JsonUtils.obj("code", p.get("code")), null, false);
    if (key.equals("media.upload_image")) return uploadMessageImage(c, p);
    if (key.startsWith("messages.")) {
      if (WecomMessagePayloads.supports(key)) {
        var body = WecomMessagePayloads.body(key, p, c.agent());
        var result = call(c, "POST", "/message/send", Map.of(), body, false);
        if (!result.containsKey("errcode"))
          throw new GatewayException(502, "upstream_error", "企微消息响应缺少确认结果", false);
        result.put("app", c.app());
        result.put("agentid", c.agent());
        return result;
      }
      if (!Set.of("messages.send_text", "messages.send_markdown").contains(key))
        throw GatewayException.invalid("未知应用消息类型");
      String type = key.endsWith("markdown") ? "markdown" : "text";
      Map<String, Object> body =
          JsonUtils.obj(
              "msgtype",
              type,
              "agentid",
              c.agent(),
              type,
              JsonUtils.obj("content", p.get("content")),
              "touser",
              joined(p.get("to_users")));
      if (type.equals("text")) {
        body.put("toparty", joined(p.get("to_party")));
        body.put("totag", joined(p.get("to_tags")));
      }
      for (String f :
          List.of("safe", "enable_id_trans", "enable_duplicate_check", "duplicate_check_interval"))
        body.put(f, p.get(f));
      var result = call(c, "POST", "/message/send", Map.of(), body, false);
      result.put("app", c.app());
      result.put("agentid", c.agent());
      return result;
    }
    if (key.equals("schedules.batch_create")) {
      List<Object> created = new ArrayList<>(), failed = new ArrayList<>();
      int index = 0;
      for (Object item : JsonUtils.list(p.get("items"))) {
        try {
          Map<String, Object> validated =
              registry.validate(registry.get("wecom.schedules.create"), JsonUtils.map(item));
          var result = scheduleCreate(c, validated);
          result.put("index", index);
          created.add(result);
        } catch (GatewayException e) {
          failed.add(JsonUtils.obj("index", index, "code", e.code, "message", e.getMessage()));
        }
        index++;
      }
      return JsonUtils.obj(
          "created",
          created,
          "failed",
          failed,
          "summary",
          JsonUtils.obj("total", index, "ok", created.size(), "failed", failed.size()));
    }
    if (key.equals("schedules.copy")) {
      var response =
          call(
              c,
              "POST",
              "/oa/schedule/get",
              Map.of(),
              JsonUtils.obj("schedule_id_list", List.of(p.get("schedule_id"))),
              false);
      var list = JsonUtils.list(response.get("schedule_list"));
      if (list.isEmpty()) throw GatewayException.missing("源日程不存在");
      var source = new LinkedHashMap<>(JsonUtils.map(list.getFirst()));
      source.remove("schedule_id");
      for (String f : List.of("cal_id", "summary", "start_at", "end_at"))
        if (p.get(f) != null) source.put(f, p.get(f));
      if (JsonUtils.str(p, "summary").isBlank())
        source.put("summary", JsonUtils.str(source, "summary", "日程") + "（副本）");
      if (p.get("start_at") != null)
        source.put("start_time", ParameterRules.epoch(p.get("start_at")));
      if (p.get("end_at") != null) source.put("end_time", ParameterRules.epoch(p.get("end_at")));
      return scheduleCreate(c, source);
    }
    if (key.equals("schedules.create")) return scheduleCreate(c, p);
    if (key.equals("schedules.list") || key.equals("schedules.list_all"))
      return schedules(c, key, p);
    if (key.startsWith("calendars.")) {
      String action = key.substring(10);
      if (action.equals("get_many")) {
        var r =
            call(
                c,
                "POST",
                "/oa/calendar/get",
                Map.of(),
                JsonUtils.obj("cal_id_list", p.get("cal_id_list")),
                false);
        r.put(
            "items",
            JsonUtils.list(r.get("calendar_list")).stream()
                .map(
                    x -> {
                      var v = new LinkedHashMap<>(JsonUtils.map(x));
                      v.put("id", v.get("cal_id"));
                      return v;
                    })
                .toList());
        return r;
      }
      if (action.equals("delete"))
        return call(
            c,
            "POST",
            "/oa/calendar/del",
            Map.of(),
            JsonUtils.obj("cal_id", p.get("cal_id")),
            false);
      var calendar = nonNull(p);
      calendar.remove("skip_public_range");
      if (JsonUtils.bool(calendar.get("is_corp_calendar"))) {
        calendar.remove("color");
        calendar.remove("set_as_default");
      }
      var body = JsonUtils.obj("calendar", calendar);
      if (action.equals("update")) body.put("skip_public_range", p.get("skip_public_range"));
      var r =
          call(
              c,
              "POST",
              "/oa/calendar/" + (action.equals("create") ? "add" : "update"),
              Map.of(),
              body,
              false);
      if (action.equals("create")) r.put("summary", p.get("summary"));
      return r;
    }
    if (key.equals("schedules.get_many")) {
      var r =
          call(
              c,
              "POST",
              "/oa/schedule/get",
              Map.of(),
              JsonUtils.obj("schedule_id_list", p.get("schedule_id_list")),
              false);
      r.put(
          "items",
          JsonUtils.list(r.get("schedule_list")).stream()
              .map(x -> scheduleView(JsonUtils.map(x)))
              .toList());
      return r;
    }
    if (key.equals("schedules.update")) {
      var schedule = nonNull(p);
      for (String f : List.of("start_at", "end_at", "op_start_at", "agentid")) schedule.remove(f);
      var body = JsonUtils.obj("schedule", schedule);
      if (p.get("agentid") != null) body.put("agentid", p.get("agentid"));
      var r = call(c, "POST", "/oa/schedule/update", Map.of(), body, false);
      r.put("schedule_id", p.get("schedule_id"));
      return r;
    }
    if (key.equals("schedules.delete"))
      return call(
          c,
          "POST",
          "/oa/schedule/del",
          Map.of(),
          JsonUtils.obj("schedule_id", p.get("schedule_id")),
          false);
    if (key.equals("attendees.add") || key.equals("attendees.remove"))
      return call(
          c,
          "POST",
          "/oa/schedule/" + (key.endsWith("add") ? "add_attendees" : "del_attendees"),
          Map.of(),
          JsonUtils.obj("schedule_id", p.get("schedule_id"), "attendees", p.get("attendees")),
          false);
    throw GatewayException.config("未知企微操作: " + key);
  }

  private Object readDocument(Context c, Map<String, Object> p) {
    String id = JsonUtils.str(p, "docid"), user = JsonUtils.str(p, "userid");
    String part = JsonUtils.str(p, "part");
    if (!id.matches("[a-zA-Z0-9_$-]{1,191}") || user.isBlank() || !user.equals(user.strip()))
      throw GatewayException.invalid("无效的文档或员工标识");
    var body = JsonUtils.obj("docid", id);
    String path = switch (part) {
      case "permission" -> "";
      case "document" -> {
        if (p.containsKey("cursor")) body.put("cursor", JsonUtils.str(p, "cursor"));
        yield "/wedoc/document/get";
      }
      case "sheets" -> "/wedoc/spreadsheet/get_sheet_properties";
      case "range" -> {
        String sheet = JsonUtils.str(p, "sheet_id"), range = JsonUtils.str(p, "range");
        if (!sheet.matches("[A-Za-z0-9_-]{1,128}") || !range.matches("A[1-9][0-9]{0,6}:[A-Z]{1,3}[1-9][0-9]{0,6}"))
          throw GatewayException.invalid("工作表或单元格范围无效");
        body.put("sheet_id", sheet);
        body.put("range", range);
        yield "/wedoc/spreadsheet/get_sheet_range_data";
      }
      default -> throw GatewayException.invalid("不支持该读取方式");
    };
    // The application has broader privileges than the employee. Check every page, not just the first.
    var auth = call(c, "POST", "/wedoc/doc_get_auth", Map.of(), Map.of("docid", id), false, 10);
    if (!"0".equals(JsonUtils.str(auth, "errcode")) || !mayCopy(auth, user))
      return JsonUtils.obj("allowed", false);
    if (path.isEmpty()) return JsonUtils.obj("allowed", true);
    var reply = call(c, "POST", path, Map.of(), body, false, 15);
    if (!"0".equals(JsonUtils.str(reply, "errcode")))
      throw new GatewayException(502, "upstream_error", "企微文档返回格式异常", false);
    var result = JsonUtils.obj("allowed", true, "errcode", 0);
    for (String key : List.of("data", "properties", "grid_data", "content", "document", "doc_content", "has_more", "next_cursor")) {
      if (reply.containsKey(key)) result.put(key, reply.get(key));
    }
    return result;
  }

  private static boolean mayCopy(Map<String, Object> auth, String user) {
    boolean copy = Boolean.TRUE.equals(JsonUtils.map(auth.get("secure_setting")).get("enable_readonly_copy"));
    for (var key : List.of("doc_member_list", "co_auth_list")) {
      for (Object entry : JsonUtils.list(auth.get(key))) {
        var member = JsonUtils.map(entry);
        if (!user.equals(member.get("userid")) || JsonUtils.integer(member.get("type"), 1) != 1) continue;
        int role = JsonUtils.integer(member.get("auth"), 0);
        return role == 7 || role == 2 || (role == 1 && copy);
      }
    }
    return false;
  }

  private Object createDocument(Context c, Map<String, Object> p) {
    String user = JsonUtils.str(p, "admin_userid");
    String title = JsonUtils.str(p, "doc_name").strip();
    int type = JsonUtils.integer(p.get("doc_type"), 0);
    if (user.isBlank() || !user.equals(user.strip()) || title.isEmpty() || (type != 3 && type != 4))
      throw GatewayException.invalid("企微文档标题、类型或管理员无效");
    var result = call(c, "POST", "/wedoc/create_doc", Map.of(),
        JsonUtils.obj("doc_name", title, "doc_type", type, "admin_users", List.of(user)), false, 25);
    String id = JsonUtils.str(result, "docid"), url = JsonUtils.str(result, "url");
    if (!"0".equals(JsonUtils.str(result, "errcode")) || id.isBlank() || url.isBlank())
      throw new GatewayException(502, "upstream_error", "企微未返回有效的文档信息", false);
    return JsonUtils.obj("errcode", 0, "docid", id, "url", url);
  }

  /**
   * 微盘接口全部以应用身份调用，不再以成员为操作主体。
   * file_download 的 fileid 与 selected_ticket 必须且只能提供一个。
   */
  private Object wedrive(Context c, String action, Map<String, Object> p) {
    if (action.equals("file_list")) {
      var body =
          JsonUtils.obj(
              "spaceid", p.get("spaceid"),
              "fatherid", p.get("fatherid"),
              "sort_type", JsonUtils.integer(p.get("sort_type"), 1),
              "start", JsonUtils.integer(p.get("start"), 0),
              "limit", JsonUtils.integer(p.get("limit"), 100));
      return call(c, "POST", "/wedrive/file_list", Map.of(), body, false);
    }
    if (action.equals("file_download"))
      return call(
          c,
          "POST",
          "/wedrive/file_download",
          Map.of(),
          nonNull(JsonUtils.obj("fileid", p.get("fileid"), "selected_ticket", p.get("selected_ticket"))),
          false);
    throw GatewayException.config("未知微盘操作: " + action);
  }

  private static String meetingRoomAction(String key) {
    return switch (key) {
      case "portal_bot.rooms_list", "meeting_rooms.list" -> "rooms_list";
      case "portal_bot.room_bookings", "meeting_rooms.bookings" -> "room_bookings";
      case "portal_bot.room_book", "meeting_rooms.book" -> "room_book";
      case "portal_bot.room_cancel", "meeting_rooms.cancel" -> "room_cancel";
      default -> null;
    };
  }

  private Context meetingRoomContext(String system) {
    if (!Set.of("oa", "portal").contains(system))
      throw GatewayException.forbidden("此调用系统不能使用共享会议室应用");
    Context context = context(Map.of(), "oa");
    String secret = credentials.raw("WEWORK_MEETING_ROOM_SECRET");
    if (secret.isBlank()) return context;
    return new Context(context.app(), context.corp(), secret, "", 0, context.base(), context.headers());
  }

  private Context context(Map<String, Object> p, String system) {
    String requested = JsonUtils.str(p, "app").replace('-', '_');
    String selected = system.replace('-', '_');
    if (!requested.isBlank() && !requested.equals(selected))
      throw GatewayException.forbidden("不能使用其他系统的企业微信应用");
    String app = requested.isBlank() ? selected : requested;
    String prefix = "WEWORK_APP_" + app.toUpperCase(Locale.ROOT);
    String secret = credentials.resolve(prefix + "_SECRET", system);
    boolean dedicated = credentials.requiresDedicated("wecom", system);
    if (secret.isBlank()) {
      if (dedicated) throw GatewayException.config("缺少系统专属凭据: " + prefix + "_SECRET");
      app = "default";
      prefix = "WEWORK";
      secret = credentials.required(prefix + "_SECRET", system);
    }
    String corp = credentials.resolve(prefix + "_CORP_ID", system);
    if (corp.isBlank()) corp = credentials.required("WEWORK_CORP_ID", system);
    String contact = credentials.resolve(prefix + "_CONTACT_SECRET", system);
    if (contact.isBlank() && !dedicated) contact = credentials.resolve("WEWORK_CONTACT_SECRET", system);
    int agent = JsonUtils.integer(credentials.resolve(prefix + "_AGENT_ID", system), 0);
    return withTransport(system, app, corp, secret, contact, agent);
  }

  // 结构查询没有实时成员权限。专用绑定只供 department/list，不参与其他企微操作的凭据回退。
  private static boolean treeOnly(OperationDefinition op, String system) {
    return "marketing".equals(system) && "wecom.directory.list".equals(op.key());
  }

  private Context treeContext(String system) {
    return withTransport(system, system, credentials.required("WEWORK_DIRECTORY_TREE_CORP_ID", system),
        credentials.required("WEWORK_DIRECTORY_TREE_SECRET", system), "", 0);
  }

  private Object companyTree(Context context) {
    var rows = directoryRows(call(context, "GET", "/department/list", Map.of(), null, true).get("department"), true);
    var departments = new ArrayList<Map<String, Object>>();
    var parents = new HashMap<Integer, Integer>();
    for (Object row : rows) {
      var dept = JsonUtils.map(row);
      int id = JsonUtils.integer(dept.get("id"), -1);
      int parent = JsonUtils.integer(dept.get("parentid"), -1);
      if (id <= 0 || parent < 0 || (id == 1) != (parent == 0)
          || JsonUtils.str(dept, "name").isBlank() || parents.putIfAbsent(id, parent) != null)
        throw incompleteTree();
      departments.add(JsonUtils.obj("id", id, "name", dept.get("name"), "parent_id", parent));
    }
    if (!parents.containsKey(1)) throw incompleteTree();
    for (int id : parents.keySet()) {
      var seen = new HashSet<Integer>();
      while (id != 0) {
        if (!seen.add(id) || !parents.containsKey(id)) throw incompleteTree();
        id = parents.get(id);
      }
    }
    return JsonUtils.obj("mode", "department_tree", "app", context.app(),
        "departments", departments, "users", List.of(),
        "counts", JsonUtils.obj("departments", departments.size(), "users", 0),
        "completeness", JsonUtils.obj("departments", true, "users", false, "department_leaders", false));
  }

  private static GatewayException incompleteTree() {
    return new GatewayException(502, "upstream_error", "企微部门树缺失或层级不完整", true);
  }

  private Context withTransport(String system, String app, String corp, String secret, String contact, int agent) {
    String proxy = credentials.resolve("WEWORK_PROXY_TOKEN", system),
        base = "https://qyapi.weixin.qq.com/cgi-bin";
    if (!proxy.isBlank()) {
      base = credentials.resolve("WEWORK_PROXY_BASE", system);
      if (base.isBlank()) base = "https://erp-proxy.cyt.group/wxwork";
      base = base.replaceAll("/$", "") + "/cgi-bin";
    }
    return new Context(
        app,
        corp,
        secret,
        contact,
        agent,
        base,
        proxy.isBlank() ? Map.of() : Map.of("X-Proxy-Token", proxy));
  }

  private Map<String, Object> uploadMessageImage(Context c, Map<String, Object> p) {
    var image = WecomMessagePayloads.image(p);
    String boundary = "cyt-image-" + UUID.randomUUID().toString().replace("-", "");
    byte[] head =
        ("--"
                + boundary
                + "\r\nContent-Disposition: form-data; name=\"media\"; filename=\""
                + image.filename()
                + "\"\r\nContent-Type: "
                + image.contentType()
                + "\r\n\r\n")
            .getBytes(StandardCharsets.UTF_8);
    byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
    byte[] body = new byte[head.length + image.bytes().length + tail.length];
    System.arraycopy(head, 0, body, 0, head.length);
    System.arraycopy(image.bytes(), 0, body, head.length, image.bytes().length);
    System.arraycopy(tail, 0, body, head.length + image.bytes().length, tail.length);
    var headers = new LinkedHashMap<>(c.headers());
    headers.put("Content-Type", "multipart/form-data; boundary=" + boundary);
    for (int attempt = 0; attempt < 2; attempt++) {
      var response =
          JsonUtils.map(
              JsonUtils.parse(
                  new String(
                      http.raw(
                          "POST",
                          UpstreamHttp.query(
                              c.base() + "/media/upload",
                              JsonUtils.obj(
                                  "access_token", token(c, false, attempt > 0), "type", "image")),
                          headers,
                          body,
                          30,
                          null),
                      StandardCharsets.UTF_8)));
      if (attempt == 0 && Set.of("40014", "42001").contains(JsonUtils.str(response, "errcode")))
        continue;
      var checked = check(response);
      if (JsonUtils.str(checked, "media_id").isBlank())
        throw new GatewayException(502, "upstream_error", "企微素材响应缺少media_id", false);
      return checked;
    }
    throw GatewayException.config("企微素材令牌刷新失败");
  }

  private String token(Context c, boolean contact, boolean refresh) {
    String secret = contact && !c.contactSecret().isBlank() ? c.contactSecret() : c.secret();
    return cache.get(
        "wecom:" + c.corp() + ":" + secret,
        refresh,
        () ->
            check(
                http.object(
                    "GET",
                    UpstreamHttp.query(
                        c.base() + "/gettoken",
                        JsonUtils.obj("corpid", c.corp(), "corpsecret", secret)),
                    c.headers(),
                    null)));
  }

  private Map<String, Object> call(
      Context c,
      String method,
      String path,
      Map<String, Object> query,
      Object body,
      boolean contact) {
    return call(c, method, path, query, body, contact, 120);
  }

  private Map<String, Object> call(
      Context c,
      String method,
      String path,
      Map<String, Object> query,
      Object body,
      boolean contact,
      double timeout) {
    for (int attempt = 0; attempt < 2; attempt++) {
      var q = new LinkedHashMap<>(query);
      q.put("access_token", token(c, contact, attempt > 0));
      var r =
          JsonUtils.map(
              http.json(method, UpstreamHttp.query(c.base() + path, q), c.headers(), body, timeout));
      String code = JsonUtils.str(r, "errcode");
      if (attempt == 0 && Set.of("40014", "42001").contains(code)) continue;
      return check(r);
    }
    throw GatewayException.config("企微令牌刷新失败");
  }

  private Map<String, Object> check(Map<String, Object> r) {
    String code = JsonUtils.str(r, "errcode");
    if (!code.isBlank() && !code.equals("0"))
      throw new GatewayException(
              code.equals("45009") ? 429 : 502,
              code.equals("45009") ? "rate_limited" : "upstream_error",
              "企业微信业务调用失败",
              code.equals("45009"))
          .code("WECOM_" + code);
    return r;
  }

  private Map<String, Object> scheduleCreate(Context c, Map<String, Object> p) {
    var schedule = nonNull(p);
    schedule.remove("start_at");
    schedule.remove("end_at");
    schedule.remove("agentid");
    schedule.values().removeIf(v -> v instanceof List<?> l && l.isEmpty());
    var body = JsonUtils.obj("schedule", schedule);
    if (p.get("agentid") != null) body.put("agentid", p.get("agentid"));
    var result = call(c, "POST", "/oa/schedule/add", Map.of(), body, false);
    result.put("cal_id", p.get("cal_id"));
    result.put("summary", p.get("summary"));
    return result;
  }

  private Object schedules(Context c, String key, Map<String, Object> p) {
    boolean all = key.endsWith("list_all");
    int offset = JsonUtils.integer(p.get("offset"), 0),
        size = JsonUtils.integer(p.get("page_size"), JsonUtils.integer(p.get("limit"), 100));
    if (p.get("cursor") != null)
      try {
        offset =
            JsonUtils.integer(
                JsonUtils.read(
                        new String(
                            Base64.getUrlDecoder().decode(p.get("cursor").toString()),
                            StandardCharsets.UTF_8))
                    .get("offset"),
                offset);
      } catch (Exception ignored) {
      }
    List<Object> items = new ArrayList<>();
    int pages = 0, max = JsonUtils.integer(p.get("max_items"), 10000);
    while (true) {
      var r =
          call(
              c,
              "POST",
              "/oa/schedule/get_by_calendar",
              Map.of(),
              JsonUtils.obj("cal_id", p.get("cal_id"), "offset", offset, "limit", size),
              false);
      var raw = JsonUtils.list(r.get("schedule_list"));
      pages++;
      items.addAll(raw.stream().map(x -> scheduleView(JsonUtils.map(x))).toList());
      offset += raw.size();
      boolean more = !raw.isEmpty() && raw.size() >= size;
      if (!all) {
        String next =
            more
                ? Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(
                        JsonUtils.write(JsonUtils.obj("offset", offset))
                            .getBytes(StandardCharsets.UTF_8))
                : null;
        return JsonUtils.obj(
            "items",
            items,
            "page",
            JsonUtils.obj(
                "next_cursor", next, "has_more", more, "page_size", size, "count", items.size()),
            "schedule_list",
            raw);
      }
      if (items.size() > max) throw GatewayException.invalid("日程数量超过 max_items，请分批获取");
      if (!more) return JsonUtils.obj("items", items, "total", items.size(), "pages", pages);
    }
  }

  private void requireSearchAgent(Context c) {
    if (c.agent() <= 0) throw GatewayException.config("企业微信成员搜索需要配置自建应用的 AgentId");
  }

  private Object searchDirectoryUsers(Context c, Map<String, Object> p, String system) {
    String keyword = WecomMemberSearch.keyword(p);
    requireSearchAgent(c);
    boolean snapshot = usesMemberSearchSnapshot(system);
    var scope = readSearchScope(c, snapshot ? 5 : 120);
    if (scope.departments().isEmpty() && scope.directMembers().isEmpty()
        && scope.taggedMembers().isEmpty()) return JsonUtils.obj("users", List.of(), "total", 0);
    if (!snapshot) {
      return findDirectoryMembers(loadSearchDirectory(c, scope, system, keyword), scope, keyword);
    }
    String key = scope.key(searchCredential(c));
    var saved = searchSnapshots.read(system, key);
    if (saved == null || !saved.fresh())
      searchSnapshots.enqueue(system, key, () -> loadSearchDirectory(c, scope, system, null));
    if (saved == null) {
      var error = new GatewayException(
          503, "directory_warming", "企微通讯录正在同步，请稍后重试", true);
      error.retryAfter = 5;
      throw error;
    }
    return findDirectoryMembers(saved.directory(), scope, keyword);
  }

  private boolean usesMemberSearchSnapshot(String system) {
    return searchSnapshots != null && searchSnapshots.enabled(system);
  }

  public boolean refreshMemberSearchSnapshot(String system) {
    if (!usesMemberSearchSnapshot(system))
      throw GatewayException.config("当前系统未启用企微成员搜索快照");
    Context c = context(Map.of(), system);
    requireSearchAgent(c);
    var scope = readSearchScope(c, 8);
    String key = scope.key(searchCredential(c));
    searchSnapshots.refresh(system, key, () -> loadSearchDirectory(c, scope, system, null));
    return searchSnapshots.read(system, key) != null;
  }

  private SearchScope readSearchScope(Context c, double timeout) {
    // 只用自建应用凭据。通讯录同步 Secret 的权限范围可能更大。
    var scope = memberSearchGet(c, "/agent/get", Map.of("agentid", c.agent()), timeout);
    var tags = readDirectoryBatch(directoryIds(JsonUtils.at(scope, "allow_tags.tagid")),
        memberSearchTags, id -> memberSearchGet(c, "/tag/get", Map.of("tagid", id), timeout));
    Set<Integer> roots = new LinkedHashSet<>(directoryIds(JsonUtils.at(scope, "allow_partys.partyid")));
    tags.values().forEach(tag -> roots.addAll(directoryIds(tag.get("partylist"))));

    var departments = roots.isEmpty()
        ? List.of()
        : directoryRows(memberSearchGet(c, "/department/list", Map.of(), timeout).get("department"), true);
    Map<Integer, String> names = new LinkedHashMap<>();
    Map<Integer, List<Integer>> children = new HashMap<>();
    for (Object value : departments) {
      var department = JsonUtils.map(value);
      int id = JsonUtils.integer(department.get("id"), 0);
      if (id <= 0) continue;
      names.put(id, JsonUtils.str(department, "name"));
      children.computeIfAbsent(JsonUtils.integer(department.get("parentid"), 0),
          parent -> new ArrayList<>()).add(id);
    }
    // 可见的部门元数据不代表整个部门都被授权。只展开应用或标签明确授权的部门树。
    Set<Integer> departmentIds = new LinkedHashSet<>();
    Deque<Integer> pending = new ArrayDeque<>(roots);
    while (!pending.isEmpty()) {
      int id = pending.removeFirst();
      if (departmentIds.add(id)) pending.addAll(children.getOrDefault(id, List.of()));
    }
    names.keySet().retainAll(departmentIds);

    Set<String> directMembers = new LinkedHashSet<>();
    for (Object value : JsonUtils.list(JsonUtils.at(scope, "allow_userinfos.user"))) {
      String id = JsonUtils.str(JsonUtils.map(value), "userid");
      if (!id.isBlank()) directMembers.add(id);
    }
    Map<String, Set<String>> taggedMembers = new TreeMap<>();
    for (var tag : tags.values()) {
      for (Object value : JsonUtils.list(tag.get("userlist"))) {
        var user = JsonUtils.map(value);
        String id = JsonUtils.str(user, "userid");
        if (!id.isBlank())
          taggedMembers.computeIfAbsent(id, ignored -> new TreeSet<>()).add(JsonUtils.str(user, "name"));
      }
    }
    return new SearchScope(departmentIds, names, directMembers, taggedMembers);
  }

  private Directory loadSearchDirectory(Context c, SearchScope scope, String system, String keyword) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(150);
    double timeout = keyword == null ? 8 : 120;
    Map<Integer, String> names = new LinkedHashMap<>(scope.names());
    var departmentIds = scope.departments();
    var byDepartment = keyword == null
        ? fetchDepartmentMembers(c, departmentIds, deadline, timeout)
        : searchDepartmentMembers(c, system, departmentIds);
    List<Map<String, Object>> rows = new ArrayList<>();
    departmentIds.forEach(id -> {
      var result = byDepartment.get(id);
      if (result == null) names.remove(id);
      else rows.addAll(result);
    });
    var unnamed = byDepartment.entrySet().stream()
        .filter(entry -> entry.getValue() != null && names.getOrDefault(entry.getKey(), "").isBlank())
        .map(Map.Entry::getKey)
        .toList();
    readDirectoryBatch(unnamed, memberSearchPool, deadline, id -> {
      try {
        var result = memberSearchGet(c, "/department/get", Map.of("id", id), timeout);
        return JsonUtils.str(JsonUtils.map(result.get("department")), "name");
      } catch (GatewayException error) {
        if ("WECOM_60011".equals(error.code)) return "";
        throw error;
      }
    }).forEach((id, name) -> {
      if (!name.isBlank()) names.put(id, name);
    });
    names.values().removeIf(String::isBlank);

    var details = detailIds(scope, rows, keyword);
    var detailRows = readDirectoryBatch(details, memberSearchPool, deadline, id -> {
      try {
        return searchMemberRow(memberSearchGet(c, "/user/get", Map.of("userid", id), timeout));
      } catch (GatewayException error) {
        if ("WECOM_60111".equals(error.code)) return null;
        throw error;
      }
    });
    detailRows.values().removeIf(Objects::isNull);
    return new Directory(rows, detailRows, names);
  }

  private static Set<String> detailIds(
      SearchScope scope, List<Map<String, Object>> rows, String keyword) {
    Set<String> details = new LinkedHashSet<>(scope.directMembers());
    scope.taggedMembers().forEach((id, names) -> {
      if (keyword == null || names.stream().anyMatch(
          name -> name.isBlank() || WecomMemberSearch.matches(name, keyword))) details.add(id);
    });
    for (var row : rows) {
      if (!JsonUtils.str(row, "name").isBlank()) details.remove(JsonUtils.str(row, "userid"));
    }
    return details;
  }

  private static Object findDirectoryMembers(Directory directory, SearchScope scope, String keyword) {
    var rows = new ArrayList<>(directory.departmentMembers());
    detailIds(scope, rows, keyword).stream().map(directory.memberDetails()::get)
        .filter(Objects::nonNull).forEach(rows::add);
    var names = new HashMap<>(directory.departmentNames());
    names.replaceAll((id, saved) -> {
      String current = scope.names().getOrDefault(id, "");
      return current.isBlank() ? saved : current;
    });
    return WecomMemberSearch.find(keyword, rows, names);
  }

  private static String searchCredential(Context c) {
    return JsonUtils.sha(JsonUtils.write(
        List.of(c.corp(), c.agent(), c.base(), c.secret(), new TreeMap<>(c.headers()))));
  }

  private Map<Integer, List<Map<String, Object>>> searchDepartmentMembers(
      Context c, String system, Set<Integer> departmentIds) {
    if (departmentIds.isEmpty()) return Map.of();
    var key = new DepartmentSearchKey(system, searchCredential(c), Set.copyOf(departmentIds));
    var scan = new CompletableFuture<Map<Integer, List<Map<String, Object>>>>();
    CompletableFuture<Map<Integer, List<Map<String, Object>>>> existing;
    synchronized (departmentSearchCache) {
      long now = System.nanoTime();
      departmentSearchCache.values().removeIf(result -> now - result.expiresAt() >= 0);
      var cached = departmentSearchCache.get(key);
      if (cached != null) return cached.members();
      existing = departmentSearches.putIfAbsent(key, scan);
    }
    if (existing != null) {
      try {
        return existing.get();
      } catch (InterruptedException error) {
        Thread.currentThread().interrupt();
        throw new GatewayException(504, "upstream_timeout", "通讯录读取已中断", true);
      } catch (ExecutionException error) {
        if (error.getCause() instanceof RuntimeException cause) throw cause;
        if (error.getCause() instanceof Error cause) throw cause;
        throw new IllegalStateException(error.getCause());
      }
    }

    try {
      String sharedKey = JsonUtils.sha(JsonUtils.write(
          List.of(key.credential(), new TreeSet<>(key.departments()))));
      DepartmentMembers shared =
          searchSnapshots == null ? null : searchSnapshots.readDepartments(system, sharedKey);
      if (shared != null) {
        scan.complete(shared.members());
        return shared.members();
      }
      var members = fetchDepartmentMembers(c, departmentIds,
          System.nanoTime() + TimeUnit.SECONDS.toNanos(150), 120);
      Instant scannedAt = Instant.now();
      var result = new DepartmentSearchResult(members,
          System.nanoTime() + MEMBER_SEARCH_CACHE_TTL.toNanos());
      synchronized (departmentSearchCache) {
        if (departmentSearchCache.size() >= MEMBER_SEARCH_CACHE_SIZE)
          departmentSearchCache.pollFirstEntry();
        departmentSearchCache.put(key, result);
      }
      scan.complete(members);
      if (searchSnapshots != null)
        searchSnapshots.cacheDepartments(system, sharedKey, members, scannedAt);
      return result.members();
    } catch (RuntimeException | Error error) {
      scan.completeExceptionally(error);
      throw error;
    } finally {
      synchronized (departmentSearchCache) {
        departmentSearches.remove(key);
      }
    }
  }

  private Map<Integer, List<Map<String, Object>>> fetchDepartmentMembers(
      Context c, Set<Integer> departments, long deadline, double timeout) {
    return readDirectoryBatch(departments, memberSearchPool, deadline, id -> {
      try {
        var result = memberSearchGet(c, "/user/simplelist", Map.of("department_id", id), timeout);
        return directoryRows(result.get("userlist"), true).stream()
            .map(value -> searchMemberRow(JsonUtils.map(value))).toList();
      } catch (GatewayException error) {
        if ("WECOM_60011".equals(error.code)) return null;
        throw error;
      }
    });
  }

  private static Map<String, Object> searchMemberRow(Map<String, Object> row) {
    return JsonUtils.obj("userid", JsonUtils.str(row, "userid"), "name", JsonUtils.str(row, "name"),
        "department", directoryIds(row.get("department")));
  }

  private Map<String, Object> memberSearchGet(
      Context c, String path, Map<String, Object> query, double timeout) {
    for (int attempt = 0; ; attempt++) {
      try {
        return call(c, "GET", path, query, null, false, timeout);
      } catch (GatewayException error) {
        if (!"WECOM_45033".equals(error.code)) throw error;
        if (attempt == 2) {
          throw new GatewayException(429, "rate_limited", "企业微信通讯录并发受限，请稍后重试", true)
              .code(error.code);
        }
        try {
          Thread.sleep(250L << attempt);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new GatewayException(504, "upstream_timeout", "通讯录读取已中断", true);
        }
      }
    }
  }

  private static List<Integer> directoryIds(Object value) {
    return JsonUtils.list(value).stream()
        .map(id -> JsonUtils.integer(id, 0))
        .filter(id -> id > 0)
        .distinct()
        .toList();
  }

  private Object directory(Context c, String key, Map<String, Object> p) {
    boolean snapshot = key.equals("directory.list");
    Object departmentRows = call(c, "GET", "/department/list", Map.of(), null, true).get("department");
    var rawDepartments = directoryRows(departmentRows, snapshot).stream().map(JsonUtils::map).toList();
    Map<Integer, Map<String, Object>> byId = new LinkedHashMap<>();
    for (var d : rawDepartments) byId.put(JsonUtils.integer(d.get("id"), 0), d);
    Map<Integer, String> paths = new HashMap<>(), names = new HashMap<>();
    for (var d : rawDepartments) {
      int id = JsonUtils.integer(d.get("id"), 0);
      names.put(id, JsonUtils.str(d, "name"));
      paths.put(id, departmentPath(id, byId, new HashSet<>()));
    }
    Map<Integer, List<String>> leaders = snapshot
        ? departmentLeaders(c, byId, JsonUtils.bool(p.get("include_department_leaders")))
        : Map.of();
    List<Object> deptViews = rawDepartments.stream().map(d -> {
      int id = JsonUtils.integer(d.get("id"), 0);
      var department = JsonUtils.obj("id", d.get("id"), "name", d.get("name"), "parent_id", d.get("parentid"),
          "path", paths.get(id), "order", d.getOrDefault("order", 0));
      if (leaders.containsKey(id)) department.put("leader_userids", leaders.get(id));
      return (Object) department;
    }).toList();
    Set<Integer> wanted = new LinkedHashSet<>();
    for (Object id : JsonUtils.list(p.get("department_ids"))) wanted.add(JsonUtils.integer(id, 0));
    List<Object> missingPaths = new ArrayList<>(), resolved = new ArrayList<>();
    for (Object requested : JsonUtils.list(p.get("paths"))) {
      String path = requested.toString().replaceAll("^/+|/+$", "");
      var matches =
          paths.entrySet().stream()
              .filter(
                  e ->
                      e.getValue().equals(path)
                          || e.getValue().endsWith("/" + path)
                          || names.get(e.getKey()).equals(path))
              .toList();
      if (matches.size() != 1) missingPaths.add(requested);
      else {
        wanted.add(matches.getFirst().getKey());
        resolved.add(JsonUtils.obj("path", requested, "id", matches.getFirst().getKey()));
      }
    }
    if (key.equals("directory.departments")) {
      var selected =
          wanted.isEmpty() && JsonUtils.list(p.get("paths")).isEmpty()
              ? deptViews
              : deptViews.stream()
                  .filter(d -> wanted.contains(JsonUtils.integer(JsonUtils.map(d).get("id"), 0)))
                  .toList();
      var missing = wanted.stream().filter(i -> !byId.containsKey(i)).toList();
      return JsonUtils.obj(
          "departments",
          selected,
          "resolved_paths",
          resolved,
          "missing_departments",
          missing,
          "missing_paths",
          missingPaths,
          "counts",
          JsonUtils.obj(
              "departments",
              selected.size(),
              "missing",
              missing.size(),
              "missing_paths",
              missingPaths.size()),
          "app",
          c.app());
    }
    Map<String, Map<String, Object>> users = new LinkedHashMap<>();
    List<Object> missing = new ArrayList<>();
    Set<String> requestedIds = new LinkedHashSet<>();
    String mode = "contact_secret";
    if (p.get("userids") != null) {
      mode = "user_get";
      readDirectoryUsers(c, JsonUtils.list(p.get("userids")).stream().map(Object::toString).toList(),
          true, true, users, missing);
    } else {
      Set<String> detailIds = new LinkedHashSet<>();
      if (key.equals("directory.list")) wanted.add(JsonUtils.integer(p.get("department_id"), 1));
      for (int department : wanted) {
        var q =
            JsonUtils.obj(
                "department_id",
                department,
                "fetch_child",
                JsonUtils.integer(p.get("fetch_child"), 1));
        if (!c.contactSecret().isBlank()) {
          for (Object value : directoryRows(call(c, "GET", "/user/list", q, null, true).get("userlist"), snapshot)) {
            var user = JsonUtils.map(value);
            String id = JsonUtils.str(user, "userid");
            requestedIds.add(id);
            users.put(id, user);
          }
        } else {
          mode = "app_secret_simplelist";
          List<Object> simple;
          try {
            simple =
                directoryRows(call(c, "GET", "/user/simplelist", q, null, false).get("userlist"), snapshot);
          } catch (GatewayException e) {
            if (e.status == 429) throw e;
            simple = directoryRows(call(c, "GET", "/user/list", q, null, false).get("userlist"), snapshot);
            mode = "app_secret_user_list";
          }
          for (Object v : simple) {
            var u = JsonUtils.map(v);
            String id = JsonUtils.str(u, "userid");
            requestedIds.add(id);
            if ("app_secret_user_list".equals(mode)) users.put(id, u);
            else detailIds.add(id);
          }
        }
      }
      if (!detailIds.isEmpty()) readDirectoryUsers(c, new ArrayList<>(detailIds), false, false, users, missing);
    }
    List<Object> views = users.values().stream().map(u -> userView(u, names)).toList();
    var result =
        JsonUtils.obj(
            "users",
            views,
            "missing",
            missing,
            "missing_paths",
            missingPaths,
            "resolved_paths",
            resolved,
            "counts",
            JsonUtils.obj(
                "departments",
                deptViews.size(),
                "users",
                views.size(),
                "missing",
                missing.size(),
                "missing_paths",
                missingPaths.size()),
            "mode",
            mode,
            "app",
            c.app());
    if (snapshot) {
      result.put("departments", deptViews);
      boolean fullRoot = JsonUtils.integer(p.get("department_id"), 1) == 1
          && JsonUtils.integer(p.get("fetch_child"), 1) == 1;
      var failed = requestedIds.stream().filter(id -> !users.containsKey(id)).toList();
      boolean complete = fullRoot && !requestedIds.isEmpty() && !requestedIds.contains("")
          && missing.isEmpty() && missingPaths.isEmpty() && users.keySet().equals(requestedIds);
      result.put("completeness", JsonUtils.obj("departments", !deptViews.isEmpty() && byId.size() == deptViews.size(),
          "users", complete, "requested_users", requestedIds.size(), "returned_users", views.size(),
          "failed_userids", failed, "department_leaders", leaders.size() == byId.size()));
    }
    return result;
  }

  private Map<Integer, List<String>> departmentLeaders(Context c, Map<Integer, Map<String, Object>> departments,
      boolean fetchMissing) {
    Map<Integer, List<String>> known = new HashMap<>();
    departments.forEach((id, row) -> {
      var userids = leaderUserids(row.get("department_leader"));
      if (userids != null) known.put(id, userids);
    });
    if (!fetchMissing) return known;

    var missing = departments.keySet().stream().filter(id -> !known.containsKey(id)).toList();
    readDirectoryBatch(missing, memberSearchPool, id -> {
      try {
        var detail = JsonUtils.map(memberSearchGet(c, "/department/get", Map.of("id", id), 10).get("department"));
        return JsonUtils.integer(detail.get("id"), 0) == id ? leaderUserids(detail.get("department_leader")) : null;
      } catch (GatewayException error) {
        // 缺少权限或上游异常时保持未知，OA 继续保留上一份负责人名单。
        return null;
      }
    }).forEach((id, userids) -> {
      if (userids != null) known.put(id, userids);
    });
    return known;
  }

  private static List<String> leaderUserids(Object value) {
    if (!(value instanceof List<?> userids) || userids.stream().anyMatch(
        userid -> !(userid instanceof String id) || id.isBlank() || id.length() > 128)) return null;
    return userids.stream().map(String.class::cast).distinct().toList();
  }

  private static List<Object> directoryRows(Object value, boolean expectArray) {
    if (expectArray && !(value instanceof List<?>))
      throw new GatewayException(502, "upstream_error", "企微通讯录数据缺失", true);
    return JsonUtils.list(value);
  }

  /** 先读完全部详情再返回快照；失败、限流或超时均不返回半套通讯录。 */
  private void readDirectoryUsers(Context c, List<String> ids, boolean contact, boolean allowMissing,
      Map<String, Map<String, Object>> users, List<Object> missing) {
    if (ids.isEmpty()) return;
    token(c, contact, false); // 预热一次，避免冷启动时 20 个线程重复申请 token。
    readDirectoryBatch(new LinkedHashSet<>(ids), directoryPool, id -> {
      try {
        return call(c, "GET", "/user/get", JsonUtils.obj("userid", id), null, contact);
      } catch (GatewayException error) {
        if (allowMissing && "WECOM_60111".equals(error.code)) return null;
        throw error;
      }
    }).forEach((id, user) -> {
      if (user == null) missing.add(id);
      else users.put(JsonUtils.str(user, "userid"), user);
    });
  }

  private <K, V> Map<K, V> readDirectoryBatch(
      Collection<K> keys, ExecutorService pool, Function<K, V> load) {
    return readDirectoryBatch(keys, pool, System.nanoTime() + TimeUnit.SECONDS.toNanos(150), load);
  }

  private <K, V> Map<K, V> readDirectoryBatch(
      Collection<K> keys, ExecutorService pool, long deadline, Function<K, V> load) {
    record Entry<K, V>(K key, V value) {}
    CompletionService<Entry<K, V>> completed = new ExecutorCompletionService<>(pool);
    List<Future<Entry<K, V>>> futures = new ArrayList<>();
    Map<K, V> results = new HashMap<>();
    try {
      for (K key : keys) {
        futures.add(completed.submit(() -> new Entry<>(key, load.apply(key))));
      }
      for (int i = 0; i < futures.size(); i++) {
        var future = completed.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        if (future == null)
          throw new GatewayException(504, "upstream_timeout", "通讯录详情读取超时，未返回部分结果", true);
        var entry = future.get();
        results.put(entry.key(), entry.value());
      }
      // 维持请求顺序，只有全部成功才组装可返回的快照。
      Map<K, V> ordered = new LinkedHashMap<>();
      for (K key : keys) ordered.put(key, results.get(key));
      return ordered;
    } catch (InterruptedException error) {
      Thread.currentThread().interrupt();
      throw new GatewayException(504, "upstream_timeout", "通讯录读取已中断", true);
    } catch (ExecutionException error) {
      if (error.getCause() instanceof GatewayException gateway) throw gateway;
      throw new GatewayException(502, "upstream_error", "通讯录详情读取失败，未返回部分结果", false);
    } finally {
      futures.forEach(future -> { if (!future.isDone()) future.cancel(true); });
    }
  }

  private String departmentPath(
      int id, Map<Integer, Map<String, Object>> departments, Set<Integer> visited) {
    if (!visited.add(id)) throw new GatewayException(502, "upstream_error", "企微部门树存在循环", false);
    var d = departments.get(id);
    if (d == null) return "";
    int parent = JsonUtils.integer(d.get("parentid"), 0);
    String prefix = parent == 0 ? "" : departmentPath(parent, departments, visited);
    return prefix.isBlank() ? JsonUtils.str(d, "name") : prefix + "/" + JsonUtils.str(d, "name");
  }

  private Object userView(Map<String, Object> u, Map<Integer, String> names) {
    List<Object> ids = new ArrayList<>(JsonUtils.list(u.get("department")));
    Object main = u.get("main_department");
    if (main != null && ids.remove(main)) ids.addFirst(main);
    return JsonUtils.obj(
        "userid",
        JsonUtils.str(u, "userid"),
        "name",
        JsonUtils.str(u, "name"),
        "alias",
        JsonUtils.str(u, "alias"),
        "position",
        JsonUtils.str(u, "position"),
        "department_ids",
        ids,
        "main_department",
        main,
        "main_department_name",
        names.getOrDefault(JsonUtils.integer(main, 0), ""),
        "department_names",
        ids.stream()
            .map(id -> names.getOrDefault(JsonUtils.integer(id, 0), id.toString()))
            .toList(),
        "mobile",
        JsonUtils.str(u, "mobile"),
        "telephone",
        JsonUtils.str(u, "telephone"),
        "email",
        JsonUtils.str(u, "email"),
        "avatar",
        JsonUtils.str(u, "avatar"),
        "status",
        u.get("status"),
        "active",
        JsonUtils.integer(u.get("status"), 0) == 1);
  }

  private Map<String, Object> scheduleView(Map<String, Object> raw) {
    var view = new LinkedHashMap<>(raw);
    view.put("id", raw.get("schedule_id"));
    for (String t : List.of("start", "end"))
      if (raw.get(t + "_time") != null)
        view.put(
            t + "_at",
            Instant.ofEpochSecond(ParameterRules.epoch(raw.get(t + "_time")))
                .atOffset(ZoneOffset.ofHours(8))
                .toString());
    int status = JsonUtils.integer(raw.get("status"), 0);
    view.put("status_code", status);
    view.put(
        "status",
        switch (status) {
          case 0 -> "active";
          case 1 -> "cancelled";
          default -> "unknown";
        });
    view.put(
        "attendees",
        JsonUtils.list(raw.get("attendees")).stream()
            .map(
                x -> {
                  var a = JsonUtils.map(x);
                  int code = JsonUtils.integer(a.get("response_status"), 0);
                  return JsonUtils.obj(
                      "userid",
                      a.get("userid"),
                      "status_code",
                      code,
                      "status",
                      switch (code) {
                        case 0 -> "pending";
                        case 1 -> "tentative";
                        case 2 -> "accepted";
                        case 3 -> "accepted_once";
                        case 4 -> "declined";
                        default -> "unknown";
                      });
                })
            .toList());
    return view;
  }

  private static String joined(Object list) {
    return String.join("|", JsonUtils.list(list).stream().map(Object::toString).toList());
  }

  private static Map<String, Object> nonNull(Map<String, Object> p) {
    Map<String, Object> r = new LinkedHashMap<>();
    p.forEach(
        (k, v) -> {
          if (v != null) r.put(k, v);
        });
    return r;
  }
}
