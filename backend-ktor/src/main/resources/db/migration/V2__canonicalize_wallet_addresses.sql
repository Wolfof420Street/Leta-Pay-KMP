-- V2__canonicalize_wallet_addresses.sql
-- Canonicalize historical wallet addresses to lowercase across all 8 backend tables.
-- Note: MigrationRunner enforces the Query 3 preserve-and-halt check before executing these updates.

UPDATE sessions
SET wallet_address = LOWER(wallet_address)
WHERE wallet_address <> LOWER(wallet_address);

UPDATE nonces
SET wallet_address = LOWER(wallet_address)
WHERE wallet_address <> LOWER(wallet_address);

UPDATE idempotency_keys
SET wallet_address = LOWER(wallet_address)
WHERE wallet_address <> LOWER(wallet_address);

UPDATE transactions
SET wallet_address = LOWER(wallet_address)
WHERE wallet_address <> LOWER(wallet_address);

UPDATE transactions
SET to_address = LOWER(to_address)
WHERE to_address <> LOWER(to_address);

UPDATE swap_quotes
SET wallet_address = LOWER(wallet_address)
WHERE wallet_address <> LOWER(wallet_address);

UPDATE staking_positions
SET wallet_address = LOWER(wallet_address)
WHERE wallet_address <> LOWER(wallet_address);

UPDATE device_tokens
SET wallet_address = LOWER(wallet_address)
WHERE wallet_address <> LOWER(wallet_address);

UPDATE pending_notifications
SET wallet_address = LOWER(wallet_address)
WHERE wallet_address <> LOWER(wallet_address);
