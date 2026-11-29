-- 分类与标签合并迁移标记：每个工作区只迁移一次（幂等）。
CREATE TABLE IF NOT EXISTS label_migrations (
  workspace_id TEXT PRIMARY KEY,
  migrated_at  INTEGER NOT NULL
);
