//! 任务写入服务：新建、字段更新、删除、排序、子任务。
//!
//! 所有函数接收 `&Connection` 与显式的 `workspace_id`，不含 Tauri 依赖。

use crate::services::common::{
    active_workspace, append, build_projection, default_list_id, map_field, next_task_order,
};
use crate::storage;
use anyhow::{anyhow, Result as AnyResult};
use rusqlite::Connection;
use serde::Deserialize;
use serde_json::{json, Value};
use uuid::Uuid;

#[derive(Debug, Deserialize, specta::Type)]
#[serde(rename_all = "camelCase")]
pub struct CreateTaskInput {
    pub title: String,
    #[serde(default)]
    pub notes: String,
    #[serde(default)]
    pub start_at: Option<String>,
    #[serde(default)]
    pub due_at: Option<String>,
    #[serde(default)]
    pub remind_at: Option<String>,
    #[serde(default)]
    pub priority: Option<String>,
    #[serde(default)]
    pub list_id: Option<String>,
    /// 系统级分类（清单 id）：至少一个；为空时退化为 list_id。
    #[serde(default)]
    pub category_ids: Vec<String>,
    #[serde(default)]
    pub tag_ids: Vec<String>,
    #[serde(default)]
    pub source: Option<String>,
    #[serde(default)]
    pub subtasks: Vec<String>,
    #[serde(default)]
    pub model: Option<String>,
}

pub fn create_task(
    conn: &Connection,
    workspace_id: &str,
    input: &CreateTaskInput,
) -> AnyResult<String> {
    let title = input.title.trim().to_string();
    if title.is_empty() {
        return Err(anyhow!("任务标题不能为空"));
    }
    let task_id = format!("task-{}", &Uuid::new_v4().to_string()[..8]);
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    let source = input.source.as_deref().unwrap_or("human");
    let list_id = match input.list_id.clone() {
        Some(id) if !id.is_empty() => id,
        _ => default_list_id(conn, workspace_id)?,
    };
    // 分类必填：至少一个系统级分类；未显式给出时退化为清单（旧客户端兼容）。
    let mut category_ids: Vec<String> = input
        .category_ids
        .iter()
        .filter(|id| !id.is_empty())
        .cloned()
        .collect();
    if category_ids.is_empty() {
        category_ids.push(list_id.clone());
    }
    let order = next_task_order(conn, workspace_id)?;
    // 未显式指定开始时间时，默认取创建任务的当天时间（即当前时刻）。
    let start_at = input
        .start_at
        .clone()
        .filter(|value| !value.is_empty())
        .unwrap_or_else(|| chrono::Local::now().to_rfc3339());

    append(
        conn,
        &device,
        &actor,
        workspace_id,
        "task",
        &task_id,
        "set",
        "__created",
        json!(chrono::Local::now().to_rfc3339()),
        source,
        input.model.as_deref(),
    )?;
    for (field, value) in [
        ("title", json!(title)),
        ("notes", json!(input.notes.clone())),
        ("start_at", json!(start_at)),
        ("due_at", json!(input.due_at.clone())),
        ("remind_at", json!(input.remind_at.clone())),
        (
            "priority",
            json!(input.priority.clone().unwrap_or_else(|| "mid".to_string())),
        ),
        ("status", json!("todo")),
        ("list_id", json!(list_id)),
        ("order", json!(order)),
    ] {
        append(
            conn,
            &device,
            &actor,
            workspace_id,
            "task",
            &task_id,
            "set",
            field,
            value,
            source,
            input.model.as_deref(),
        )?;
    }

    for category_id in &category_ids {
        append(
            conn,
            &device,
            &actor,
            workspace_id,
            "task",
            &task_id,
            "add",
            "__tag",
            json!(category_id),
            source,
            input.model.as_deref(),
        )?;
    }
    for tag_id in &input.tag_ids {
        append(
            conn,
            &device,
            &actor,
            workspace_id,
            "task",
            &task_id,
            "add",
            "__tag",
            json!(tag_id),
            source,
            input.model.as_deref(),
        )?;
    }
    for (index, text) in input.subtasks.iter().enumerate() {
        let sub_id = format!("sub-{}", &Uuid::new_v4().to_string()[..8]);
        append(
            conn,
            &device,
            &actor,
            workspace_id,
            "task",
            &task_id,
            "add",
            "__subtask",
            json!(sub_id),
            source,
            input.model.as_deref(),
        )?;
        append(
            conn,
            &device,
            &actor,
            workspace_id,
            "task",
            &task_id,
            "set",
            &format!("__subtask:{sub_id}:text"),
            json!(text),
            source,
            input.model.as_deref(),
        )?;
        append(
            conn,
            &device,
            &actor,
            workspace_id,
            "task",
            &task_id,
            "set",
            &format!("__subtask:{sub_id}:done"),
            json!(false),
            source,
            input.model.as_deref(),
        )?;
        append(
            conn,
            &device,
            &actor,
            workspace_id,
            "task",
            &task_id,
            "set",
            &format!("__subtask:{sub_id}:order"),
            json!(index as f64),
            source,
            input.model.as_deref(),
        )?;
    }
    Ok(task_id)
}

