WITH sample(payload) AS (
    VALUES ('{
        "from": "2026-11-01T00:00:00+08:00",
        "to": "2026-11-02T00:00:00+08:00",
        "platforms": ["shopify", "tiktok"],
        "cursor": 12842,
        "limit": 50
    }'::jsonb)
)
UPDATE gateway_custom_api AS api
SET params_schema_json = (
    SELECT jsonb_agg(
        CASE
            WHEN sample.payload ? (param.value->>'name') AND NOT (param.value ? 'example')
            THEN param.value || jsonb_build_object('example', sample.payload->(param.value->>'name'))
            ELSE param.value
        END
        ORDER BY param.position
    )::text
    FROM jsonb_array_elements(api.params_schema_json::jsonb) WITH ORDINALITY AS param(value, position)
)
FROM sample
WHERE api.key = 'cs.rma.list'
  AND api.module_key = 'cs'
  AND api.path = '/api/cs/rma/external/list'
  AND jsonb_array_length(api.params_schema_json::jsonb) > 0;
