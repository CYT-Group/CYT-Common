-- 仅为已有草稿运费试算权限的客服系统补充税费试算，沿用原额度，保留拒绝与已有配置。
INSERT INTO gateway_grant (system, operation_pattern, quota, expires_at, granted_by, note)
SELECT
    caller.key,
    'shopify.draft_orders.calculate',
    rates.quota,
    rates.expires_at,
    'migration',
    'Shopify 草稿税费与含税总额试算'
FROM gateway_system AS caller
-- [1:1] gateway_grant 按 system 和 operation_pattern 唯一
INNER JOIN gateway_grant AS rates
    ON rates.system = caller.key
    AND rates.operation_pattern = 'shopify.draft_orders.shipping_rates'
    AND rates.effect = 'allow'
    AND (rates.expires_at IS NULL OR rates.expires_at > CURRENT_TIMESTAMP)
WHERE caller.key = 'cs'
    AND caller.enabled
    AND NOT EXISTS (
        SELECT 1
        FROM gateway_grant AS policy
        WHERE policy.system = caller.key
            AND policy.effect = 'deny'
            AND policy.operation_pattern IN (
                '*', 'shopify.*', 'shopify.draft_orders.*', 'shopify.draft_orders.calculate',
                'shopify.draft_orders.calculate.*', 'shopify.draft_orders.shipping_rates.*'
            )
    )
ON CONFLICT (system, operation_pattern) DO NOTHING;
