-- 生产环境不运行初始授权。仅为已启用的 CS 补齐 PayPal 争议操作，保留显式拒绝和既有配额。
INSERT INTO gateway_grant (system, operation_pattern, quota, granted_by, note)
SELECT caller.key, action.name, action.quota, 'migration', action.description
FROM gateway_system AS caller
-- [1:2] 每个客服系统只展开两个精确操作，不授予平台通配权限。
CROSS JOIN (VALUES
    ('paypal.disputes.document', '30/min', '下载争议买家材料'),
    ('paypal.disputes.send_message', '15/min', '人工确认后回复 PayPal 询问')
) AS action(name, quota, description)
WHERE caller.key = 'cs'
    AND caller.enabled
    AND NOT EXISTS (
        SELECT 1
        FROM gateway_grant AS policy
        WHERE policy.system = caller.key
            AND policy.effect = 'deny'
            AND policy.operation_pattern IN (
                '*', 'paypal.*', 'paypal.disputes.*', action.name, action.name || '.*'
            )
    )
ON CONFLICT (system, operation_pattern) DO NOTHING;
