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
    if crate::core_domain::is_fallback_list(list_id, &workspace_id) {
        return Err(anyhow!("兜底清单「全部」不能改名或改色"));
    }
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

/// 按需创建兜底清单（`<workspace>-all`）：承接「失去全部分类」的任务。
///
/// 不预置进 `DEFAULT_LISTS`，因为三端种子必须逐字一致；只在第一次删除分类时才出现。
/// 返回兜底清单 id。
fn ensure_fallback_list(
    conn: &Connection,
    device: &str,
    actor: &str,
    workspace_id: &str,
    projection: &crate::core_domain::Projection,
) -> AnyResult<String> {
    let fallback_id = crate::core_domain::all_list_id(workspace_id);
    if projection.lists.iter().any(|list| list.id == fallback_id) {
        return Ok(fallback_id);
    }
    let order = projection.lists.len() as f64;
    let created = chrono::Local::now().to_rfc3339();
    for (field, value) in [
        ("__created", json!(created)),
        ("workspace_id", json!(workspace_id)),
        ("name", json!(FALLBACK_LIST_NAME)),
        ("color", json!(FALLBACK_LIST_COLOR)),
        ("order", json!(order)),
    ] {
        append(
            conn,
            device,
            actor,
            workspace_id,
            "list",
            &fallback_id,
            "set",
            field,
            value,
            "human",
            None,
        )?;
    }
    Ok(fallback_id)
}

/// 兜底清单的名称与颜色：客户端会显示成「全部」分类。
pub const FALLBACK_LIST_NAME: &str = "全部";
const FALLBACK_LIST_COLOR: &str = "#64748B";

/// 删除清单：被删分类的任务转入兜底清单「全部」，再写墓碑 op。
///
/// 语义约束：**有且只有**「失去全部分类」的任务会进入兜底。
/// 多分类任务移除被删分类后若仍有其他分类，则保留剩余分类（`list_id` 跟随首个剩余分类）。
/// 返回转入兜底的任务数量，供 UI 提示。
pub fn delete_list(conn: &Connection, list_id: &str) -> AnyResult<usize> {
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
    if list.fallback == Some(true) || crate::core_domain::is_fallback_list(list_id, &workspace_id) {
        return Err(anyhow!("兜底清单「全部」不能删除"));
    }
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    require_role(conn, &workspace_id, &actor, &["owner"])?;

    // 受影响任务：主分类是它，或分类关联里含它。
    let affected: Vec<_> = projection
        .tasks
        .iter()
        .filter(|task| task.list_id == list_id || task.category_ids.iter().any(|id| id == list_id))
        .collect();
    let fallback_id = if affected.is_empty() {
        None
    } else {
        Some(ensure_fallback_list(
            conn,
            &device,
            &actor,
            &workspace_id,
            &projection,
        )?)
    };

    let mut moved = 0usize;
    for task in affected {
        // 移除被删分类的关联：关联存在就 REMOVE，避免残留指向墓碑。
        if task.category_ids.iter().any(|id| id == list_id) {
            append(
                conn,
                &device,
                &actor,
                &workspace_id,
                "task",
                &task.id,
                "remove",
                "__tag",
                json!(list_id),
                "human",
                None,
            )?;
        }
        let remaining: Vec<&String> = task
            .category_ids
            .iter()
            .filter(|id| id.as_str() != list_id)
            .collect();
        let target = match remaining.first() {
            // 还有其他分类：主分类跟随首个剩余分类，任务不进入兜底。
            Some(next) => next.to_string(),
            // 只剩这一个分类：任务失去全部分类，转入兜底「全部」。
            None => {
                moved += 1;
                fallback_id.clone().unwrap_or_else(|| {
                    crate::core_domain::all_list_id(&workspace_id)
                })
            }
        };
        if task.list_id != target {
            append(
                conn,
                &device,
                &actor,
                &workspace_id,
                "task",
                &task.id,
                "set",
                "list_id",
                json!(target),
                "human",
                None,
            )?;
        }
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
    )?;
    Ok(moved)
}
