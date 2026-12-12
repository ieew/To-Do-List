-- 手动重演请求队列：运行在「指定设备执行」的计划，任何有权限的设备都可以发起请求，
-- 但只能由当前唯一执行方处理。请求等待期间可以取消。
CREATE TABLE IF NOT EXISTS recurrence_request (
  request_id   TEXT PRIMARY KEY,
  plan_id      TEXT NOT NULL,
  workspace_id TEXT NOT NULL,
  requested_by TEXT NOT NULL,
  trigger_key  TEXT NOT NULL,
  status       TEXT NOT NULL DEFAULT 'pending',
  created_at_ms INTEGER NOT NULL,
  handled_at_ms INTEGER,
  run_id       TEXT
);

CREATE INDEX IF NOT EXISTS idx_recurrence_request_pending
  ON recurrence_request(plan_id, status, created_at_ms);
