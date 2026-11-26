-- §4.1 提醒索引：把「每 30 秒对 op_log 全表做 ROW_NUMBER()」换成增量维护的小表。
--
-- 为什么每个字段各自带 HLC：一个 op 只改 title、另一个只改 remind_at，
-- 共用一列 HLC 会让后到的无关 op 覆盖前一个字段的新值。
--
-- remind_at 存 RFC3339 原文（不改写、不减 lead），remind_ms 是解析后的毫秒值且同样不减 lead：
-- lead 是全局可配的，预减会让改配置后整张索引错位。查询时用 remind_ms 走索引。

CREATE TABLE IF NOT EXISTS dsh_remind_index (
  workspace_id TEXT NOT NULL,
  task_id      TEXT NOT NULL,
  remind_at    TEXT,
  remind_hlc   TEXT,
  remind_ms    INTEGER,
  title        TEXT,
  title_hlc    TEXT,
  status       TEXT,
  status_hlc   TEXT,
  deleted      INTEGER NOT NULL DEFAULT 0,
  deleted_hlc  TEXT,
  PRIMARY KEY (workspace_id, task_id)
);

CREATE INDEX IF NOT EXISTS idx_dsh_remind_due ON dsh_remind_index(remind_ms);
