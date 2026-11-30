//! 公共业务辅助：op 追加、投影读取、名称/颜色校验、角色校验、AI 密钥状态。

use crate::core_domain::{Op, Projection};
use crate::storage;
use anyhow::{anyhow, Result as AnyResult};
use rusqlite::Connection;
use serde_json::{json, Value};
use uuid::Uuid;

pub const KEYRING_SERVICE: &str = "com.todo.windows.ai";
pub const KEYRING_USER: &str = "default";

#[allow(clippy::too_many_arguments)]
pub fn append(
    conn: &Connection,
    device: &str,
    actor: &str,
    workspace: &str,
    entity_type: &str,
    entity_id: &str,
    operation: &str,
    field: &str,
    value: Value,
    source: &str,
    model: Option<&str>,
) -> AnyResult<()> {
    append_op(
        conn, device, actor, workspace, entity_type, entity_id, operation, field, value, source,
        model,
    )
    .map(|_| ())
}

/// 与 `append` 相同，但返回新生成的 `op_id`，供需要批量撤销的调用方使用。
#[allow(clippy::too_many_arguments)]
pub fn append_op(
    conn: &Connection,
    device: &str,
    actor: &str,
    workspace: &str,
    entity_type: &str,
    entity_id: &str,
    operation: &str,
    field: &str,
    value: Value,
    source: &str,
    model: Option<&str>,
) -> AnyResult<String> {
    let hlc = storage::next_hlc(conn)?;
    let op_id = Uuid::new_v4().to_string();
    storage::insert_op(
        conn,
        &Op {
            op_id: op_id.clone(),
            workspace_id: workspace.to_string(),
            entity_type: entity_type.to_string(),
            entity_id: entity_id.to_string(),
            actor_id: actor.to_string(),
            device_id: device.to_string(),
            operation: operation.to_string(),
            field: field.to_string(),
            value,
            physical_ms: hlc.physical_ms,
            counter: hlc.counter,
            node_id: hlc.node_id,
            source: source.to_string(),
            model: model.map(|m| m.to_string()),
        },
    )?;
    Ok(op_id)
}

pub fn active_workspace(conn: &Connection) -> String {
    storage::active_workspace_id(conn).unwrap_or_else(|| "ws-me".to_string())
}

pub fn build_projection(conn: &Connection, workspace_id: &str) -> AnyResult<Projection> {
    let ops = storage::load_ops(conn)?;
    let settings = storage::load_settings(conn);
    Ok(Projection::build(
        ops,
        Some(workspace_id),
        &storage::current_user_id(conn),
        settings,
        ai_key_configured(),
    ))
}

pub fn default_list_id(conn: &Connection, workspace_id: &str) -> AnyResult<String> {
    let projection = build_projection(conn, workspace_id)?;
    projection
        .lists
        .iter()
        .find(|list| list.smart == Some(true))
        .or_else(|| projection.lists.first())
        .map(|list| list.id.clone())
        .ok_or_else(|| anyhow!("当前工作区还没有可用清单"))
}

pub fn next_task_order(conn: &Connection, workspace_id: &str) -> AnyResult<f64> {
    let projection = build_projection(conn, workspace_id)?;
    let max = projection
        .tasks
        .iter()
        .map(|task| task.order)
        .fold(-1.0_f64, f64::max);
    Ok(max + 1.0)
}

pub fn map_field(field: &str) -> &str {
    match field {
        "startAt" => "start_at",
        "dueAt" => "due_at",
        "remindAt" => "remind_at",
        "listId" => "list_id",
        "workspaceId" => "workspace_id",
        other => other,
    }
}

pub fn workspace_name(raw: &str) -> AnyResult<String> {
    let clean = raw.trim();
    let count = clean.chars().count();
    if count == 0 || count > 24 {
        return Err(anyhow!("工作区名称需为 1–24 个字符"));
    }
    Ok(clean.to_string())
}

/// 本地命令层的前置校验；服务端 Writer Worker 仍是唯一授权入口。
pub fn ensure_workspace_owner(projection: &Projection, current_user: &str) -> AnyResult<()> {
    let is_owner = projection
        .members
        .iter()
        .any(|member| member.id == current_user && member.role == "owner");
    if is_owner {
        Ok(())
    } else {
        Err(anyhow!(
            "workspace_forbidden: 只有所有者可以重命名或删除工作区"
        ))
    }
}

pub fn clean_text(raw: &str, max: usize, label: &str) -> AnyResult<String> {
    let clean = raw.trim();
    let count = clean.chars().count();
    if count == 0 || count > max {
        return Err(anyhow!("{label}需为 1–{max} 个字符"));
    }
    Ok(clean.to_string())
}

pub fn clean_color(raw: &str, label: &str) -> AnyResult<String> {
    let clean = raw.trim();
    if clean.is_empty() || clean.len() > 32 {
        return Err(anyhow!("{label}需为 1–32 个字符"));
    }
    Ok(clean.to_string())
}

pub fn require_role(
    conn: &Connection,
    workspace_id: &str,
    user_id: &str,
    allowed: &[&str],
) -> AnyResult<()> {
    let projection = build_projection(conn, workspace_id)?;
    let role = projection
        .members
        .iter()
        .find(|member| member.id == user_id)
        .map(|member| member.role.as_str());
    match role {
        Some(role) if allowed.contains(&role) => Ok(()),
        Some(_) => Err(anyhow!("workspace_forbidden: 当前角色没有该操作权限")),
        None => Err(anyhow!("workspace_forbidden: 不是该工作区成员")),
    }
}

pub fn validate_order(value: &Value) -> AnyResult<Value> {
    let number = value.as_f64().ok_or_else(|| anyhow!("排序值必须是数字"))?;
    if !number.is_finite() || number.abs() > 1e9 {
        return Err(anyhow!("排序值超出范围"));
    }
    Ok(json!(number))
}

pub fn keyring_entry() -> Result<keyring::Entry, String> {
    keyring::Entry::new(KEYRING_SERVICE, KEYRING_USER)
        .map_err(|error| format!("无法访问系统凭据管理器: {error}"))
}

pub fn ai_key_configured() -> bool {
    keyring_entry()
        .and_then(|entry| entry.get_password().map_err(|error| error.to_string()))
        .map(|key| !key.is_empty())
        .unwrap_or(false)
}
