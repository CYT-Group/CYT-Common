INSERT INTO gateway_grant (system, operation_pattern, quota, granted_by, note)
SELECT key, 'wecom.wedoc.read_content', '120/min', 'migration', '按员工权限同步企微文档和表格'
FROM gateway_system WHERE key IN ('portal', 'cyt_cloud_tencent_prod')
ON CONFLICT (system, operation_pattern) DO NOTHING;