pub fn update_task_field(
    conn: &Connection,
    workspace_id: &str,
    task_id: &str,
    field: &str,
    value: Value,
) -> AnyResult<()> {
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    let projection = build_projection(conn, workspace_id)?;
    let task = projection
        .tasks
        .iter()
        .find(|item| item.id == task_id)
        .ok_or_else(|| anyhow!("任务不存在或不属于当前工作区"))?;

    if field == "categoryIds" {
        let next: Vec<String> = value
            .as_array()
            .map(|items| {
                items
                    .iter()
                    .filter_map(|item| item.as_str().map(|s| s.to_string()))
                    .collect()
            })
            .unwrap_or_default();
        if next.is_empty() {
            return Err(anyhow!("任务至少需要一个分类"));
        }
        for category_id in next
            .iter()
            .filter(|id| !task.category_ids.contains(id))
        {
            append(
                conn,
                &device,
                &actor,
                workspace_id,
                "task",
                task_id,
                "add",
                "__tag",
                json!(category_id),
                "human",
                None,
            )?;
        }
        for category_id in task
            .category_ids
            .iter()
            .filter(|id| !next.contains(id))
        {
            append(
                conn,
                &device,
                &actor,
                workspace_id,
                "task",
                task_id,
                "remove",
                "__tag",
                json!(category_id),
                "human",
                None,
            )?;
        }
        // 主分类随第一个分类走，保持 list_id 与分类一致。
        if task.list_id != next[0] {
            append(
                conn,
                &device,
                &actor,
                workspace_id,
                "task",
                task_id,
                "set",
                "list_id",
                json!(next[0]),
                "human",
                None,
            )?;
        }
        return Ok(());
    }

    if field == "tagIds" {
        let next: Vec<String> = value
            .as_array()
            .map(|items| {
                items
                    .iter()
                    .filter_map(|item| item.as_str().map(|s| s.to_string()))
                    .collect()
            })
            .unwrap_or_default();
        for tag_id in next.iter().filter(|id| !task.tag_ids.contains(id)) {
            append(
                conn,
                &device,
                &actor,
                workspace_id,
                "task",
                task_id,
                "add",
                "__tag",
                json!(tag_id),
                "human",
                None,
            )?;
        }
        for tag_id in task.tag_ids.iter().filter(|id| !next.contains(id)) {
            append(
                conn,
                &device,
                &actor,
                workspace_id,
                "task",
                task_id,
                "remove",
                "__tag",
                json!(tag_id),
                "human",
                None,
            )?;
        }
        return Ok(());
    }

    append(
        conn,
        &device,
        &actor,
        workspace_id,
        "task",
        task_id,
        "set",
        map_field(field),
        value,
        "human",
        None,
    )?;
    // 提醒时间变化后清空本地触发记录，避免旧记录压制新提醒。
    if map_field(field) == "remind_at" {
        storage::clear_task_local(conn, task_id)?;
    }
    Ok(())
}

