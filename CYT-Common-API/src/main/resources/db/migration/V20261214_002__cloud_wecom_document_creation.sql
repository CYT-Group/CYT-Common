-- Cloud's existing server-side document identity only needs the create operation.
INSERT INTO gateway_grant (system, operation_pattern, quota, granted_by, note)
SELECT 'cyt_cloud_tencent_prod', 'wecom.wedoc.create_doc', '60/min', 'migration', '畅韵云文档服务通过门户应用创建企微文档和表格'
WHERE EXISTS (SELECT 1 FROM gateway_system WHERE key = 'cyt_cloud_tencent_prod')
ON CONFLICT (system, operation_pattern) DO NOTHING;
