//! Tauri 命令层：只做参数转换与事件广播，业务实现在 `services`。
//! 合并与投影逻辑全部在 core_domain；SQLite 访问全部在 storage。

use crate::core_domain::{HistoryOp, Projection, ProjectionCache, Settings, Workspace};
use crate::services::common::{
    active_workspace, ai_key_configured, append, build_projection, keyring_entry,
};
use crate::services::tasks;
use crate::services::{history, lists, reminders, settings, tags, workspaces};
use crate::storage;
use crate::sync::{
    self,
    client::Api,
    engine,
    session::{self, AccountRecord, Tokens},
};
use crate::templates;
use crate::AppState;
use anyhow::{anyhow, Result as AnyResult};
use rusqlite::Connection;
use serde::Serialize;
use serde_json::{json, Value};
use std::path::PathBuf;
use tauri::{AppHandle, Emitter, State};
use uuid::Uuid;

pub use crate::services::CreateTaskInput;

/// AI 助手没有记录时的默认通道：保持历史行为，落回 API 直连。
const AI_CHANNEL_DEFAULT: &str = "api";

#[derive(Serialize, specta::Type)]
#[serde(rename_all = "camelCase")]
pub struct BootstrapResponse {
    pub projection: Projection,
    pub settings: Settings,
    pub ai_key_configured: bool,
    pub device_id: String,
    pub sync: sync::SyncStateDto,
}

#[derive(Serialize, specta::Type)]
#[serde(rename_all = "camelCase")]
pub struct AuthResult {
    pub account: AccountRecord,
    pub backup_path: Option<String>,
    pub sync: sync::SyncStateDto,
}

#[derive(Serialize, specta::Type)]
#[serde(rename_all = "camelCase")]
pub struct SyncPreflight {
    pub local_op_count: i64,
    pub backup_dir: String,
}

fn with_db<T>(state: &AppState, f: impl FnOnce(&Connection) -> AnyResult<T>) -> Result<T, String> {
    let guard = state
        .db
        .lock()
        .map_err(|_| "数据库连接锁失败，请重试".to_string())?;
    f(&guard).map_err(|error| error.to_string())
}

/// 与 `with_db` 相同，但把整组写入放进单事务，避免半成品工作区。
fn with_db_tx<T>(
    state: &AppState,
    f: impl FnOnce(&Connection) -> AnyResult<T>,
) -> Result<T, String> {
    let guard = state
        .db
        .lock()
        .map_err(|_| "数据库连接锁失败，请重试".to_string())?;
    storage::with_transaction(&guard, f).map_err(|error| error.to_string())
}

pub(crate) fn emit_projection(workspace_id: &str) {
    // 事件总线监听者会同步唤醒后台同步与提醒调度，并通知界面刷新。
    crate::events::emit(crate::events::KernelEvent::ProjectionUpdated {
        workspace_id: Some(workspace_id.to_string()),
    });
}

/// 工作区列表本身发生变化时使用全局事件：`workspaceId = null` 让所有窗口刷新。
pub(crate) fn emit_workspaces_changed() {
    crate::events::emit(crate::events::KernelEvent::WorkspacesChanged);
    crate::events::emit(crate::events::KernelEvent::ProjectionUpdated { workspace_id: None });
}

/* ------------------------------- 启动 ------------------------------- */

fn projection_cache_disabled() -> bool {
    std::env::var("TODO_DISABLE_PROJECTION_CACHE").is_ok()
}

/// 读取投影：默认按 workspace 增量应用 `op_log`，环境变量可回退全量重建。
///
/// 锁顺序固定为「缓存 → 数据库」，避免与其他路径交叉死锁。
pub(crate) fn build_projection_cached(state: &AppState, cache_key: &str) -> Result<Projection, String> {
    if projection_cache_disabled() {
        let guard = state
            .db
            .lock()
            .map_err(|_| "数据库连接锁失败，请重试".to_string())?;
        return build_projection(&guard, cache_key).map_err(|error| error.to_string());
    }

    let mut cache = state
        .projection_cache
        .lock()
        .map_err(|_| "投影缓存锁失败，请重试".to_string())?;
    // 已持缓存锁再清空，与失效标记的置位互不阻塞（置位是无锁的原子写）。
    if state.take_projection_dirty() {
        cache.clear();
    }
    let entry = cache
        .entry(cache_key.to_string())
        .or_insert_with(ProjectionCache::new);

    let guard = state
        .db
        .lock()
        .map_err(|_| "数据库连接锁失败，请重试".to_string())?;
    let after = entry.watermark();
    let ops = storage::load_ops_after(&guard, after).map_err(|error| error.to_string())?;
    entry.apply(&ops);
    entry.set_watermark(storage::max_op_rowid(&guard).map_err(|error| error.to_string())?);

    let settings = storage::load_settings(&guard);
    Ok(entry.project(
        Some(cache_key),
        &storage::current_user_id(&guard),
        settings,
        false,
    ))
}

#[tauri::command]
#[specta::specta]
pub fn bootstrap(
    state: State<'_, AppState>,
    workspace_id: Option<String>,
) -> Result<BootstrapResponse, String> {
    let cache_key = with_db(&state, |conn| {
        Ok(workspace_id
            .clone()
            .or_else(|| storage::active_workspace_id(conn)))
    })?
    .unwrap_or_else(|| "ws-me".to_string());

    let projection = build_projection_cached(&state, &cache_key)?;

    let (settings, device_id, sync_state) = with_db(&state, |conn| {
        Ok((
            storage::load_settings(conn),
            storage::device_id(conn)?,
            sync::snapshot(conn, &state.sync),
        ))
    })?;

    Ok(BootstrapResponse {
        projection,
        settings,
        ai_key_configured: ai_key_configured(),
        device_id,
        sync: sync_state,
    })
}

#[tauri::command]
#[specta::specta]
pub fn set_active_workspace(
    _app: AppHandle,
    state: State<'_, AppState>,
    workspace_id: String,
) -> Result<(), String> {
    with_db(&state, |conn| {
        workspaces::set_active_workspace(conn, &workspace_id)
    })?;
    emit_projection(&workspace_id);
    Ok(())
}

/* ----------------------------- 工作区 ----------------------------- */

#[tauri::command]
#[specta::specta]
pub fn create_workspace(
    _app: AppHandle,
    state: State<'_, AppState>,
    name: String,
) -> Result<Workspace, String> {
    let created = with_db_tx(&state, |conn| workspaces::create_workspace(conn, &name))?;
    emit_workspaces_changed();
    Ok(created)
}

#[tauri::command]
#[specta::specta]
pub fn rename_workspace(
    _app: AppHandle,
    state: State<'_, AppState>,
    workspace_id: String,
    name: String,
) -> Result<(), String> {
    with_db_tx(&state, |conn| {
        workspaces::rename_workspace(conn, &workspace_id, &name)
    })?;
    emit_workspaces_changed();
    Ok(())
}

