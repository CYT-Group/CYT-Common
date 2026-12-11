UPDATE gateway_grant
SET quota = '120/min'
WHERE system = 'drive'
  AND operation_pattern = 'nas.objects.list'
  AND effect = 'allow';
