package group.cyt.common.module.system.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.persistence.GatewayCache;
import group.cyt.common.core.persistence.GatewayStore;
import group.cyt.common.core.util.JsonUtils;
import group.cyt.common.module.system.mapper.GatewaySystemMapper;
import group.cyt.common.module.system.model.GatewaySystem;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 调用方系统与 API Key 管理服务。
 *
 * 负责调用方系统的注册、启停以及调用密钥的签发、吊销与清理，并在每次写操作时主动失效网关短期缓存。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@Service
public class SystemService {
  private final GatewaySystemMapper mapper;
  private final GatewayStore store;
  private final GatewayCache cache;

  /**
   * 构造系统管理服务（禁用配置缓存，供独立单元测试使用）。
   *
   * @param mapper 系统表 MyBatis-Plus Mapper
   * @param store JDBC 持久化仓库
   */
  public SystemService(GatewaySystemMapper mapper, GatewayStore store) {
    this(mapper, store, GatewayCache.disabled());
  }

  /**
   * Spring 注入构造函数，启用写后缓存失效。
   *
   * @param mapper 系统表 MyBatis-Plus Mapper
   * @param store JDBC 持久化仓库
   * @param cache 网关短期配置缓存
   */
  @Autowired
  public SystemService(GatewaySystemMapper mapper, GatewayStore store, GatewayCache cache) {
    this.mapper = mapper;
    this.store = store;
    this.cache = cache == null ? GatewayCache.disabled() : cache;
  }

  /**
   * 查询全部调用方系统及其密钥数、最近使用时间和授权规则数。
   *
   * @return 按主键升序排列的系统概览列表，无数据时返回空列表
   */
  public List<Map<String, Object>> list() {
    var systems =
        mapper.selectList(new LambdaQueryWrapper<GatewaySystem>().orderByAsc(GatewaySystem::getId));
    if (systems.isEmpty()) {
      return List.of();
    }
    // 批量按 system 汇总密钥与授权统计，避免逐系统循环查询产生 N+1。
    Map<String, Map<String, Object>> keysBySystem = new HashMap<>();
    for (var row :
        store.rows(
            "SELECT system, COUNT(*) AS n, MAX(last_used_at) AS last_used "
                + "FROM gateway_system_apikey WHERE revoked=false GROUP BY system")) {
      keysBySystem.put(JsonUtils.str(row, "system"), row);
    }
    Map<String, Long> grantsBySystem = new HashMap<>();
    for (var row : store.rows("SELECT system, COUNT(*) AS n FROM gateway_grant GROUP BY system")) {
      grantsBySystem.put(JsonUtils.str(row, "system"), ((Number) row.get("n")).longValue());
    }
    return systems.stream()
        .map(
            system -> {
              var keySummary = keysBySystem.get(system.getKey());
              return JsonUtils.obj(
                  "id",
                  system.getId(),
                  "key",
                  system.getKey(),
                  "display_name",
                  system.getDisplayName(),
                  "description",
                  system.getDescription(),
                  "enabled",
                  system.getEnabled(),
                  "created_at",
                  system.getCreatedAt().toInstant().toString(),
                  "grant_count",
                  grantsBySystem.getOrDefault(system.getKey(), 0L),
                  "apikey_count",
                  keySummary == null ? 0L : keySummary.get("n"),
                  "last_key_used_at",
                  keySummary == null ? null : keySummary.get("last_used"));
            })
        .toList();
  }

  /**
   * 注册新的调用方系统并记录审计日志。
   *
   * @param key 系统唯一标识
   * @param displayName 展示名称
   * @param description 用途说明
   * @param actor 操作人标识
   * @return 新建系统主键 ID
   */
  @Transactional(rollbackFor = Throwable.class)
  public long create(String key, String displayName, String description, String actor) {
    var row = new GatewaySystem();
    row.setKey(key);
    row.setDisplayName(displayName);
    row.setDescription(description);
    row.setEnabled(true);
    row.setCreatedAt(OffsetDateTime.now(ZoneOffset.UTC));
    mapper.insert(row);
    cache.invalidateSystem(key);
    store.audit(actor, "system_create", key, Map.of());
    return row.getId();
  }

