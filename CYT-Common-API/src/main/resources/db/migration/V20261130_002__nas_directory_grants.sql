ALTER TABLE gateway_grant ADD COLUMN scope_bucket VARCHAR(63);
ALTER TABLE gateway_grant ADD COLUMN scope_prefix VARCHAR(500);
ALTER TABLE gateway_grant ADD CONSTRAINT gateway_grant_directory_scope CHECK (
    (effect <> 'scoped' OR (left(system, 7) = 'nasdir_' AND scope_bucket IS NOT NULL
        AND scope_prefix IS NOT NULL AND length(scope_prefix) > 1 AND right(scope_prefix, 1) = '/'))
    AND (left(system, 7) <> 'nasdir_' OR effect IN ('scoped', 'deny'))
);
