-- 执行设备身份：客户端生成 Ed25519 密钥对，服务端只保存公钥，
-- 用「持有证明」替代可伪造的自报 device_id。
ALTER TABLE dsh_devices ADD COLUMN public_key TEXT;

ALTER TABLE dsh_devices ADD COLUMN key_updated_at INTEGER;

CREATE TABLE IF NOT EXISTS device_challenges (
  device_id  TEXT NOT NULL,
  nonce      TEXT NOT NULL,
  issued_at  INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  used_at    INTEGER,
  PRIMARY KEY (device_id, nonce)
);

CREATE INDEX IF NOT EXISTS idx_device_challenge_expiry ON device_challenges(expires_at);

-- 执行方交接：切换中的目标主体先落在这里，确认后才推进执行版本。
ALTER TABLE recurrence_control ADD COLUMN pending_executor_kind TEXT;

ALTER TABLE recurrence_control ADD COLUMN pending_executor_id TEXT;