/// 删除工作区：写 `__deleted` 墓碑 op，不物理删除 `op_log`。
///
/// 返回删除后的当前工作区 id，方便前端立即切换作用域。
#[tauri::command]
#[specta::specta]
pub fn delete_workspace(
    _app: AppHandle,
    state: State<'_, AppState>,
    workspace_id: String,
) -> Result<String, String> {
    let next_active = with_db_tx(&state, |conn| workspaces::delete_workspace(conn, &workspace_id))?;
    emit_workspaces_changed();
    Ok(next_active)
}

/* ------------------------------- 任务 ------------------------------- */

#[tauri::command]
#[specta::specta]
pub fn create_task(
    _app: AppHandle,
    state: State<'_, AppState>,
    input: CreateTaskInput,
) -> Result<String, String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    let task_id = with_db_tx(&state, |conn| tasks::create_task(conn, &workspace_id, &input))?;
    emit_projection(&workspace_id);
    Ok(task_id)
}

/* ------------------------------- 模板 ------------------------------- */

/// 列出当前工作区的任务模板（服务端为准，按修订号倒序）。
#[tauri::command]
#[specta::specta]
pub async fn template_list(state: State<'_, AppState>) -> Result<Value, String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    let rows = templates::list(&state, &workspace_id).await?;
    Ok(json!({
        "workspaceId": workspace_id,
        "templates": rows
            .iter()
            .map(|row| json!({
                "id": row.id,
                "name": row.name,
                "revision": row.revision,
                "nodeCount": row.node_count,
                "definition": row.definition,
            }))
            .collect::<Vec<_>>(),
    }))
}

#[tauri::command]
#[specta::specta]
pub async fn template_save(state: State<'_, AppState>, body: Value) -> Result<Value, String> {
    templates::save(&state, &body).await
}

/// 从模板新建一棵任务树：服务端原子写入后本地拉取一次，返回主任务 ID。
#[tauri::command]
#[specta::specta]
#[allow(clippy::too_many_arguments)]
pub async fn template_instantiate(
    state: State<'_, AppState>,
    template_id: String,
    list_id: String,
    title: Option<String>,
    notes: Option<String>,
    priority: Option<String>,
    skip_node_ids: Vec<String>,
    deactivate_node_ids: Vec<String>,
    activate_node_ids: Vec<String>,
    activate: bool,
) -> Result<Value, String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    let mut input =
        templates::InstantiateInput::with_defaults(workspace_id.clone(), template_id, list_id);
    input.title = title;
    input.notes = notes;
    input.priority = priority;
    input.skip_node_ids = skip_node_ids;
    input.deactivate_node_ids = deactivate_node_ids;
    input.activate_node_ids = activate_node_ids;
    input.activate = activate;
    let result = templates::instantiate(&state, &input).await?;
    // 拉取成功后本机投影已包含新树（含 descendant 计数），统一广播一次。
    emit_projection(&workspace_id);
    Ok(result)
}

/// 复制一份模板（定义与名称，不含引用它的重演计划）。
// 模板不落本地投影，所以这里不拉取、也不广播投影更新；
// 界面拿到新 ID 后自己重新读一次模板列表并选中副本。
#[tauri::command]
#[specta::specta]
pub async fn template_copy(
    state: State<'_, AppState>,
    template_id: String,
    name: Option<String>,
) -> Result<Value, String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    templates::copy(&state, &workspace_id, &template_id, name.as_deref()).await
}

#[tauri::command]
#[specta::specta]
pub fn update_task_field(
    _app: AppHandle,
    state: State<'_, AppState>,
    task_id: String,
    field: String,
    value: Value,
) -> Result<(), String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    with_db_tx(&state, |conn| {
        tasks::update_task_field(conn, &workspace_id, &task_id, &field, value)
    })?;
    emit_projection(&workspace_id);
    Ok(())
}
#[tauri::command]
#[specta::specta]
pub fn delete_task(
    _app: AppHandle,
    state: State<'_, AppState>,
    task_id: String,
) -> Result<(), String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    with_db_tx(&state, |conn| tasks::delete_task(conn, &workspace_id, &task_id))?;
    emit_projection(&workspace_id);
    Ok(())
}
#[tauri::command]
#[specta::specta]
pub fn reorder_task(
    _app: AppHandle,
    state: State<'_, AppState>,
    task_id: String,
    target_id: String,
) -> Result<(), String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    with_db_tx(&state, |conn| {
        tasks::reorder_task(conn, &workspace_id, &task_id, &target_id)
    })?;
    emit_projection(&workspace_id);
    Ok(())
}
/* ------------------------------- 子任务 ------------------------------- */

#[tauri::command]
#[specta::specta]
pub fn add_subtask(
    _app: AppHandle,
    state: State<'_, AppState>,
    task_id: String,
    text: String,
) -> Result<String, String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    let subtask_id =
        with_db_tx(&state, |conn| tasks::add_subtask(conn, &workspace_id, &task_id, &text))?;
    emit_projection(&workspace_id);
    Ok(subtask_id)
}
#[tauri::command]
#[specta::specta]
pub fn toggle_subtask(
    _app: AppHandle,
    state: State<'_, AppState>,
    task_id: String,
    subtask_id: String,
) -> Result<(), String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    with_db_tx(&state, |conn| {
        tasks::toggle_subtask(conn, &workspace_id, &task_id, &subtask_id)
    })?;
    emit_projection(&workspace_id);
    Ok(())
}
#[tauri::command]
#[specta::specta]
pub fn remove_subtask(
    _app: AppHandle,
    state: State<'_, AppState>,
    task_id: String,
    subtask_id: String,
) -> Result<(), String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    with_db_tx(&state, |conn| {
        tasks::remove_subtask(conn, &workspace_id, &task_id, &subtask_id)
    })?;
    emit_projection(&workspace_id);
    Ok(())
}
/* ----------------------------- 复杂任务树 ----------------------------- */

/// 设置或解除父归属：只写 `parent_task_id`，其余业务字段与历史保留。
#[tauri::command]
#[specta::specta]
pub fn set_task_parent(
    _app: AppHandle,
    state: State<'_, AppState>,
    task_id: String,
    parent_task_id: Option<String>,
) -> Result<(), String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    with_db_tx(&state, |conn| {
        tasks::set_task_parent(
            conn,
            &workspace_id,
            &task_id,
            parent_task_id.as_deref(),
        )
    })?;
    emit_projection(&workspace_id);
    Ok(())
}

/// 切换分支开关（`branch_enabled`）。有效启用状态由投影按祖先链计算。
#[tauri::command]
#[specta::specta]
pub fn set_branch_enabled(
    _app: AppHandle,
    state: State<'_, AppState>,
    task_id: String,
    enabled: bool,
) -> Result<(), String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    with_db_tx(&state, |conn| {
        tasks::set_branch_enabled(conn, &workspace_id, &task_id, enabled)
    })?;
    emit_projection(&workspace_id);
    Ok(())
}

