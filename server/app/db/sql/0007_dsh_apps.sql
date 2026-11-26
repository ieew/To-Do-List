-- 长期推送凭证（§13 Q4）：应用持 token 即可代表所属用户推送。
-- 只存 sha256，明文 token 仅在创建时返回一次——库泄露也换不回凭证。
CREATE TABLE IF NOT EXISTS dsh_apps (
  app_id       TEXT PRIMARY KEY,
  user_id      TEXT NOT NULL,
  name         TEXT NOT NULL,
  token_hash   TEXT NOT NULL UNIQUE,
  created_at   INTEGER NOT NULL,
  last_used_at INTEGER,
  revoked_at   INTEGER
);

CREATE INDEX IF NOT EXISTS idx_dsh_apps_user ON dsh_apps(user_id);
