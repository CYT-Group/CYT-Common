package group.cyt.common.core.persistence;

import group.cyt.common.core.exception.GatewayException;
import group.cyt.common.core.util.JsonUtils;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 集中管理的 JDBC 持久化仓库。
 *
 * 负责动态配置、聚合查询、批量写入与后台审计落库，统一按 UTC 解释时间字段并对动态表名/列名做白名单校验。
 *
 * @author linjiapeng
 * @date 2026-11-06 11:18:57
 */
@Repository
public class GatewayStore {
  private static final TimeZone UTC_ZONE = TimeZone.getTimeZone("UTC");
  final JdbcTemplate jdbc;
  final TransactionTemplate tx;

  /**
   * 构造 JDBC 持久化仓库。
   *
   * @param jdbc Spring JDBC 模板
   * @param manager 事务管理器
   */
  public GatewayStore(JdbcTemplate jdbc, PlatformTransactionManager manager) {
    this.jdbc = jdbc;
    this.tx = new TransactionTemplate(manager);
  }

  /**
   * 在同一事务边界内执行回调，异常时自动回滚。
   *
   * @param work 事务内执行的业务逻辑
   * @param <T> 返回类型
   * @return 回调返回值
   */
  public <T> T atomic(Supplier<T> work) {
    return tx.execute(status -> work.get());
  }

  /**
   * 执行参数化查询并将结果转为小写列名 Map 列表，时间字段统一格式化为 UTC ISO-8601 字符串。
   *
   * @param sql 参数化 SQL 语句
   * @param args 绑定参数
   * @return 查询结果列表，无数据时返回空列表
   */
  public List<Map<String, Object>> rows(String sql, Object... args) {
    return jdbc.query(
        sql,
        (resultSet, rowNum) -> {
          Map<String, Object> row = new LinkedHashMap<>();
          var metaData = resultSet.getMetaData();
          for (int index = 1; index <= metaData.getColumnCount(); index++) {
            Object value = resultSet.getObject(index);
            if (value instanceof Timestamp) {
              value =
                  resultSet
                      .getTimestamp(index, Calendar.getInstance(UTC_ZONE))
                      .toInstant()
                      .toString();
            } else if (value instanceof LocalDateTime time) {
              value = time.toInstant(ZoneOffset.UTC).toString();
            } else if (value instanceof OffsetDateTime time) {
              value = time.toInstant().toString();
            }
            row.put(metaData.getColumnLabel(index).toLowerCase(Locale.ROOT), value);
          }
          return row;
        },
        args);
  }

  /**
   * 执行参数化查询并返回首行。
   *
   * @param sql 参数化 SQL 语句
   * @param args 绑定参数
   * @return 首行数据，无记录时返回 null
   */
  public Map<String, Object> one(String sql, Object... args) {
    var result = rows(sql, args);
    return result.isEmpty() ? null : result.getFirst();
  }

  /**
   * 执行参数化更新或删除语句。
   *
   * @param sql 参数化 SQL 语句
   * @param args 绑定参数
   * @return 受影响行数
   */
  public int update(String sql, Object... args) {
    return jdbc.update(sql, args);
  }

  /**
   * 执行单值计数查询。
   *
   * @param sql 返回单列整数的 SQL 语句
   * @param args 绑定参数
   * @return 计数值，空结果时返回 0
   */
  public long count(String sql, Object... args) {
    Long total = jdbc.queryForObject(sql, Long.class, args);
    return total == null ? 0L : total;
  }

  /**
   * 向指定表插入单行记录并返回自增主键。
   *
   * @param table 合法的小写下划线表名
   * @param fields 列名与值的有序映射
   * @return 生成的主键 ID，无自增主键时返回 0
   * @throws IllegalArgumentException 表名或列名不符合标识符白名单时抛出
   */
  public long insert(String table, Map<String, Object> fields) {
    validateIdentifier(table);
    fields.keySet().forEach(GatewayStore::validateIdentifier);
    String sql =
        "INSERT INTO "
            + table
            + " ("
            + String.join(",", fields.keySet())
            + ") VALUES ("
            + String.join(",", Collections.nCopies(fields.size(), "?"))
            + ")";
    KeyHolder keyHolder = new GeneratedKeyHolder();
    jdbc.update(
        connection -> {
          PreparedStatement statement = connection.prepareStatement(sql, new String[] {"id"});
          int parameterIndex = 1;
          for (Object value : fields.values()) {
            statement.setObject(parameterIndex++, value);
          }
          return statement;
        },
        keyHolder);
    Number key = keyHolder.getKey();
    return key == null ? 0L : key.longValue();
  }

