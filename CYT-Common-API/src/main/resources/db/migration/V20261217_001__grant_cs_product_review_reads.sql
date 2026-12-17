-- Match the two read-only CS grants seeded by CatalogDefaults for new environments.
-- Leave explicit restrictions and existing quotas untouched.
INSERT INTO gateway_grant (system, operation_pattern, quota, granted_by, note)
SELECT caller.key, operation.name, '30/min', 'migration', operation.description
FROM gateway_system AS caller
-- [1:N] Expand the single enabled CS system into its two default product review reads.
CROSS JOIN (VALUES
    ('lingxing.product_reviews.list', '领星 Amazon 产品评价只读同步'),
    ('aliexpress.reviews.list', '速卖通产品评价只读同步')
) AS operation(name, description)
WHERE caller.key = 'cs' AND caller.enabled
  AND NOT EXISTS (
      SELECT 1 FROM gateway_grant AS policy WHERE policy.system = caller.key
        AND policy.effect = 'deny'
        AND (policy.operation_pattern = operation.name OR policy.operation_pattern = '*'
             OR (right(policy.operation_pattern, 2) = '.*'
                 AND starts_with(operation.name, left(policy.operation_pattern, -1))))
  )
ON CONFLICT (system, operation_pattern) DO NOTHING;
