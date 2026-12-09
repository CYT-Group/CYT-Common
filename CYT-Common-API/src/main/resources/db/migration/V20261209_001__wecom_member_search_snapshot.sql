CREATE TABLE gateway_wecom_member_search_snapshot (
    env VARCHAR(40) NOT NULL,
    system VARCHAR(64) NOT NULL,
    scope_key VARCHAR(64),
    payload TEXT,
    refreshed_at TIMESTAMP WITH TIME ZONE,
    lease VARCHAR(36),
    lease_until TIMESTAMP WITH TIME ZONE,
    PRIMARY KEY (env, system)
);