  /**
   * 判断当前实例是否支持 JDBC 批量写入。
   *
   * 真实数据库实例返回 true；未显式打桩的单元测试 Mock 默认返回 false，以保持既有单行写入校验兼容。
   *
   * @return 是否支持批量写入
   */
  public boolean supportsBatch() {
    return jdbc != null;
  }

  /**
   * 按固定列清单批量写入多行记录，显著降低高频日志落库的数据库往返开销。
   *
   * @param table 合法的小写下划线表名
   * @param columns 固定列顺序清单
   * @param rows 待写入的行值数组列表
   * @throws IllegalArgumentException 表名或列名不符合标识符白名单时抛出
   */
  public void batchInsert(String table, List<String> columns, List<Object[]> rows) {
    if (rows == null || rows.isEmpty()) {
      return;
    }
    validateIdentifier(table);
    columns.forEach(GatewayStore::validateIdentifier);
    String sql =
        "INSERT INTO "
            + table
            + " ("
            + String.join(",", columns)
            + ") VALUES ("
            + String.join(",", Collections.nCopies(columns.size(), "?"))
            + ")";
    jdbc.batchUpdate(sql, rows);
  }

  /**
   * 按主键局部更新指定表的目标列。
   *
   * @param table 合法的小写下划线表名
   * @param id 主键 ID
   * @param fields 待更新的列名与值，空映射时不执行 SQL
   * @throws IllegalArgumentException 表名或列名不符合标识符白名单时抛出
   */
  public void edit(String table, long id, Map<String, Object> fields) {
    validateIdentifier(table);
    fields.keySet().forEach(GatewayStore::validateIdentifier);
    if (fields.isEmpty()) {
      return;
    }
    List<Object> arguments = new ArrayList<>(fields.values());
    arguments.add(id);
    String assignments =
        fields.keySet().stream()
            .map(column -> column + "=?")
            .reduce((left, right) -> left + "," + right)
            .orElseThrow();
    update("UPDATE " + table + " SET " + assignments + " WHERE id=?", arguments.toArray());
  }

  /**
   * 写入后台管理操作审计日志。
   *
   * @param actor 操作人标识
   * @param action 动作名称
   * @param target 操作对象标识
   * @param detail 可序列化的脱敏审计明细
   */
  public void audit(String actor, String action, String target, Object detail) {
    insert(
        "gateway_admin_audit",
        JsonUtils.obj(
            "actor", actor, "action", action, "target", target, "detail", JsonUtils.write(detail)));
  }

  /**
   * 返回当前 UTC 时间戳。
   *
   * @return 当前 UTC Timestamp
   */
  public static Timestamp now() {
    return Timestamp.from(Instant.now());
  }

  /**
   * 解析带时区的 ISO-8601 时间字符串为 Timestamp。
   *
   * @param value 时间文本，为空或空白时返回 null
   * @return 解析后的 Timestamp 或 null
   * @throws GatewayException 格式不符合带时区 ISO-8601 时抛出 422
   */
  public static Timestamp timestamp(Object value) {
    if (value == null || value.toString().isBlank()) {
      return null;
    }
    try {
      return Timestamp.from(Instant.parse(value.toString()));
    } catch (Exception error) {
      throw GatewayException.invalid("时间必须为带时区的 ISO 8601 格式");
    }
  }

  private static void validateIdentifier(String identifier) {
    if (!identifier.matches("[a-z_]+")) {
      throw new IllegalArgumentException("Invalid SQL identifier");
    }
  }
}
