//! 历史与撤销用例：读取投影历史、生成反向 op 实现撤销。

use crate::core_domain::{HistoryOp, Op};
use crate::services::common::{active_workspace, append, build_projection};
use crate::storage;
use anyhow::{anyhow, Result as AnyResult};
use rusqlite::Connection;
use serde_json::{json, Value};

/// 读取历史：按工作区，可选按任务过滤。
pub fn get_history(
    conn: &Connection,
    workspace_id: Option<&str>,
    task_id: Option<&str>,
) -> AnyResult<Vec<HistoryOp>> {
    let workspace = match workspace_id {
        Some(id) if !id.is_empty() => id.to_string(),
        _ => active_workspace(conn),
    };
    let projection = build_projection(conn, &workspace)?;
    Ok(match task_id {
        Some(id) if !id.is_empty() => projection
            .history
            .into_iter()
            .filter(|op| op.task_id == id)
            .collect(),
        _ => projection.history,
    })
}

/// 生成一条反向 op 并标记 `__undo_of`。`ops` 是调用前加载的完整 op 列表。
fn reverse_op(
    conn: &Connection,
    device: &str,
    actor: &str,
    workspace_id: &str,
    ops: &[Op],
    target: &Op,
) -> AnyResult<()> {
    if target.operation == "add" {
        append(
            conn,
            device,
            actor,
            workspace_id,
            &target.entity_type,
            &target.entity_id,
            "remove",
            &target.field,
            target.value.clone(),
            "human",
            None,
        )?;
    } else if target.operation == "remove" {
        append(
            conn,
            device,
            actor,
            workspace_id,
            &target.entity_type,
            &target.entity_id,
            "add",
            &target.field,
            target.value.clone(),
            "human",
            None,
        )?;
    } else if target.field == "__created" {
        append(
            conn,
            device,
            actor,
            workspace_id,
            &target.entity_type,
            &target.entity_id,
            "set",
            "__deleted",
            json!(true),
            "human",
            None,
        )?;
    } else {
        let previous = ops
            .iter()
            .filter(|op| {
                op.entity_type == target.entity_type
                    && op.entity_id == target.entity_id
                    && op.field == target.field
                    && op.operation == "set"
                    && op.hlc() < target.hlc()
            })
            .max_by(|a, b| a.hlc().cmp(&b.hlc()))
            .map(|op| op.value.clone())
            .unwrap_or(Value::Null);
        append(
            conn,
            device,
            actor,
            workspace_id,
            &target.entity_type,
            &target.entity_id,
            "set",
            &target.field,
            previous,
            "human",
            None,
        )?;
    }

    append(
        conn,
        device,
        actor,
        workspace_id,
        &target.entity_type,
        &target.entity_id,
        "set",
        "__undo_of",
        json!(target.op_id),
        "human",
        None,
    )?;
    Ok(())
}

/// 撤销单条 op。
pub fn undo_op(conn: &Connection, op_id: &str) -> AnyResult<()> {
    let workspace_id = active_workspace(conn);
    let ops = storage::load_ops(conn)?;
    let target = ops
        .iter()
        .find(|op| op.op_id == op_id)
        .cloned()
        .ok_or_else(|| anyhow!("op 不存在"))?;
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    reverse_op(conn, &device, &actor, &workspace_id, &ops, &target)
}

/// 批量撤销：AI 一次写入的多个 op 可整体回滚，返回成功撤销的数量。
pub fn undo_ops(conn: &Connection, op_ids: &[String]) -> AnyResult<usize> {
    if op_ids.is_empty() {
        return Ok(0);
    }
    let workspace_id = active_workspace(conn);
    let ops = storage::load_ops(conn)?;
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    let mut count = 0usize;
    for op_id in op_ids {
        if let Some(target) = ops.iter().find(|op| &op.op_id == op_id).cloned() {
            reverse_op(conn, &device, &actor, &workspace_id, &ops, &target)?;
            count += 1;
        }
    }
    Ok(count)
}
