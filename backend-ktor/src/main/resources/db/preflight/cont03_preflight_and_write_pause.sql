-- cont03_preflight_and_write_pause.sql
-- Operator read-only preflight queries and enforceable write-pause audit/isolation SQL (PostgreSQL 16).

-- ============================================================================
-- QUERY 1: Mixed-Case Wallet Counts Across All 8 Backend Tables (9 Checks)
-- ============================================================================
SELECT 'sessions' AS tbl, COUNT(*) AS mixed_case_rows FROM sessions WHERE wallet_address <> LOWER(wallet_address)
UNION ALL SELECT 'nonces', COUNT(*) FROM nonces WHERE wallet_address <> LOWER(wallet_address)
UNION ALL SELECT 'idempotency_keys', COUNT(*) FROM idempotency_keys WHERE wallet_address <> LOWER(wallet_address)
UNION ALL SELECT 'transactions.wallet_address', COUNT(*) FROM transactions WHERE wallet_address <> LOWER(wallet_address)
UNION ALL SELECT 'transactions.to_address', COUNT(*) FROM transactions WHERE to_address <> LOWER(to_address)
UNION ALL SELECT 'swap_quotes', COUNT(*) FROM swap_quotes WHERE wallet_address <> LOWER(wallet_address)
UNION ALL SELECT 'staking_positions', COUNT(*) FROM staking_positions WHERE wallet_address <> LOWER(wallet_address)
UNION ALL SELECT 'device_tokens', COUNT(*) FROM device_tokens WHERE wallet_address <> LOWER(wallet_address)
UNION ALL SELECT 'pending_notifications', COUNT(*) FROM pending_notifications WHERE wallet_address <> LOWER(wallet_address);