  /**
   * 切换指定系统的启用或停用状态，并立即失效系统缓存。
   *
   * @param key 系统标识
   * @param actor 操作人标识
   * @return 切换后的启用状态
   * @throws GatewayException 系统不存在时抛出 404
   */
  @Transactional(rollbackFor = Throwable.class)
  public boolean toggle(String key, String actor) {
    var row =
        mapper.selectOne(new LambdaQueryWrapper<GatewaySystem>().eq(GatewaySystem::getKey, key));
    if (row == null) {
      throw GatewayException.missing("系统不存在");
    }
    row.setEnabled(!row.getEnabled());
    mapper.updateById(row);
    cache.invalidateSystem(key);
    store.audit(actor, "system_toggle", key, JsonUtils.obj("enabled", row.getEnabled()));
    return row.getEnabled();
  }

  /**
   * 查询指定系统的 API Key 元数据列表（不包含密钥哈希与明文）。
   *
   * @param system 系统标识
   * @return 按主键倒序排列的密钥元数据列表
   */
  public List<Map<String, Object>> keys(String system) {
    return store.rows(
        "SELECT id,system,name,prefix,revoked,created_at,last_used_at "
            + "FROM gateway_system_apikey WHERE system=? ORDER BY id DESC",
        system);
  }

  /**
   * 为指定系统生成新的 API Key，库中仅持久化前缀与 SHA-256 哈希，明文仅本次返回。
   *
   * @param system 系统标识
   * @param name 密钥名称
   * @param actor 操作人标识
   * @return 包含主键、前缀与一次性明文密钥的响应对象
   * @throws GatewayException 系统不存在时抛出 404
   */
  @Transactional(rollbackFor = Throwable.class)
  public Object createKey(String system, String name, String actor) {
    if (store.one("SELECT id FROM gateway_system WHERE key=?", system) == null) {
      throw GatewayException.missing("系统不存在");
    }
    String prefix =
        HexFormat.of()
            .formatHex(Base64.getUrlDecoder().decode(JsonUtils.random(6)))
            .substring(0, 8);
    String secret = JsonUtils.random(32);
    long id =
        store.insert(
            "gateway_system_apikey",
            JsonUtils.obj(
                "system",
                system,
                "name",
                name,
                "prefix",
                prefix,
                "secret_hash",
                JsonUtils.sha(secret)));
    cache.invalidateApiKey(prefix);
    store.audit(actor, "apikey_create", system, JsonUtils.obj("id", id, "prefix", prefix));
    String fullKey = "cyt_" + prefix + "_" + secret;
    return JsonUtils.obj("ok", true, "id", id, "key", fullKey, "prefix", prefix, "api_key", fullKey);
  }

  /**
   * 吊销指定主键的 API Key，并立即清空 API Key 缓存确保吊销即时生效。
   *
   * @param id API Key 主键
   * @param actor 操作人标识
   * @throws GatewayException 密钥不存在时抛出 404
   */
  @Transactional(rollbackFor = Throwable.class)
  public void revokeKey(long id, String actor) {
    if (store.update("UPDATE gateway_system_apikey SET revoked=true WHERE id=?", id) == 0) {
      throw GatewayException.missing("API Key 不存在");
    }
    cache.invalidateApiKeys();
    store.audit(actor, "apikey_revoke", Long.toString(id), Map.of());
  }

  /**
   * 物理删除已吊销的 API Key 记录，未吊销密钥拒绝直接删除。
   *
   * @param system 系统标识
   * @param id API Key 主键
   * @param actor 操作人标识
   * @throws GatewayException 密钥不存在抛出 404，未先吊销抛出 409
   */
  @Transactional(rollbackFor = Throwable.class)
  public void deleteRevokedKey(String system, long id, String actor) {
    var deleted =
        store.one(
            "DELETE FROM gateway_system_apikey WHERE system=? AND id=? AND revoked=true RETURNING prefix",
            system,
            id);
    if (deleted == null) {
      if (store.one("SELECT id FROM gateway_system_apikey WHERE system=? AND id=?", system, id)
          == null) {
        throw GatewayException.missing("API Key 不存在");
      }
      throw new GatewayException(409, "key_must_be_revoked", "请先吊销密钥，再删除", false);
    }
    cache.invalidateApiKey(JsonUtils.str(deleted, "prefix"));
    store.audit(
        actor, "apikey_delete", system, JsonUtils.obj("id", id, "prefix", deleted.get("prefix")));
  }
}