/// 调整父详情里直接子项的顺序（完整子任务与清单步骤混排）。
///
/// `target_index` 是调整后的最终下标；Rust 侧取相邻两项中间值，
/// 精度不足时对该父节点的直接子项批量等距重写。返回被移动项的新位置值。
#[tauri::command]
#[specta::specta]
pub fn move_branch_child(
    _app: AppHandle,
    state: State<'_, AppState>,
    parent_task_id: String,
    child_id: String,
    target_index: u32,
) -> Result<f64, String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    let order = with_db_tx(&state, |conn| {
        tasks::move_branch_child(
            conn,
            &workspace_id,
            &parent_task_id,
            &child_id,
            target_index as usize,
        )
    })?;
    emit_projection(&workspace_id);
    Ok(order)
}

/// 把清单步骤提升为完整子任务：新建任务并移除原步骤，整组写入在同一事务内。
#[tauri::command]
#[specta::specta]
pub fn promote_checklist_step(
    _app: AppHandle,
    state: State<'_, AppState>,
    task_id: String,
    subtask_id: String,
    expected_text: Option<String>,
) -> Result<String, String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    let promoted = with_db_tx(&state, |conn| {
        tasks::promote_checklist_step(
            conn,
            &workspace_id,
            &task_id,
            &subtask_id,
            expected_text.as_deref(),
        )
    })?;
    emit_projection(&workspace_id);
    Ok(promoted)
}

/// 删除任务分支：`promote` 只删当前任务并提升直属子任务，`cascade` 删整棵子树。
#[tauri::command]
#[specta::specta]
pub fn delete_task_branch(
    _app: AppHandle,
    state: State<'_, AppState>,
    task_id: String,
    mode: String,
    expected_child_ids: Vec<String>,
) -> Result<u32, String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    let removed = with_db_tx(&state, |conn| {
        tasks::delete_task_branch(conn, &workspace_id, &task_id, &mode, &expected_child_ids)
    })?;
    emit_projection(&workspace_id);
    Ok(removed)
}

/// 设置任务默认视图（`branch_view_default`）；传 null 清除默认。
#[tauri::command]
#[specta::specta]
pub fn set_task_view_default(
    _app: AppHandle,
    state: State<'_, AppState>,
    task_id: String,
    view: Option<String>,
) -> Result<(), String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    with_db_tx(&state, |conn| {
        tasks::set_task_view_default(conn, &workspace_id, &task_id, view.as_deref())
    })?;
    emit_projection(&workspace_id);
    Ok(())
}

/* ------------------------------- 历史 ------------------------------- */

#[tauri::command]
#[specta::specta]
pub fn get_history(
    state: State<'_, AppState>,
    workspace_id: Option<String>,
    task_id: Option<String>,
) -> Result<Vec<HistoryOp>, String> {
    with_db(&state, |conn| {
        history::get_history(conn, workspace_id.as_deref(), task_id.as_deref())
    })
}

/// 撤销单条 op：生成反向 op 并标记 `__undo_of`。
#[tauri::command]
#[specta::specta]
pub fn undo_op(_app: AppHandle, state: State<'_, AppState>, op_id: String) -> Result<(), String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    with_db_tx(&state, |conn| history::undo_op(conn, &op_id))?;
    emit_projection(&workspace_id);
    Ok(())
}

/// 批量撤销：AI 一次写入的多个 op 可整体回滚，返回成功撤销的数量。
#[tauri::command]
#[specta::specta]
pub fn undo_ops(
    _app: AppHandle,
    state: State<'_, AppState>,
    op_ids: Vec<String>,
) -> Result<usize, String> {
    if op_ids.is_empty() {
        return Ok(0);
    }
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    let count = with_db_tx(&state, |conn| history::undo_ops(conn, &op_ids))?;
    emit_projection(&workspace_id);
    Ok(count)
}

/* ------------------------------- 成员 ------------------------------- */

/// 成员变更成功后立即拉取服务端生成的 op；失败时保留同步状态提示，后台循环会重试。
async fn refresh_after_remote(state: &AppState) {
    match engine::pull_initial(state).await {
        Ok(outcome) => sync::publish(state, &outcome),
        Err(_) => sync::emit_state(state),
    }
}

#[tauri::command]
#[specta::specta]
pub async fn update_member_role(
    _app: AppHandle,
    state: State<'_, AppState>,
    workspace_id: String,
    user_id: String,
    role: String,
) -> Result<(), String> {
    if !matches!(role.as_str(), "owner" | "editor" | "viewer") {
        return Err("非法角色".to_string());
    }
    if let Some((api, session)) = engine::authorized_session(&state)
        .await
        .map_err(|error| error.message)?
    {
        api.set_role(&session.tokens.access_token, &workspace_id, &user_id, &role)
            .await
            .map_err(|error| error.message)?;
        refresh_after_remote(&state).await;
        return Ok(());
    }

    with_db(&state, |conn| {
        let device = storage::device_id(conn)?;
        let actor = storage::current_user_id(conn);
        let membership_id = format!("{workspace_id}:{user_id}");
        append(
            conn,
            &device,
            &actor,
            &workspace_id,
            "membership",
            &membership_id,
            "set",
            "__role",
            json!(role),
            "human",
            None,
        )
    })?;
    emit_projection(&workspace_id);
    Ok(())
}

#[tauri::command]
#[specta::specta]
pub async fn remove_member(
    _app: AppHandle,
    state: State<'_, AppState>,
    workspace_id: String,
    user_id: String,
) -> Result<(), String> {
    if let Some((api, session)) = engine::authorized_session(&state)
        .await
        .map_err(|error| error.message)?
    {
        api.remove_member(&session.tokens.access_token, &workspace_id, &user_id)
            .await
            .map_err(|error| error.message)?;
        refresh_after_remote(&state).await;
        return Ok(());
    }

    with_db(&state, |conn| {
        let device = storage::device_id(conn)?;
        let actor = storage::current_user_id(conn);
        if user_id == actor {
            return Err(anyhow!("不能移除自己"));
        }
        let membership_id = format!("{workspace_id}:{user_id}");
        append(
            conn,
            &device,
            &actor,
            &workspace_id,
            "membership",
            &membership_id,
            "set",
            "__removed",
            json!(true),
            "human",
            None,
        )
    })?;
    emit_projection(&workspace_id);
    Ok(())
}

