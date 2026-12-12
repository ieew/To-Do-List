-- 重演计划的执行控制记录。
--
-- 计划定义（recurrence_plan）走普通同步 op，可在多端之间合并；
-- 执行权、额度和调度水位必须由服务端 Writer 串行推进，因此单独成表，
-- 客户端不能用普通 LWW 写入来夺取执行权。
CREATE TABLE IF NOT EXISTS recurrence_control (
  plan_id          TEXT PRIMARY KEY,
  workspace_id     TEXT NOT NULL,
  -- active / pause_requested / paused / exhausted / blocked / transferring
  status           TEXT NOT NULL DEFAULT 'active',
  status_reason    TEXT,
  executor_kind    TEXT NOT NULL DEFAULT 'server',
  executor_id      TEXT,
  executor_epoch   INTEGER NOT NULL DEFAULT 1,
  config_revision  INTEGER NOT NULL DEFAULT 1,
  paused_at_ms     INTEGER,
  resumed_at_ms    INTEGER,
  next_due_ms      INTEGER,
  count_used       INTEGER NOT NULL DEFAULT 0,
  updated_at_ms    INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_recurrence_due
  ON recurrence_control(status, next_due_ms);

-- 轮次唯一键：定时用 (plan_id, 定时时刻)，手动用 (plan_id, 请求 ID)。
-- 唯一键跨执行版本保留，重复提交不产生第二棵树。
CREATE TABLE IF NOT EXISTS recurrence_run_key (
  plan_id      TEXT NOT NULL,
  trigger_key  TEXT NOT NULL,
  run_id       TEXT NOT NULL,
  root_task_id TEXT,
  created_at_ms INTEGER NOT NULL,
  PRIMARY KEY (plan_id, trigger_key)
);
