-- 账号永久删除的一次性确认令牌。
--
-- 拆成「密码校验 → 签发令牌 → 用令牌执行删除」两步，是为了让密码只在一次请求里出现：
-- 安卓端的三阶段确认里，第二阶段输入密码换取令牌，第三阶段只提交令牌，
-- 密码不会在最终那次（无可挽回的）请求里再传一遍。
CREATE TABLE IF NOT EXISTS account_delete_tokens (
  token_hash TEXT PRIMARY KEY,
  user_id    TEXT NOT NULL REFERENCES users(user_id),
  issued_at  INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  used_at    INTEGER
);

CREATE INDEX IF NOT EXISTS idx_account_delete_user ON account_delete_tokens(user_id);