#[tauri::command]
#[specta::specta]
pub async fn invite_member(
    _app: AppHandle,
    state: State<'_, AppState>,
    workspace_id: String,
    name: String,
    email: String,
    role: String,
) -> Result<String, String> {
    let clean_name = name.trim().to_string();
    if clean_name.is_empty() {
        return Err("成员名称不能为空".to_string());
    }
    if !matches!(role.as_str(), "owner" | "editor" | "viewer") {
        return Err("非法角色".to_string());
    }

    if let Some((api, session)) = engine::authorized_session(&state)
        .await
        .map_err(|error| error.message)?
    {
        // 服务端按已注册账号邀请：优先用邮箱，其次用户名。
        let account = {
            let email = email.trim();
            if email.is_empty() {
                clean_name.clone()
            } else {
                email.to_string()
            }
        };
        let response = api
            .invite(&session.tokens.access_token, &workspace_id, &account, &role)
            .await
            .map_err(|error| error.message)?;
        refresh_after_remote(&state).await;
        return Ok(response
            .get("user_id")
            .and_then(|value| value.as_str())
            .unwrap_or_default()
            .to_string());
    }

    let user_id = format!("u-{}", &Uuid::new_v4().to_string()[..8]);
    let initial = clean_name
        .chars()
        .next()
        .map(|c| c.to_string())
        .unwrap_or_else(|| "用".to_string());
    let palette = ["#3B82F6", "#10B981", "#8B5CF6", "#F59E0B", "#EC4899"];
    let color = palette[clean_name.len() % palette.len()];

    with_db(&state, |conn| {
        let device = storage::device_id(conn)?;
        let actor = storage::current_user_id(conn);
        for (field, value) in [
            ("name", json!(clean_name)),
            ("initial", json!(initial)),
            ("color", json!(color)),
            ("email", json!(email)),
        ] {
            append(
                conn,
                &device,
                &actor,
                &workspace_id,
                "user",
                &user_id,
                "set",
                field,
                value,
                "human",
                None,
            )?;
        }
        let membership_id = format!("{workspace_id}:{user_id}");
        append(
            conn,
            &device,
            &actor,
            &workspace_id,
            "membership",
            &membership_id,
            "set",
            "__role",
            json!(role),
            "human",
            None,
        )?;
        Ok(())
    })?;
    emit_projection(&workspace_id);
    Ok(user_id)
}

/* --------------------------- 账户与同步 --------------------------- */

fn backup_dir(state: &AppState) -> PathBuf {
    state.data_dir.join("backups")
}

fn lock_db(state: &AppState) -> Result<std::sync::MutexGuard<'_, Connection>, String> {
    state
        .db
        .lock()
        .map_err(|_| "数据库连接锁失败，请重试".to_string())
}

fn save_server_url(conn: &Connection, server_url: &str) -> Result<(), String> {
    let mut settings = storage::load_settings(conn);
    if settings.server_url == server_url {
        return Ok(());
    }
    settings.server_url = server_url.to_string();
    storage::save_settings(conn, &settings).map_err(|error| error.to_string())
}

/// 登录/注册成功后切换到云端账户：先整库备份，再清空本地 op 与游标。
fn prepare_account(
    conn: &Connection,
    state: &AppState,
    account: &AccountRecord,
    active_workspace: Option<&str>,
) -> Result<Option<String>, String> {
    let previous = session::account(conn);
    let same_account = previous
        .as_ref()
        .map(|item| item.server_url == account.server_url && item.user_id == account.user_id)
        .unwrap_or(false);

    // 同一账户再次登录时保留本地库与游标，避免把离线期间生成的任务清掉。
    let backup = if same_account {
        None
    } else {
        if let Some(previous_account) = previous.as_ref() {
            let _ = session::clear_tokens(previous_account);
        }
        // 新账户标识与清库同一事务写入：分开写会留下「已清库但没记住账户」的中间态（A15）。
        let account_json = serde_json::to_string(account).map_err(|error| error.to_string())?;
        storage::reset_for_account(conn, &backup_dir(state), Some(&account_json))
            .map_err(|error| error.to_string())?
    };

    // 换账户会清空 op_log，缓存必须整体失效。
    state.clear_projection_cache();

    storage::pref_set(conn, "current_user_id", &account.user_id)
        .map_err(|error| error.to_string())?;
    if !same_account {
        if let Some(workspace) = active_workspace {
            storage::pref_set(conn, "active_workspace_id", workspace)
                .map_err(|error| error.to_string())?;
        }
    }
    session::save_account(conn, account)?;
    Ok(backup.map(|path| path.display().to_string()))
}

async fn finish_login(
    state: &AppState,
    account: AccountRecord,
    backup_path: Option<String>,
) -> AuthResult {
    state.sync.set_signed_in(true);
    state.dsh.reset();
    state.dsh.wake();
    match engine::run_once(state).await {
        Ok(outcome) => sync::publish(state, &outcome),
        Err(error) => {
            if let Ok(mut runtime) = state.sync.runtime.lock() {
                runtime.last_error = Some(error.message.clone());
                runtime.status = if error.code == "auth_required" {
                    sync::SyncStatus::AuthRequired
                } else if error.is_retryable() {
                    sync::SyncStatus::Retrying
                } else {
                    sync::SyncStatus::Offline
                };
            }
            sync::emit_state(state);
        }
    }
    AuthResult {
        account,
        backup_path,
        sync: sync::snapshot_for(state),
    }
}

fn normalize_optional(value: Option<String>) -> Option<String> {
    value
        .map(|item| item.trim().to_string())
        .filter(|item| !item.is_empty())
}

#[tauri::command]
#[specta::specta]
pub async fn auth_register(
    state: State<'_, AppState>,
    server_url: String,
    username: String,
    password: String,
    email: Option<String>,
    display_name: Option<String>,
    workspace_name: Option<String>,
    invite_code: Option<String>,
) -> Result<AuthResult, String> {
    let guard = state.sync.round.lock().await;
    if session::is_expired(&*lock_db(&state)?) {
        return Err("原账号登录已过期，请使用重新登录".into());
    }
    let username = username.trim().to_string();
    if username.is_empty() || password.is_empty() {
        return Err("用户名和密码不能为空".to_string());
    }
    let api = Api::new(&server_url).map_err(|error| error.message)?;
    let device = with_db(&state, |conn| storage::device_id(conn))?;
    let body = crate::sync::client::RegisterBody {
        username,
        password,
        email: normalize_optional(email),
        display_name: normalize_optional(display_name),
        device_id: Some(device),
        // 注册时也带上设备名，登录会话列表才能显示电脑名而不是随机 id。
        device_name: std::env::var("COMPUTERNAME").ok(),
        platform: Some("windows".to_string()),
        workspace_name: normalize_optional(workspace_name),
        invite_code: normalize_optional(invite_code),
    };
    let response = api.register(&body).await.map_err(|error| error.message)?;
    let account = AccountRecord {
        server_url: api.base_url.clone(),
        user_id: response.user.user_id.clone(),
        username: response.user.username.clone(),
        display_name: response.user.display_name.clone(),
    };
    let tokens = Tokens::from(&response.tokens);
    session::save_tokens(&account, &tokens)?;
    let backup_path = {
        let conn = lock_db(&state)?;
        let path = prepare_account(
            &conn,
            &state,
            &account,
            Some(response.default_workspace_id.as_str()),
        )?;
        save_server_url(&conn, &api.base_url)?;
        path
    };
    drop(guard);
    Ok(finish_login(&state, account, backup_path).await)
}

