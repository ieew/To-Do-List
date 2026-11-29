-- Web 面板 / 邀请制 / 管理员（2026-11-29）
-- users 增管理员标记与禁用标记；邀请码表；dsh_apps 增权限范围与 token 前缀（列表展示摘要用）。

ALTER TABLE users ADD COLUMN is_admin INTEGER NOT NULL DEFAULT 0;
ALTER TABLE users ADD COLUMN disabled INTEGER NOT NULL DEFAULT 0;

CREATE TABLE IF NOT EXISTS invite_codes (
  code_id    TEXT PRIMARY KEY,
  code       TEXT NOT NULL UNIQUE,
  kind       TEXT NOT NULL,              -- long（永久）| short（6 小时）
  created_by TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER,                    -- long 为 NULL
  used_by    TEXT,
  used_at    INTEGER,
  revoked_at INTEGER
);

CREATE INDEX IF NOT EXISTS idx_invite_codes_created ON invite_codes(created_at);

ALTER TABLE dsh_apps ADD COLUMN scope TEXT NOT NULL DEFAULT 'both';  -- notify|clipboard|both
ALTER TABLE dsh_apps ADD COLUMN token_prefix TEXT;                   -- 展示用前缀，便于识别