pub fn delete_task(conn: &Connection, workspace_id: &str, task_id: &str) -> AnyResult<()> {
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    append(
        conn,
        &device,
        &actor,
        workspace_id,
        "task",
        task_id,
        "set",
        "__deleted",
        json!(true),
        "human",
        None,
    )?;
    // 删除任务时一并清掉本地提醒态，避免遗留 deferred 记录。
    storage::clear_task_local(conn, task_id)?;
    Ok(())
}

pub fn reorder_task(
    conn: &Connection,
    workspace_id: &str,
    task_id: &str,
    target_id: &str,
) -> AnyResult<()> {
    if task_id == target_id {
        return Ok(());
    }
    let projection = build_projection(conn, workspace_id)?;
    let mut tasks = projection.tasks;
    let from = tasks
        .iter()
        .position(|task| task.id == task_id)
        .ok_or_else(|| anyhow!("未找到被拖拽任务"))?;
    let to = tasks
        .iter()
        .position(|task| task.id == target_id)
        .ok_or_else(|| anyhow!("未找到目标任务"))?;
    let moved = tasks.remove(from);
    let insert_at = to.min(tasks.len());
    tasks.insert(insert_at, moved);

    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    for (index, task) in tasks.iter().enumerate() {
        if (task.order - index as f64).abs() > f64::EPSILON {
            append(
                conn,
                &device,
                &actor,
                workspace_id,
                "task",
                &task.id,
                "set",
                "order",
                json!(index as f64),
                "human",
                None,
            )?;
        }
    }
    Ok(())
}

pub fn add_subtask(
    conn: &Connection,
    workspace_id: &str,
    task_id: &str,
    text: &str,
) -> AnyResult<String> {
    let clean = text.trim().to_string();
    if clean.is_empty() {
        return Err(anyhow!("子任务内容不能为空"));
    }
    let subtask_id = format!("sub-{}", &Uuid::new_v4().to_string()[..8]);
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    let projection = build_projection(conn, workspace_id)?;
    let task = projection
        .tasks
        .iter()
        .find(|item| item.id == task_id)
        .ok_or_else(|| anyhow!("任务不存在"))?;
    append(
        conn,
        &device,
        &actor,
        workspace_id,
        "task",
        task_id,
        "add",
        "__subtask",
        json!(subtask_id),
        "human",
        None,
    )?;
    append(
        conn,
        &device,
        &actor,
        workspace_id,
        "task",
        task_id,
        "set",
        &format!("__subtask:{subtask_id}:text"),
        json!(clean),
        "human",
        None,
    )?;
    append(
        conn,
        &device,
        &actor,
        workspace_id,
        "task",
        task_id,
        "set",
        &format!("__subtask:{subtask_id}:done"),
        json!(false),
        "human",
        None,
    )?;
    append(
        conn,
        &device,
        &actor,
        workspace_id,
        "task",
        task_id,
        "set",
        &format!("__subtask:{subtask_id}:order"),
        json!(task.subtasks.len() as f64),
        "human",
        None,
    )?;
    Ok(subtask_id)
}

pub fn toggle_subtask(
    conn: &Connection,
    workspace_id: &str,
    task_id: &str,
    subtask_id: &str,
) -> AnyResult<()> {
    let projection = build_projection(conn, workspace_id)?;
    let task = projection
        .tasks
        .iter()
        .find(|item| item.id == task_id)
        .ok_or_else(|| anyhow!("任务不存在"))?;
    let subtask = task
        .subtasks
        .iter()
        .find(|item| item.id == subtask_id)
        .ok_or_else(|| anyhow!("子任务不存在"))?;
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    append(
        conn,
        &device,
        &actor,
        workspace_id,
        "task",
        task_id,
        "set",
        &format!("__subtask:{subtask_id}:done"),
        json!(!subtask.done),
        "human",
        None,
    )
}

pub fn remove_subtask(
    conn: &Connection,
    workspace_id: &str,
    task_id: &str,
    subtask_id: &str,
) -> AnyResult<()> {
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    append(
        conn,
        &device,
        &actor,
        workspace_id,
        "task",
        task_id,
        "remove",
        "__subtask",
        json!(subtask_id),
        "human",
        None,
    )
}

/// 供默认清单与工作区无关的调用方使用（例如 GPUI 启动时的引导）。
pub fn current_workspace(conn: &Connection) -> String {
    active_workspace(conn)
}
