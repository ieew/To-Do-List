-- 原子组边界：一次复合命令写入的 op 在 op_log 里形成连续 seq 区间。
-- 客户端必须整组安装；v1 拉取暂不按组补齐（见 docs/complex-tasks-progress.md），
-- 该表先为后续 v2 拉取边界提供事实来源。
CREATE TABLE IF NOT EXISTS atomic_group (
  group_id     TEXT PRIMARY KEY,
  workspace_id TEXT NOT NULL,
  kind         TEXT NOT NULL,
  start_seq    INTEGER NOT NULL,
  end_seq      INTEGER NOT NULL,
  op_count     INTEGER NOT NULL,
  created_at_ms INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_atomic_group_range
  ON atomic_group(workspace_id, start_seq, end_seq);
