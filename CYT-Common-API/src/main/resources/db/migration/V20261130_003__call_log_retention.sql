CREATE TABLE gateway_call_log_hourly (
  bucket_start TIMESTAMPTZ NOT NULL,
  system VARCHAR(32) NOT NULL,
  platform VARCHAR(32) NOT NULL,
  operation VARCHAR(128) NOT NULL,
  source VARCHAR(16) NOT NULL,
  error_type VARCHAR(32) NOT NULL,
  latency_bucket_ms INTEGER NOT NULL,
  calls BIGINT NOT NULL,
  errors BIGINT NOT NULL,
  latency_total_ms BIGINT NOT NULL,
  cost_usd DOUBLE PRECISION NOT NULL,
  PRIMARY KEY (bucket_start, system, platform, operation, source, error_type, latency_bucket_ms)
);

CREATE FUNCTION gateway_call_log_latency_bucket(ms INTEGER)
RETURNS INTEGER
LANGUAGE SQL IMMUTABLE STRICT PARALLEL SAFE
AS $$
  SELECT LEAST(2147483647, CASE
    WHEN ms < 1000 THEN ((GREATEST(ms, 0)::BIGINT + 24) / 25) * 25
    WHEN ms < 5000 THEN ((ms::BIGINT + 99) / 100) * 100
    WHEN ms < 30000 THEN ((ms::BIGINT + 499) / 500) * 500
    ELSE ((ms::BIGINT + 4999) / 5000) * 5000
  END)::INTEGER
$$;
