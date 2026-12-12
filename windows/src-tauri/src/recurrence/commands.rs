//! 重演计划与设备身份的命令层：只做参数转发。
//!
//! 业务逻辑全部在 `recurrence::flow`（不依赖 tauri）。命令层保持极薄，
//! 既符合「命令层只做参数转换与事件广播」的约定，也让逻辑能在
//! `--no-default-features` 下随库编译与测试。

use super::flow;
use crate::AppState;
use serde_json::Value;
use tauri::State;

#[tauri::command]
#[specta::specta]
pub fn recurrence_device_info(state: State<'_, AppState>) -> Result<Value, String> {
    flow::device_info(&state)
}

#[tauri::command]
#[specta::specta]
pub async fn ensure_device_key(
    state: State<'_, AppState>,
    force_register: bool,
) -> Result<Value, String> {
    flow::ensure_device(&state, force_register).await
}

#[tauri::command]
#[specta::specta]
pub async fn prove_device(
    state: State<'_, AppState>,
    force: bool,
) -> Result<Value, String> {
    flow::prove_device(&state, force).await
}

#[tauri::command]
#[specta::specta]
pub async fn recurrence_plan_list(
    state: State<'_, AppState>,
    workspace_id: String,
) -> Result<Value, String> {
    flow::plan_list(&state, &workspace_id).await
}

#[tauri::command]
#[specta::specta]
pub async fn recurrence_schedule_preview(
    state: State<'_, AppState>,
    body: Value,
) -> Result<Value, String> {
    flow::schedule_preview(&state, body).await
}

#[tauri::command]
#[specta::specta]
pub async fn recurrence_plan_save(
    state: State<'_, AppState>,
    plan_id: Option<String>,
    body: Value,
) -> Result<Value, String> {
    flow::plan_save(&state, plan_id.as_deref(), body).await
}

#[tauri::command]
#[specta::specta]
pub async fn recurrence_plan_runs(
    state: State<'_, AppState>,
    workspace_id: String,
    plan_id: String,
) -> Result<Value, String> {
    flow::plan_runs(&state, &workspace_id, &plan_id).await
}

#[tauri::command]
#[specta::specta]
pub async fn recurrence_plan_status(
    state: State<'_, AppState>,
    workspace_id: String,
    plan_id: String,
    action: String,
) -> Result<Value, String> {
    flow::plan_status(&state, &workspace_id, &plan_id, &action).await
}

#[tauri::command]
#[specta::specta]
pub async fn recurrence_plan_quota(
    state: State<'_, AppState>,
    workspace_id: String,
    plan_id: String,
    extra: i64,
    resume: bool,
) -> Result<Value, String> {
    flow::plan_quota(&state, &workspace_id, &plan_id, extra, resume).await
}

#[tauri::command]
#[specta::specta]
pub async fn recurrence_plan_executor(
    state: State<'_, AppState>,
    workspace_id: String,
    plan_id: String,
    action: String,
    executor_kind: String,
    executor_id: Option<String>,
) -> Result<Value, String> {
    flow::plan_executor(
        &state,
        &workspace_id,
        &plan_id,
        &action,
        &executor_kind,
        executor_id.as_deref(),
    )
    .await
}

#[tauri::command]
#[specta::specta]
pub async fn recurrence_plan_run(
    state: State<'_, AppState>,
    workspace_id: String,
    plan_id: String,
) -> Result<Value, String> {
    flow::plan_run(&state, &workspace_id, &plan_id).await
}

#[tauri::command]
#[specta::specta]
pub async fn recurrence_plan_delete(
    state: State<'_, AppState>,
    workspace_id: String,
    plan_id: String,
) -> Result<Value, String> {
    flow::plan_delete(&state, &workspace_id, &plan_id).await
}

#[tauri::command]
#[specta::specta]
pub async fn recurrence_device_run(
    state: State<'_, AppState>,
    workspace_id: String,
    plan_id: String,
    trigger_kind: String,
) -> Result<Value, String> {
    flow::device_run(&state, &workspace_id, &plan_id, &trigger_kind).await
}

/// 各计划最近一次本地候选结果（生成成功/失败原因/失败草稿）。不联网。
#[tauri::command]
#[specta::specta]
pub fn recurrence_candidate_status(state: State<'_, AppState>) -> Result<Value, String> {
    flow::candidate_status_list(&state)
}

#[tauri::command]
#[specta::specta]
pub async fn recurrence_plan_requests(
    state: State<'_, AppState>,
    workspace_id: String,
    plan_id: String,
) -> Result<Value, String> {
    flow::plan_requests(&state, &workspace_id, &plan_id).await
}

#[tauri::command]
#[specta::specta]
pub async fn recurrence_plan_request_cancel(
    state: State<'_, AppState>,
    workspace_id: String,
    plan_id: String,
    request_id: String,
) -> Result<Value, String> {
    flow::plan_request_cancel(&state, &workspace_id, &plan_id, &request_id).await
}
