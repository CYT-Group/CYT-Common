-- Existing installations do not re-run CatalogDefaults. Preserve explicit restrictions.
INSERT INTO gateway_grant (system, operation_pattern, quota, granted_by, note)
SELECT 'portal', 'wecom.wedoc.create_doc', '60/min', 'migration', '畅韵云创建企微文档和表格'
WHERE EXISTS (SELECT 1 FROM gateway_system WHERE key = 'portal')
ON CONFLICT (system, operation_pattern) DO NOTHING;
