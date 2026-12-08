-- 兜底分类迁移标记：每个工作区只迁移一次（幂等）。
-- 与 0009_label_merge 同构：迁移本身是「追加 op」，这里只记录是否跑过。
CREATE TABLE IF NOT EXISTS fallback_migrations (
  workspace_id TEXT PRIMARY KEY,
  migrated_at  INTEGER NOT NULL
);
