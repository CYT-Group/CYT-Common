-- 仅为已启用的客服系统补齐速卖通只读权限，保留显式拒绝及已有配额。其他调用方单独授权。
INSERT INTO gateway_grant (system, operation_pattern, quota, granted_by, note)
SELECT caller.key,
       'aliexpresscs.resources.list',
       '60/min',
       'migration',
       '速卖通客服只读查询'
FROM gateway_system caller
WHERE caller.key = 'cs'
    AND caller.enabled
    AND NOT EXISTS (
        SELECT 1
        FROM gateway_grant policy
        WHERE policy.system = caller.key
            AND policy.effect = 'deny'
            AND policy.operation_pattern IN ('*', 'aliexpresscs.*', 'aliexpresscs.resources.*', 'aliexpresscs.resources.list')
    )
ON CONFLICT (system, operation_pattern) DO NOTHING;
