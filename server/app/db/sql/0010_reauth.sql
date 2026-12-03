CREATE TABLE reauth_attempts (
    attempt_id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(user_id),
    device_id TEXT NOT NULL,
    request_id TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('merge', 'cloud')),
    fingerprint TEXT NOT NULL,
    credential_epoch TEXT NOT NULL,
    expires_at INTEGER NOT NULL,
    state_json TEXT NOT NULL,
    token_id TEXT,
    UNIQUE (user_id, device_id, request_id)
);
CREATE INDEX reauth_attempts_expiry ON reauth_attempts(expires_at);

CREATE TABLE reauth_op_receipts (
    user_id TEXT NOT NULL REFERENCES users(user_id),
    device_id TEXT NOT NULL,
    op_id TEXT NOT NULL,
    fingerprint TEXT NOT NULL,
    receipt_json TEXT NOT NULL,
    PRIMARY KEY (user_id, device_id, op_id)
);

CREATE TABLE reauth_pull_baselines (
    user_id TEXT NOT NULL REFERENCES users(user_id),
    seq INTEGER NOT NULL,
    permission_epoch TEXT NOT NULL,
    PRIMARY KEY (user_id, seq)
);
