-- 001_initial_schema.sql
CREATE TABLE IF NOT EXISTS trekkers (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    google_email TEXT NOT NULL UNIQUE,
    phone_number TEXT,
    is_phone_verified BOOLEAN DEFAULT FALSE,
    nostr_pubkey TEXT NOT NULL,
    ble_pubkey TEXT NOT NULL,
    encrypted_seed TEXT,
    x_cert_payload JSONB NOT NULL,
    is_banned BOOLEAN DEFAULT FALSE,
    created_at TIMESTAMPTZ DEFAULT NOW(),
    updated_at TIMESTAMPTZ DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS abuse_reports (
    id SERIAL PRIMARY KEY,
    offender_ble_pubkey TEXT NOT NULL,
    encrypted_payload TEXT NOT NULL,
    ed25519_signature TEXT NOT NULL,
    created_at TIMESTAMPTZ DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_trekkers_ble_pubkey ON trekkers(ble_pubkey);
CREATE INDEX IF NOT EXISTS idx_trekkers_nostr_pubkey ON trekkers(nostr_pubkey);
CREATE INDEX IF NOT EXISTS idx_abuse_reports_offender ON abuse_reports(offender_ble_pubkey);
