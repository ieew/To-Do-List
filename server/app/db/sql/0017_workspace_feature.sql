-- 工作区级功能开关与兼容边界。
-- 默认不开严格模式：服务端不因客户端版本拒绝写入，旧客户端读到的增强字段按未知字段忽略。
CREATE TABLE IF NOT EXISTS workspace_feature (
  workspace_id TEXT NOT NULL,
  feature_key  TEXT NOT NULL,
  enabled      INTEGER NOT NULL DEFAULT 1,
  strict       INTEGER NOT NULL DEFAULT 0,
  updated_at   INTEGER NOT NULL,
  PRIMARY KEY (workspace_id, feature_key)
);
