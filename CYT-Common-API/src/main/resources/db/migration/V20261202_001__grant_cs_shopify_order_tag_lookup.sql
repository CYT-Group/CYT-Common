INSERT INTO gateway_grant (system, operation_pattern, quota, granted_by, note)
SELECT 'cs', 'shopify.orders.tags', '120/min', 'migration', '查询店铺订单标签'
WHERE EXISTS (SELECT 1 FROM gateway_system WHERE key = 'cs')
ON CONFLICT (system, operation_pattern) DO NOTHING;
