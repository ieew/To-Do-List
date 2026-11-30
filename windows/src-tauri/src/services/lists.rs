//! 清单（分类）用例：新建 / 改字段 / 删除。

use crate::services::common::{
    build_projection, clean_color, clean_text, require_role, validate_order, append,
};
use crate::storage;
use anyhow::{anyhow, Result as AnyResult};
use rusqlite::Connection;
use serde_json::{json, Value};
use uuid::Uuid;

/// 新建清单：写 __created/workspace_id/name/color/order 五条 op。
pub fn create_list(conn: &Connection, name: &str, color: Option<&str>) -> AnyResult<String> {
    let name = clean_text(name, 60, "清单名称")?;
    let color = match color {
        Some(raw) => clean_color(raw, "清单颜色")?,
        None => "#3B82F6".to_string(),
    };
    let workspace_id = crate::services::common::active_workspace(conn);
    let list_id = format!("list-{}", &Uuid::new_v4().to_string()[..8]);
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    require_role(conn, &workspace_id, &actor, &["owner"])?;
    let order = build_projection(conn, &workspace_id)?.lists.len() as f64;
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "list",
        &list_id,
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
        "list",
        &list_id,
        "set",
        "workspace_id",
        json!(workspace_id),
        "human",
        None,
    )?;
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "list",
        &list_id,
        "set",
        "name",
        json!(name),
        "human",
        None,
    )?;
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "list",
        &list_id,
        "set",
        "color",
        json!(color),
        "human",
        None,
    )?;
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "list",
        &list_id,
        "set",
        "order",
        json!(order),
        "human",
        None,
    )?;
    Ok(list_id)
}

/// 修改清单字段：name / color / order。
pub fn update_list_field(conn: &Connection, list_id: &str, field: &str, value: &Value) -> AnyResult<()> {
    let workspace_id = crate::services::common::active_workspace(conn);
    let projection = build_projection(conn, &workspace_id)?;
    projection
        .lists
        .iter()
        .find(|list| list.id == list_id)
        .ok_or_else(|| anyhow!("清单不存在"))?;
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    require_role(conn, &workspace_id, &actor, &["owner", "editor"])?;
    let (field, value) = match field {
        "name" => (
            "name",
            json!(clean_text(value.as_str().unwrap_or_default(), 60, "清单名称")?),
        ),
        "color" => (
            "color",
            json!(clean_color(value.as_str().unwrap_or_default(), "清单颜色")?),
        ),
        "order" => ("order", validate_order(value)?),
        _ => return Err(anyhow!("不支持的清单字段")),
    };
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "list",
        list_id,
        "set",
        field,
        value,
        "human",
        None,
    )
}

/// 删除清单：任务先迁到智能清单（今天），再写墓碑 op。
pub fn delete_list(conn: &Connection, list_id: &str) -> AnyResult<()> {
    let workspace_id = crate::services::common::active_workspace(conn);
    let projection = build_projection(conn, &workspace_id)?;
    let list = projection
        .lists
        .iter()
        .find(|item| item.id == list_id)
        .ok_or_else(|| anyhow!("清单不存在"))?;
    if list.smart == Some(true) {
        return Err(anyhow!("智能清单不能删除"));
    }
    let today = projection
        .lists
        .iter()
        .find(|item| item.smart == Some(true))
        .map(|item| item.id.clone())
        .ok_or_else(|| anyhow!("当前工作区缺少今天清单"))?;
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    require_role(conn, &workspace_id, &actor, &["owner"])?;

    // 删除前把任务迁到智能清单，避免任务指向不存在的清单。
    for task in projection
        .tasks
        .iter()
        .filter(|task| task.list_id == list_id)
    {
        append(
            conn,
            &device,
            &actor,
            &workspace_id,
            "task",
            &task.id,
            "set",
            "list_id",
            json!(today),
            "human",
            None,
        )?;
    }
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "list",
        list_id,
        "set",
        "__deleted",
        json!(true),
        "human",
        None,
    )
}