#[tauri::command]
#[specta::specta]
pub async fn auth_login(
    state: State<'_, AppState>,
    server_url: String,
    username: String,
    password: String,
) -> Result<AuthResult, String> {
    let guard = state.sync.round.lock().await;
    if session::is_expired(&*lock_db(&state)?) {
        return Err("原账号登录已过期，请使用重新登录".into());
    }
    let username = username.trim().to_string();
    if username.is_empty() || password.is_empty() {
        return Err("用户名和密码不能为空".to_string());
    }
    let api = Api::new(&server_url).map_err(|error| error.message)?;
    let device = with_db(&state, |conn| storage::device_id(conn))?;
    let response = api
        .login(&username, &password, &device)
        .await
        .map_err(|error| error.message)?;
    let account = AccountRecord {
        server_url: api.base_url.clone(),
        user_id: response.user.user_id.clone(),
        username: response.user.username.clone(),
        display_name: response.user.display_name.clone(),
    };
    let tokens = Tokens::from(&response.tokens);
    session::save_tokens(&account, &tokens)?;
    let backup_path = {
        let conn = lock_db(&state)?;
        let workspace = response
            .workspaces
            .first()
            .map(|item| item.workspace_id.clone());
        let path = prepare_account(&conn, &state, &account, workspace.as_deref())?;
        save_server_url(&conn, &api.base_url)?;
        path
    };
    drop(guard);
    Ok(finish_login(&state, account, backup_path).await)
}

#[tauri::command]
#[specta::specta]
pub async fn auth_recover(
    state: State<'_, AppState>,
    password: Option<String>,
    choices: Option<Value>,
) -> Result<Value, String> {
    const KEY: &str = "sync_recovery_attempt";
    let guard = state.sync.round.lock().await;
    let (account, attempt) = {
        let conn = lock_db(&state)?;
        if !session::is_expired(&conn) {
            return Err("仅原账号明确过期时可重新登录".into());
        }
        if storage::pref_get(&conn, "sync_cloud_install").is_some_and(|value| !value.is_empty()) {
            return Err("已安装完整云端快照，请继续云端激活".into());
        }
        let account = session::account(&conn).ok_or("原账号不存在")?;
        let device = storage::device_id(&conn).map_err(|err| err.to_string())?;
        let existing = storage::pref_get(&conn, KEY)
            .and_then(|raw| serde_json::from_str::<Value>(&raw).ok());
        let attempt = if let Some(attempt) = existing {
            if attempt["expected_user_id"] != account.user_id.as_str()
                || attempt["server_url"] != account.server_url.as_str()
                || attempt["device_id"] != device.as_str()
            {
                return Err("恢复尝试与原账号、设备或服务器不匹配".into());
            }
            attempt
        } else {
            if choices.is_some() || password.as_deref().map_or(true, str::is_empty) {
                return Err("请输入原账号密码".into());
            }
            let ops = storage::pending_ops(&conn, i64::MAX as usize).map_err(|err| err.to_string())?;
            let attempt = json!({
                "server_url": account.server_url,
                "expected_user_id": account.user_id,
                "device_id": device,
                "request_id": Uuid::new_v4().to_string(),
                "base_seq": storage::cursor(&conn),
                "ops": ops.iter().map(crate::sync::wire::to_wire).collect::<Vec<_>>(),
            });
            storage::pref_set(&conn, KEY, &attempt.to_string()).map_err(|err| err.to_string())?;
            attempt
        };
        (account, attempt)
    };
    let api = Api::new(&account.server_url).map_err(|err| err.message)?;
    let resolve = choices.is_some();
    let body = if let Some(choices) = choices {
        let token = attempt["resolution_token"].as_str().ok_or("请重新验证原账号")?;
        json!({"resolution_token": token, "choices": choices})
    } else {
        let password = password.filter(|p| !p.is_empty()).ok_or("请输入原账号密码")?;
        json!({
            "username": account.username, "password": password,
            "expected_user_id": attempt["expected_user_id"], "device_id": attempt["device_id"],
            "request_id": attempt["request_id"], "base_seq": attempt["base_seq"], "ops": attempt["ops"],
        })
    };
    let result = match api.recovery(resolve, &body).await {
        Ok(result) => result,
        Err(err) if err.code == "reauth_expired" => {
            let conn = lock_db(&state)?;
            storage::pref_set(&conn, KEY, "").map_err(|err| err.to_string())?;
            return Err("恢复凭证已过期，请重新输入原账号密码验证".into());
        }
        Err(err) if err.code == "reauth_invalid_op" => {
            // 本地待恢复修改与云端记录对不上时，旧恢复请求已经没用了；
            // 清掉它，下一次输入密码会用最新的本机修改重新发起。
            let conn = lock_db(&state)?;
            storage::pref_set(&conn, KEY, "").map_err(|err| err.to_string())?;
            return Err(format!(
                "本机待恢复的修改与云端记录不一致（{}），已重置恢复请求；\
                 请重新输入密码重试，仍失败可选择「放弃本机数据」",
                err.message
            ));
        }
        Err(err) => return Err(err.message),
    };
    let response = match result {
        Ok(response) => response,
        Err(conflict) => {
            let mut attempt = attempt;
            attempt["resolution_token"] = json!(conflict.resolution_token);
            let conn = lock_db(&state)?;
            storage::pref_set(&conn, KEY, &attempt.to_string()).map_err(|err| err.to_string())?;
            return Ok(json!({"conflicts": conflict.conflicts}));
        }
    };
    if response.login.user.user_id != account.user_id {
        return Err("重登响应不是原账号".into());
    }
    let mut expected: std::collections::HashSet<&str> = attempt["ops"].as_array()
        .ok_or("恢复尝试不完整")?.iter()
        .map(|op| op["op_id"].as_str().ok_or("恢复操作缺少标识"))
        .collect::<Result<_, _>>()?;
    let mut discarded: Vec<Value> = Vec::new();
    for result in &response.results {
        if !expected.remove(result.op_id.as_str()) || !matches!(result.status.as_str(),
            "accepted" | "duplicate" | "discarded" | "replaced") {
            return Err("重登回执不匹配".into());
        }
        if result.status == "discarded" {
            discarded.push(json!({
                "op_id": result.op_id,
                "reason": result.reason.clone().unwrap_or_default(),
            }));
        }
    }
    if !expected.is_empty() {
        return Err("重登回执不完整".into());
    }
    let needs_another_batch = {
        let conn = lock_db(&state)?;
        // 拉取游标保留在实际应用的位置；不能采用此提交的服务器序号。
        session::save_tokens(&account, &Tokens::from(&response.login.tokens))?;
        storage::with_transaction(&conn, |tx| {
            for result in &response.results {
                if matches!(result.status.as_str(), "discarded" | "replaced") {
                    tx.execute("DELETE FROM op_log WHERE op_id = ?1 AND sync_state = 'pending'", [&result.op_id])?;
                } else {
                    tx.execute("UPDATE op_log SET sync_state = 'synced', server_seq = ?2, sync_error = NULL WHERE op_id = ?1", rusqlite::params![result.op_id, result.seq])?;
                }
            }
            storage::observe_hlc(tx, response.server_hlc.physical_ms, response.server_hlc.counter)?;
            storage::pref_set(tx, KEY, "")?;
            let remaining = storage::pending_count(tx)? > 0;
            if !remaining {
                session::set_expired(tx, false).map_err(|err| anyhow!(err))?;
            }
            Ok(remaining)
        }).map_err(|err| err.to_string())?
    };
    state.clear_projection_cache();
    if needs_another_batch {
        sync::publish(&state, &engine::RoundOutcome { changed: true, ..Default::default() });
        return Err("已确认上批操作；恢复期间还有新的本机修改，请重新验证以处理剩余修改".into());
    }
    state.sync.set_signed_in(true);
    state.dsh.reset();
    state.dsh.wake();
    sync::publish(&state, &engine::RoundOutcome { changed: true, ..Default::default() });
    drop(guard);
    Ok(json!({"recovered": true, "discarded": discarded}))
}

