-- V1__baseline_schema.sql
-- Baseline PostgreSQL 16 schema matching Tables.kt

CREATE TABLE sessions (
    id VARCHAR(36) PRIMARY KEY,
    wallet_address VARCHAR(42) NOT NULL,
    refresh_token_selector VARCHAR(36) NOT NULL,
    refresh_token_hash TEXT NOT NULL,
    family_id VARCHAR(36) NOT NULL,
    device_fingerprint TEXT NULL,
    expires_at BIGINT NOT NULL,
    revoked_at BIGINT NULL
);
CREATE INDEX sessions_wallet_address ON sessions (wallet_address);
CREATE UNIQUE INDEX sessions_refresh_token_selector ON sessions (refresh_token_selector);
CREATE INDEX sessions_family_id ON sessions (family_id);

CREATE TABLE nonces (
    nonce VARCHAR(36) PRIMARY KEY,
    wallet_address VARCHAR(42) NOT NULL,
    expires_at BIGINT NOT NULL,
    used_at BIGINT NULL
);
ALTER TABLE nonces ADD CONSTRAINT nonces_nonce_unique UNIQUE (nonce);
CREATE INDEX nonces_expires_at ON nonces (expires_at);

CREATE TABLE idempotency_keys (
    key VARCHAR(36) NOT NULL,
    wallet_address VARCHAR(42) NOT NULL,
    endpoint VARCHAR(200) NOT NULL,
    request_hash VARCHAR(64) NULL,
    response_snapshot TEXT NULL,
    response_status INTEGER NULL,
    created_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL,
    PRIMARY KEY (key, wallet_address, endpoint)
);

CREATE TABLE transactions (
    tx_hash VARCHAR(66) PRIMARY KEY,
    wallet_address VARCHAR(42) NOT NULL,
    to_address VARCHAR(42) NOT NULL,
    status VARCHAR(40) NOT NULL,
    signed_tx TEXT NOT NULL,
    notification_type VARCHAR(30) NOT NULL DEFAULT 'TX_CONFIRMED',
    asset VARCHAR(20) NOT NULL DEFAULT 'ETH',
    amount VARCHAR(80) NOT NULL DEFAULT '0',
    chain_id BIGINT NOT NULL DEFAULT 1,
    created_at BIGINT NOT NULL
);
CREATE INDEX transactions_wallet_address ON transactions (wallet_address);
CREATE INDEX transactions_created_at ON transactions (created_at);

CREATE TABLE swap_quotes (
    quote_id VARCHAR(64) PRIMARY KEY,
    wallet_address VARCHAR(42) NOT NULL,
    from_asset VARCHAR(20) NOT NULL,
    to_asset VARCHAR(20) NOT NULL,
    from_amount VARCHAR(80) NOT NULL,
    to_amount VARCHAR(80) NOT NULL,
    rate VARCHAR(80) NOT NULL,
    price_impact_bps INTEGER NOT NULL,
    estimated_fee_usd VARCHAR(40) NOT NULL,
    expires_at BIGINT NOT NULL,
    calldata TEXT NOT NULL,
    chain_id BIGINT NOT NULL
);
CREATE INDEX swap_quotes_wallet_address ON swap_quotes (wallet_address);
CREATE INDEX swap_quotes_expires_at ON swap_quotes (expires_at);

CREATE TABLE staking_positions (
    position_id VARCHAR(64) PRIMARY KEY,
    opportunity_id VARCHAR(64) NOT NULL,
    wallet_address VARCHAR(42) NOT NULL,
    staked_amount VARCHAR(80) NOT NULL,
    current_value VARCHAR(80) NOT NULL,
    current_value_usd VARCHAR(80) NOT NULL,
    accrued_rewards VARCHAR(80) NOT NULL,
    status VARCHAR(40) NOT NULL,
    chain_id BIGINT NOT NULL,
    created_at BIGINT NOT NULL
);
CREATE INDEX staking_positions_opportunity_id ON staking_positions (opportunity_id);
CREATE INDEX staking_positions_wallet_address ON staking_positions (wallet_address);
CREATE INDEX staking_positions_created_at ON staking_positions (created_at);

CREATE TABLE device_tokens (
    id VARCHAR(36) PRIMARY KEY,
    wallet_address VARCHAR(42) NOT NULL,
    fcm_token TEXT NOT NULL,
    platform VARCHAR(10) NOT NULL,
    updated_at BIGINT NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE
);
CREATE INDEX device_tokens_wallet_address ON device_tokens (wallet_address);

CREATE TABLE pending_notifications (
    id VARCHAR(36) PRIMARY KEY,
    wallet_address VARCHAR(42) NOT NULL,
    tx_hash VARCHAR(66) NOT NULL,
    chain BIGINT NOT NULL,
    asset VARCHAR(20) NOT NULL,
    amount VARCHAR(80) NOT NULL,
    notification_type VARCHAR(30) NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'WATCHING',
    watch_until BIGINT NOT NULL,
    created_at BIGINT NOT NULL
);
CREATE INDEX pending_notifications_wallet_address ON pending_notifications (wallet_address);
CREATE INDEX pending_notifications_tx_hash ON pending_notifications (tx_hash);
