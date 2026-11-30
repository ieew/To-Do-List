//! 工作区用例：创建 / 改名 / 删除 / 切换当前工作区。
//!
//! 与 Tauri 无关：调用方负责事务（`with_db_tx`）与事件广播。

use crate::core_domain::Workspace;
use crate::services::common::{
    append, build_projection, ensure_workspace_owner, workspace_name,
};
use crate::storage;
use anyhow::{anyhow, Result as AnyResult};
use rusqlite::Connection;
use serde_json::json;
use uuid::Uuid;

/// 切换当前工作区：校验存在后写入本地偏好（不同步）。
pub fn set_active_workspace(conn: &Connection, workspace_id: &str) -> AnyResult<()> {
    let projection = build_projection(conn, workspace_id)?;
    if !projection
        .workspaces
        .iter()
        .any(|workspace| workspace.id == workspace_id)
    {
        return Err(anyhow!("workspace_not_found: 工作区不存在或已被删除"));
    }
    storage::pref_set(conn, "active_workspace_id", workspace_id)
}

/// 新建工作区：写 __created/name/membership 三条 op 并种下预设清单与标签。
pub fn create_workspace(conn: &Connection, name: &str) -> AnyResult<Workspace> {
    let clean = workspace_name(name)?;
    let workspace_id = format!("ws-{}", &Uuid::new_v4().to_string()[..8]);
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "workspace",
        &workspace_id,
        "set",
        "__created",
        json!(chrono::Local::now().to_rfc3339()),
        "human",
        None,
    )?;
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "workspace",
        &workspace_id,
        "set",
        "name",
        json!(clean),
        "human",
        None,
    )?;
    let membership_id = format!("{workspace_id}:{actor}");
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "membership",
        &membership_id,
        "set",
        "__role",
        json!("owner"),
        "human",
        None,
    )?;
    // 新工作区与默认工作区共用同一份预设清单/标签定义。
    storage::seed_workspace_presets(conn, &device, &actor, &workspace_id, &workspace_id)?;
    storage::pref_set(conn, "active_workspace_id", &workspace_id)?;
    Ok(Workspace {
        id: workspace_id,
        name: clean.to_string(),
    })
}

/// 重命名工作区：仅 owner。
pub fn rename_workspace(conn: &Connection, workspace_id: &str, name: &str) -> AnyResult<()> {
    let clean = workspace_name(name)?;
    let projection = build_projection(conn, workspace_id)?;
    if !projection
        .workspaces
        .iter()
        .any(|workspace| workspace.id == workspace_id)
    {
        return Err(anyhow!("workspace_not_found: 工作区不存在或已被删除"));
    }
    let actor = storage::current_user_id(conn);
    ensure_workspace_owner(&projection, &actor)?;
    let device = storage::device_id(conn)?;
    append(
        conn,
        &device,
        &actor,
        workspace_id,
        "workspace",
        workspace_id,
        "set",
        "name",
        json!(clean),
        "human",
        None,
    )
}

/// 删除工作区：写 `__deleted` 墓碑 op，不物理删除 `op_log`。
///
/// 返回删除后的当前工作区 id，方便调用方立即切换作用域。
pub fn delete_workspace(conn: &Connection, workspace_id: &str) -> AnyResult<String> {
    let projection = build_projection(conn, workspace_id)?;
    if !projection
        .workspaces
        .iter()
        .any(|workspace| workspace.id == workspace_id)
    {
        return Err(anyhow!("workspace_not_found: 工作区不存在或已被删除"));
    }
    let actor = storage::current_user_id(conn);
    ensure_workspace_owner(&projection, &actor)?;

    let remaining: Vec<String> = projection
        .workspaces
        .iter()
        .filter(|workspace| workspace.id != workspace_id)
        .map(|workspace| workspace.id.clone())
        .collect();
    if remaining.is_empty() {
        return Err(anyhow!("last_workspace: 至少需要保留一个工作区"));
    }

    let current = storage::active_workspace_id(conn).unwrap_or_else(|| workspace_id.to_string());
    let keep_current = current != workspace_id && remaining.iter().any(|id| id == &current);
    let next_active = if keep_current {
        current
    } else {
        remaining[0].clone()
    };

    let device = storage::device_id(conn)?;
    append(
        conn,
        &device,
        &actor,
        workspace_id,
        "workspace",
        workspace_id,
        "set",
        "__deleted",
        json!(true),
        "human",
        None,
    )?;
    storage::pref_set(conn, "active_workspace_id", &next_active)?;
    Ok(next_active)
}
