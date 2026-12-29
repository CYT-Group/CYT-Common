-- 只补齐已启用客服系统的精确举证授权，保留既有拒绝、额度和其他系统权限。
INSERT INTO gateway_grant (system, operation_pattern, quota, granted_by, note)
SELECT
    caller.key,
    'paypal.disputes.submit_evidence',
    '15/min',
    'migration',
    '人工确认后向 PayPal 提交争议材料'
FROM gateway_system caller
WHERE caller.key = 'cs'
    AND caller.enabled
    AND NOT EXISTS (
        SELECT 1
        FROM gateway_grant policy
        WHERE policy.system = caller.key
            AND policy.effect = 'deny'
            AND policy.operation_pattern IN (
                '*', 'paypal.*', 'paypal.disputes.*',
                'paypal.disputes.submit_evidence', 'paypal.disputes.submit_evidence.*'
            )
    )
ON CONFLICT (system, operation_pattern) DO NOTHING;
