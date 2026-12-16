INSERT INTO gateway_grant (system, operation_pattern, quota, granted_by, note)
SELECT system.key, operation.name, '60/min', 'migration', '门户与 OA 共用企业微信会议室'
FROM gateway_system system
CROSS JOIN (VALUES
  ('wecom.portal_bot.rooms_list'),
  ('wecom.portal_bot.room_bookings'),
  ('wecom.portal_bot.room_book'),
  ('wecom.portal_bot.room_cancel')
) operation(name)
WHERE system.key IN ('oa', 'portal')
ON CONFLICT (system, operation_pattern) DO NOTHING;