-- ============================================================================
-- QUERY 2: Summary of idempotency_keys Collision Groups
-- ============================================================================
WITH grouped AS (
    SELECT
        key,
        LOWER(wallet_address) AS canon_wallet,
        endpoint,
        COUNT(*) AS total_rows,
        COUNT(*) FILTER (WHERE expires_at <= (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT) AS expired_rows,
        COUNT(*) FILTER (WHERE expires_at >  (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT) AS unexpired_rows
    FROM idempotency_keys
    GROUP BY key, LOWER(wallet_address), endpoint
    HAVING COUNT(*) > 1
)
SELECT
    COUNT(*) AS total_collision_groups,
    COUNT(*) FILTER (WHERE unexpired_rows = 0) AS expired_only_groups,
    COUNT(*) FILTER (WHERE expired_rows > 0 AND unexpired_rows > 0) AS mixed_expiry_groups,
    COUNT(*) FILTER (WHERE expired_rows = 0 AND unexpired_rows > 0) AS unexpired_only_groups,
    COALESCE(SUM(total_rows - 1), 0) AS extra_rows
FROM grouped;

-- ============================================================================
-- QUERY 3: Independent Multi-Dimensional Classification (Redacted)
-- ============================================================================
SELECT
    LEFT(ENCODE(SHA256(CONVERT_TO(key, 'UTF8')), 'hex'), 12) AS key_digest,
    LEFT(ENCODE(SHA256(CONVERT_TO(LOWER(wallet_address), 'UTF8')), 'hex'), 12) AS wallet_digest,
    endpoint,
    COUNT(*) AS total_rows,
    COUNT(*) FILTER (WHERE expires_at <= (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT) AS expired_rows,
    COUNT(*) FILTER (WHERE expires_at >  (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT) AS unexpired_rows,
    (COUNT(*) FILTER (WHERE expires_at <= (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT) > 0
     AND COUNT(*) FILTER (WHERE expires_at > (EXTRACT(EPOCH FROM NOW()) * 1000)::BIGINT) > 0) AS is_mixed_expiry,
    COUNT(*) FILTER (WHERE request_hash IS NULL) AS null_request_hash_rows,
    COUNT(*) FILTER (WHERE request_hash IS NOT NULL) AS non_null_request_hash_rows,
    COUNT(DISTINCT request_hash) AS distinct_non_null_request_hashes,
    (COUNT(*) FILTER (WHERE request_hash IS NOT NULL) = 0) AS is_all_null_request_hash,
    (COUNT(*) FILTER (WHERE request_hash IS NULL) > 0
     AND COUNT(*) FILTER (WHERE request_hash IS NOT NULL) > 0) AS is_mixed_null_and_non_null_hash,
    (COUNT(*) FILTER (WHERE request_hash IS NULL) = 0 AND COUNT(DISTINCT request_hash) = 1) AS has_identical_non_null_hashes,
    (COUNT(DISTINCT request_hash) > 1) AS has_differing_non_null_hashes,
    COUNT(*) FILTER (WHERE response_snapshot IS NULL) AS pending_rows,
    COUNT(*) FILTER (WHERE response_snapshot IS NOT NULL) AS completed_rows,
    (COUNT(*) FILTER (WHERE response_snapshot IS NULL) > 0
     AND COUNT(*) FILTER (WHERE response_snapshot IS NOT NULL) > 0) AS has_pending_and_completed,
    COUNT(*) FILTER (WHERE response_snapshot IS NULL AND response_status IS NOT NULL) AS pending_with_non_null_status_rows,
    COUNT(*) FILTER (WHERE response_snapshot IS NOT NULL AND response_status IS NULL) AS completed_with_null_status_rows,
    COUNT(*) FILTER (WHERE response_status IS NULL) AS null_status_rows,
    COUNT(DISTINCT response_status) AS distinct_non_null_statuses,
    COUNT(*) FILTER (WHERE response_snapshot IS NULL) AS null_snapshot_rows,
    COUNT(DISTINCT CASE WHEN response_snapshot IS NOT NULL THEN SHA256(CONVERT_TO(response_snapshot, 'UTF8')) END) AS distinct_non_null_snapshot_digests
FROM idempotency_keys
GROUP BY key, LOWER(wallet_address), endpoint
HAVING COUNT(*) > 1
    OR COUNT(*) FILTER (WHERE response_snapshot IS NULL AND response_status IS NOT NULL) > 0
    OR COUNT(*) FILTER (WHERE response_snapshot IS NOT NULL AND response_status IS NULL) > 0;

-- ============================================================================
-- WRITE-PAUSE PRIVILEGE AUDIT (Non-migrator roles, inheritance, ownership)
-- ============================================================================
WITH RECURSIVE role_tree AS (
    SELECT m.member, m.roleid
    FROM pg_auth_members m
    UNION
    SELECT rt.member, m.roleid
    FROM role_tree rt
    JOIN pg_auth_members m ON rt.roleid = m.member
)
SELECT r.rolname, r.rolcanlogin, r.rolsuper, r.rolbypassrls,
       pg_get_userbyid(d.datdba) AS db_owner,
       EXISTS (
           SELECT 1 FROM role_tree rt
           JOIN pg_roles gr ON rt.roleid = gr.oid
           WHERE rt.member = r.oid AND gr.rolname = 'migrator'
       ) AS inherits_migrator
FROM pg_roles r
CROSS JOIN pg_database d
WHERE d.datname = current_database()
  AND r.rolname NOT LIKE 'pg_%'
  AND r.rolname <> 'migrator';

SELECT tablename, tableowner FROM pg_tables WHERE schemaname = 'public';
SELECT nspname, pg_get_userbyid(nspowner) AS schema_owner FROM pg_namespace WHERE nspname = 'public';
SELECT sequencename, sequenceowner FROM pg_sequences WHERE schemaname = 'public';

-- ============================================================================
-- WRITE-PAUSE ENFORCEMENT (Executed by DBA/migrator during maintenance window)
-- ============================================================================
-- REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON ALL TABLES IN SCHEMA public FROM app_user, PUBLIC;
-- ALTER ROLE app_user NOLOGIN;
-- SELECT pg_terminate_backend(pid)
-- FROM pg_stat_activity
-- WHERE datname = current_database() AND usename <> 'migrator' AND pid <> pg_backend_pid();

-- Verify zero write-capable privileges remain on app_user:
SELECT table_name,
       has_table_privilege('app_user', quote_ident(table_name), 'INSERT') AS can_insert,
       has_table_privilege('app_user', quote_ident(table_name), 'UPDATE') AS can_update,
       has_table_privilege('app_user', quote_ident(table_name), 'DELETE') AS can_delete
FROM information_schema.tables
WHERE table_schema = 'public';

-- ============================================================================
-- PRIVILEGE RESTORATION (Only after post-migration Query 1 = 0)
-- ============================================================================
-- GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO app_user;
-- ALTER ROLE app_user LOGIN;
