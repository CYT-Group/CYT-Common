INSERT INTO gateway_grant (system, operation_pattern, quota, granted_by, note)
SELECT 'cs', 'shopify.disputes.list', '90/min', 'migration', 'Shopify Payments 拒付同步'
WHERE EXISTS (SELECT 1 FROM gateway_system WHERE key = 'cs')
ON CONFLICT (system, operation_pattern) DO NOTHING;