#[derive(Clone, serde::Deserialize, Serialize)]
struct CloudInstall {
    #[serde(default)]
    token: Option<String>,
    backup: String,
    device_id: String,
    user_id: String,
    server_url: String,
}

#[tauri::command]
#[specta::specta]
pub async fn auth_recover_cloud(state: State<'_, AppState>, password: Option<String>) -> Result<Value, String> {
    const INSTALL: &str = "sync_cloud_install";
    const REQUEST: &str = "sync_cloud_request";
    let _guard = state.sync.round.lock().await;
    let password = password.filter(|p| !p.is_empty());
    let (account, device, existing, before, installed_cursor) = {
        let conn = lock_db(&state)?;
        if !session::is_expired(&conn) { return Err("仅原账号明确过期时可恢复".into()); }
        let account = session::account(&conn).ok_or("原账号不存在")?;
        let device = storage::device_id(&conn).map_err(|err| err.to_string())?;
        let existing = storage::pref_get(&conn, INSTALL).filter(|raw| !raw.is_empty())
            .map(|raw| serde_json::from_str::<CloudInstall>(&raw).map_err(|_| "快照激活记录损坏"))
            .transpose()?;
        let before = if password.is_some() {
            Some(storage::with_transaction(&conn, storage::cloud_local_snapshot).map_err(|err| err.to_string())?)
        } else { None };
        (account, device, existing, before, storage::cursor(&conn))
    };
    let api = Api::new(&account.server_url).map_err(|err| err.message)?;
    let (response, backup) = if let Some(install) = existing.as_ref().filter(|_| password.is_none()) {
        if install.user_id != account.user_id || install.server_url != account.server_url || install.device_id != device {
            return Err("快照与原账号、设备或服务器不匹配".into());
        }
        let token = install.token.as_deref().filter(|token| !token.is_empty())
            .ok_or_else(|| format!("请重新输入原账号密码下载云端快照；原库备份：{}", install.backup))?;
        let response = match api.recovery_activate(token).await {
            Ok(response) => response,
            Err(err) if matches!(err.code.as_str(), "reauth_expired" | "reauth_snapshot_stale" | "reauth_snapshot_incomplete" | "device_revoked") => {
                let mut install = install.clone();
                install.token = None;
                let conn = lock_db(&state)?;
                storage::with_transaction(&conn, |tx| {
                    storage::pref_set(tx, INSTALL, &serde_json::to_string(&install)?)?;
                    storage::pref_set(tx, REQUEST, "")?;
                    Ok(())
                }).map_err(|err| err.to_string())?;
                return Err(format!("{}；请重新输入原账号密码下载云端快照；原库备份：{}", err.message, install.backup));
            }
            Err(err) => return Err(format!("{}；可不输入密码重试激活；原库备份：{}", err.message, install.backup)),
        };
        if response.login.user.user_id != account.user_id || response.server_seq != installed_cursor || !response.results.is_empty() {
            return Err("激活回执与已安装快照不匹配，请重新下载".into());
        }
        (response, install.backup.clone())
    } else {
        let password = password.filter(|p| !p.is_empty()).ok_or("请输入原账号密码")?;
        // 重新验证时必须下载新的快照，不复用旧版本留下的请求标识。
        let request_id = Uuid::new_v4().to_string();
        let mut page = match api.recovery_snapshot(&json!({"username": account.username, "password": password,
            "expected_user_id": account.user_id, "device_id": device, "request_id": request_id, "limit": 200})).await {
            Ok(page) => page,
            Err(err) if err.code == "reauth_expired" => {
                let conn = lock_db(&state)?;
                storage::pref_set(&conn, "sync_cloud_request", "").map_err(|err| err.to_string())?;
                return Err("云端恢复凭证已过期，请重新输入原账号密码".into());
            }
            Err(err) => return Err(err.message),
        };
        let frontier = page.server_seq;
        let snapshot_hlc = page.server_hlc.clone();
        let snapshot_token = page.snapshot_token.clone();
        let workspaces = page.workspaces.clone();
        let scope: std::collections::HashSet<_> = workspaces.iter().map(|w| w.workspace_id.clone()).collect();
        if scope.len() != workspaces.len() || scope.contains("") { return Err("快照权限范围无效".into()); }
        let first_workspace = page.workspaces.first().map(|w| w.workspace_id.clone());
        let mut ids = std::collections::HashSet::new();
        let mut ops = Vec::new();
        let mut last = 0;
        let (token, hlc) = loop {
            let previous = last;
            if page.server_seq != frontier || frontier < 0 || snapshot_token.is_empty()
                || page.snapshot_token != snapshot_token || page.server_hlc != snapshot_hlc || page.workspaces != workspaces {
                return Err("快照边界或权限范围变化".into());
            }
            for op in page.ops {
                let seq = op.seq.ok_or("快照缺少操作序号")?;
                if seq <= last || seq > frontier || !scope.contains(&op.workspace_id) || !ids.insert(op.op_id.clone()) {
                    return Err("快照操作无效".into());
                }
                last = seq;
                ops.push(storage::PulledOp { op: op.to_local(), seq, received_at: op.received_at });
            }
            if page.next_after_seq != last || (page.has_more && (last == previous || last == frontier)) {
                return Err("快照分页不完整".into());
            }
            if !page.has_more { break (page.snapshot_token, page.server_hlc); }
            page = api.recovery_snapshot(&json!({"snapshot_token": page.snapshot_token,"after_seq": last,"limit": 200}))
                .await.map_err(|err| err.message)?;
        };
        // 激活只取得回执；安装完成前不保存令牌，不启用同步。
        let response = api.recovery_activate(&token).await
            .map_err(|err| format!("{}；请重新输入原账号密码下载云端快照", err.message))?;
        if response.login.user.user_id != account.user_id || response.server_seq != frontier
            || response.server_hlc != hlc || !response.results.is_empty()
            || response.login.workspaces.iter().map(|w| w.workspace_id.clone()).collect::<std::collections::HashSet<_>>() != scope {
            return Err("激活回执与下载的快照不匹配，未安装云端数据".into());
        }
        let conn = lock_db(&state)?;
        let before = before.as_ref().ok_or("本地快照缺失")?;
        let ensure_unchanged = |db: &Connection| -> AnyResult<()> {
            anyhow::ensure!(&storage::cloud_local_snapshot(db)? == before,
                "恢复期间本机数据已变化，未覆盖任何本机修改；请核对后重新发起恢复");
            Ok(())
        };
        ensure_unchanged(&conn).map_err(|err| err.to_string())?;
        let dir = backup_dir(&state);
        std::fs::create_dir_all(&dir).map_err(|err| err.to_string())?;
        let path = dir.join(format!("todo-recovery-{}.sqlite3", Uuid::new_v4()));
        let backup = path.display().to_string();
        conn.execute("VACUUM INTO ?1", [&backup]).map_err(|err| err.to_string())?;
        storage::with_transaction(&conn, |tx| {
            ensure_unchanged(tx)?;
            tx.execute("DELETE FROM op_log", [])?;
            anyhow::ensure!(storage::insert_pulled_ops(tx, &ops)? == ops.len(), "云端快照操作未完整安装");
            storage::set_cursor(tx, frontier)?;
            storage::observe_hlc(tx, hlc.physical_ms, hlc.counter)?;
            storage::pref_set(tx, "active_workspace_id", first_workspace.as_deref().unwrap_or_default())?;
            storage::pref_set(tx, "sync_recovery_attempt", "")?;
            storage::pref_set(tx, REQUEST, "")?;
            let install = CloudInstall { token: Some(token), backup: backup.clone(), device_id: device,
                user_id: account.user_id.clone(), server_url: account.server_url.clone() };
            storage::pref_set(tx, INSTALL, &serde_json::to_string(&install)?)?;
            Ok(())
        }).map_err(|err| err.to_string())?;
        drop(conn);
        state.clear_projection_cache();
        sync::publish(&state, &engine::RoundOutcome { changed: true, ..Default::default() });
        (response, backup)
    };
    {
        let conn = lock_db(&state)?;
        // 安装已提交；放行之前仍由持久过期标记拦截会话读取。
        session::save_tokens(&account, &Tokens::from(&response.login.tokens)).map_err(|err| {
            format!("{err}；可不输入密码重试激活；原库备份：{}", backup)
        })?;
        storage::with_transaction(&conn, |tx| {
            storage::pref_set(tx, INSTALL, "")?;
            storage::pref_set(tx, REQUEST, "")?;
            session::set_expired(tx, false).map_err(|err| anyhow!(err))?;
            Ok(())
        }).map_err(|err| err.to_string())?;
    }
    state.sync.set_signed_in(true);
    state.dsh.reset();
    state.dsh.wake();
    sync::emit_state(&state);
    Ok(json!({"backup_path": backup}))
}

