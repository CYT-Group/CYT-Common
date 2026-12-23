-- 背景：2026-12-21 GCP 健康日报显示 cyt-common 日请求量达 129,181 次，cyt-db-primary CPU 峰值 80%、
-- cyt-db-read 磁盘使用率达 78.6%–81.1%。gateway_call_log 存在两个被复合索引左前缀完全覆盖的冗余单列索引
-- （ix_calllog_system 已被 ix_calls_system_time 覆盖，ix_calllog_platform 已被 ix_calls_platform_time 覆盖），
-- 持续造成写入放大与索引体积膨胀；gateway_idempotency 缺少 created_at 索引，不利于后续按时间归档清理。
-- 影响：删除两个冗余索引降低每次调用日志写入的 B-Tree 维护成本和磁盘占用；新增幂等表时间索引支持按时间范围清理。

DROP INDEX IF EXISTS ix_calllog_system;
DROP INDEX IF EXISTS ix_calllog_platform;

CREATE INDEX IF NOT EXISTS ix_idempotency_created_at
  ON gateway_idempotency (created_at);