#[tauri::command]
#[specta::specta]
pub async fn auth_logout(state: State<'_, AppState>) -> Result<(), String> {
    let _guard = state.sync.round.lock().await;
    let session = {
        let conn = lock_db(&state)?;
        // 登录过期不构成锁死：退出登录本身就是「放弃未同步数据、重新开始」的一条出路。
        // 过期时 load_session 返回 None，因此只能清本地凭据，无法通知服务端吊销。
        session::load_session(&conn)?
    };
    if let Some(session) = session {
        if let Ok(api) = Api::new(&session.account.server_url) {
            let _ = api.logout(&session.tokens.refresh_token).await;
        }
        session::clear_tokens(&session.account)?;
    }
    {
        let conn = lock_db(&state)?;
        session::set_expired(&conn, false)?;
        storage::pref_set(&conn, "sync_recovery_attempt", "").map_err(|err| err.to_string())?;
        storage::pref_set(&conn, "sync_cloud_install", "").map_err(|err| err.to_string())?;
        storage::pref_set(&conn, "sync_cloud_request", "").map_err(|err| err.to_string())?;
    }
    // 保留本地数据与 sync_account：同账户再次登录时不会重复清库。
    state.sync.set_signed_in(false);
    state.dsh.reset();
    // 设备持有证明绑定账号，退出登录后必须作废。
    state.recurrence.clear();
    sync::emit_state(&state);
    Ok(())
}

#[tauri::command]
#[specta::specta]
pub async fn sync_now(state: State<'_, AppState>) -> Result<sync::SyncStateDto, String> {
    let outcome = engine::run_once(&state)
        .await
        .map_err(|error| error.message)?;
    sync::publish(&state, &outcome);
    Ok(sync::snapshot_for(&state))
}

/// A19：把被拒的 op 放回待推送队列并立刻重试一次；返回重新排队的条数。
#[tauri::command]
#[specta::specta]
pub async fn retry_rejected(state: State<'_, AppState>) -> Result<usize, String> {
    let count = with_db(&state, |conn| {
        anyhow::ensure!(!session::is_expired(conn), "登录已过期，请先重新登录");
        storage::retry_rejected(conn)
    })?;
    if count > 0 {
        // 必须失效缓存：增量查询只取 sync_state <> 'rejected' 的行，水位早已越过这些 op，
        // 而 max_op_rowid 统计全表 —— 行改回 pending 后水位不会退回。
        // 不整体失效，这批数据会永远缺在投影里（服务端有、本机看不到）。
        state.clear_projection_cache();
        if let Ok(outcome) = engine::run_once(&state).await {
            sync::publish(&state, &outcome);
        }
    }
    Ok(count as usize)
}

#[tauri::command]
#[specta::specta]
pub fn sync_preflight(state: State<'_, AppState>) -> Result<SyncPreflight, String> {
    let count = with_db(&state, |conn| Ok(storage::load_all_ops(conn)?.len() as i64))?;
    Ok(SyncPreflight {
        local_op_count: count,
        backup_dir: backup_dir(&state).display().to_string(),
    })
}

/* --------------------------- 清单与标签 --------------------------- */

#[tauri::command]
#[specta::specta]
pub fn create_list(
    _app: AppHandle,
    state: State<'_, AppState>,
    name: String,
    color: Option<String>,
) -> Result<String, String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    let list_id = with_db_tx(&state, |conn| {
        lists::create_list(conn, &name, color.as_deref())
    })?;
    emit_projection(&workspace_id);
    Ok(list_id)
}

#[tauri::command]
#[specta::specta]
pub fn update_list_field(
    _app: AppHandle,
    state: State<'_, AppState>,
    list_id: String,
    field: String,
    value: Value,
) -> Result<(), String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    with_db_tx(&state, |conn| {
        lists::update_list_field(conn, &list_id, &field, &value)
    })?;
    emit_projection(&workspace_id);
    Ok(())
}

#[tauri::command]
#[specta::specta]
pub fn delete_list(
    _app: AppHandle,
    state: State<'_, AppState>,
    list_id: String,
) -> Result<usize, String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    // 返回转入兜底「全部」的任务数，供前端提示「N 项任务已转入全部」。
    let moved = with_db_tx(&state, |conn| lists::delete_list(conn, &list_id))?;
    emit_projection(&workspace_id);
    Ok(moved)
}

#[tauri::command]
#[specta::specta]
pub fn create_tag(
    _app: AppHandle,
    state: State<'_, AppState>,
    name: String,
    bg: Option<String>,
    fg: Option<String>,
) -> Result<String, String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    let tag_id = with_db_tx(&state, |conn| {
        tags::create_tag(conn, &name, bg.as_deref(), fg.as_deref())
    })?;
    emit_projection(&workspace_id);
    Ok(tag_id)
}

#[tauri::command]
#[specta::specta]
pub fn update_tag_field(
    _app: AppHandle,
    state: State<'_, AppState>,
    tag_id: String,
    field: String,
    value: Value,
) -> Result<(), String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    with_db_tx(&state, |conn| {
        tags::update_tag_field(conn, &tag_id, &field, &value)
    })?;
    emit_projection(&workspace_id);
    Ok(())
}

#[tauri::command]
#[specta::specta]
pub fn delete_tag(
    _app: AppHandle,
    state: State<'_, AppState>,
    tag_id: String,
) -> Result<(), String> {
    let workspace_id = with_db(&state, |conn| Ok(active_workspace(conn)))?;
    with_db_tx(&state, |conn| tags::delete_tag(conn, &tag_id))?;
    emit_projection(&workspace_id);
    Ok(())
}

/* ------------------------------- 设置 ------------------------------- */

#[tauri::command]
#[specta::specta]
pub fn save_settings(
    app: AppHandle,
    state: State<'_, AppState>,
    settings: Settings,
) -> Result<(), String> {
    with_db(&state, |conn| settings::save_settings(conn, &settings))?;
    // 主窗口与便利贴是独立 WebviewWindow，用事件把外观设置推给所有窗口。
    let _ = app.emit("settings-updated", &settings);
    // 提前提醒、免打扰、通知开关都会影响调度结果。
    crate::reminder::wake(&app);
    // 推送/剪贴板开关变化后立即重算通道状态。
    state.dsh.wake();
    Ok(())
}

/// 稍后提醒：清掉「已触发」标记，让同一条 remind_at 在目标时刻再次触发。
#[tauri::command]
#[specta::specta]
pub fn snooze_reminder(
    app: AppHandle,
    state: State<'_, AppState>,
    task_id: String,
    minutes: i64,
) -> Result<(), String> {
    with_db(&state, |conn| reminders::snooze(conn, &task_id, minutes))?;
    crate::reminder::wake(&app);
    Ok(())
}

/// 开机自启：写/删注册表 Run 项，由设置页保存时调用。
#[tauri::command]
#[specta::specta]
pub fn set_autostart(app: AppHandle, enabled: bool) -> Result<(), String> {
    use tauri_plugin_autostart::ManagerExt;
    let manager = app.autolaunch();
    let result = if enabled {
        manager.enable()
    } else {
        manager.disable()
    };
    result.map_err(|error| format!("设置开机自启失败: {error}"))
}

/* --------------------------- 推送与剪贴板 --------------------------- */

#[tauri::command]
#[specta::specta]
pub fn dsh_status(state: State<'_, AppState>) -> crate::dsh::DshStatusDto {
    state.dsh.snapshot()
}

#[tauri::command]
#[specta::specta]
pub fn dsh_sync_now(state: State<'_, AppState>) -> Result<(), String> {
    crate::dsh::worker::request_sync(&state);
    Ok(())
}

#[tauri::command]
#[specta::specta]
pub fn dsh_reconnect(state: State<'_, AppState>) -> Result<(), String> {
    crate::dsh::worker::request_reconnect(&state);
    Ok(())
}

#[tauri::command]
#[specta::specta]
pub async fn dsh_send_clipboard(app: AppHandle) -> Result<String, String> {
    crate::dsh::worker::send_clipboard_now(&app).await
}

/* ----------------------- AI 页面剪贴板暂存 ----------------------- */

/// 进入网页通道：暂存用户原剪贴板并清空。
#[tauri::command]
#[specta::specta]
pub fn clipboard_stash_begin(
    app: AppHandle,
    state: State<'_, AppState>,
) -> crate::dsh::clipboard::StashOutcome {
    state.dsh.clipboard_stash.begin(&app)
}

/// 离开网页通道：把原内容放回去，返回是否真的还原过。
#[tauri::command]
#[specta::specta]
pub fn clipboard_stash_end(app: AppHandle, state: State<'_, AppState>) -> bool {
    state.dsh.clipboard_stash.end(&app)
}

/// 当前是否处于暂存状态（窗口重建或事件丢失时用来对齐 UI）。
#[tauri::command]
#[specta::specta]
pub fn clipboard_stash_active(state: State<'_, AppState>) -> bool {
    state.dsh.clipboard_stash.active()
}

/* -------------------- AI 助手上次使用的通道 -------------------- */

/// 读取上次使用的 AI 通道：`api` 或 `web`。
///
/// 放在 Rust 侧而不是前端 localStorage：`windows-frontend-spec.md` 规定
/// 前端持久化只允许纯 UI 偏好白名单（当前仅 `todo.theme`），其余一律走 Rust。
#[tauri::command]
#[specta::specta]
pub fn ai_channel_get(state: State<'_, AppState>) -> Result<String, String> {
    let value = with_db(&state, |conn| Ok(storage::pref_get(conn, "ai_channel")))?;
    Ok(match value.as_deref() {
        Some("web") => "web".to_string(),
        _ => AI_CHANNEL_DEFAULT.to_string(),
    })
}

/// 记住上次使用的 AI 通道；非法值一律归回默认，避免脏数据卡住入口。
#[tauri::command]
#[specta::specta]
pub fn ai_channel_set(state: State<'_, AppState>, channel: String) -> Result<(), String> {
    let normalized = match channel.as_str() {
        "web" => "web",
        "api" => "api",
        _ => AI_CHANNEL_DEFAULT,
    };
    with_db(&state, |conn| storage::pref_set(conn, "ai_channel", normalized))?;
    Ok(())
}

#[tauri::command]
#[specta::specta]
pub async fn dsh_test_notification(app: AppHandle) -> Result<(), String> {
    crate::dsh::worker::send_test_notification(&app).await
}

#[tauri::command]
#[specta::specta]
pub fn open_logs_folder(app: AppHandle, state: State<'_, AppState>) -> Result<(), String> {
    let _ = app;
    let dir = crate::logging::log_dir(&state.data_dir);
    std::fs::create_dir_all(&dir)
        .map_err(|error| format!("创建日志目录失败: {error}"))?;
    std::process::Command::new("explorer")
        .arg(&dir)
        .spawn()
        .map_err(|error| format!("打开日志目录失败: {error}"))?;
    Ok(())
}

/* ----------------------------- AI 密钥 ----------------------------- */

#[tauri::command]
#[specta::specta]
pub fn ai_key_status() -> bool {
    ai_key_configured()
}

#[tauri::command]
#[specta::specta]
pub fn set_ai_key(state: State<'_, AppState>, api_key: String) -> Result<bool, String> {
    let clean = api_key.trim();
    if clean.is_empty() {
        return Err("API 密钥不能为空".to_string());
    }
    keyring_entry()?
        .set_password(clean)
        .map_err(|error| format!("保存密钥失败: {error}"))?;
    // 不把明文传给日志或 SQLite；仅返回配置状态。
    let _ = &state;
    Ok(true)
}

#[tauri::command]
#[specta::specta]
pub fn clear_ai_key(state: State<'_, AppState>) -> Result<bool, String> {
    let entry = keyring_entry()?;
    if let Err(error) = entry.delete_credential() {
        let text = error.to_string().to_lowercase();
        // 条目本就不存在时也视为已清除。
        if !text.contains("no entry") && !text.contains("not found") && !text.contains("不存在")
        {
            return Err(format!("清除密钥失败: {error}"));
        }
    }
    let _ = &state;
    Ok(false)
}
