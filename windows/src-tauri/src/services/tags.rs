//! 标签（附加分类标记）用例：新建 / 改字段 / 删除。
//!
//! 分类（kind=category）由清单派生，不在这里编辑；这里只处理用户自建的附加标签。

use crate::services::common::{append, build_projection, clean_color, clean_text, require_role};
use crate::storage;
use anyhow::{anyhow, Result as AnyResult};
use rusqlite::Connection;
use serde_json::{json, Value};
use uuid::Uuid;

/// 新建标签：写 __created/workspace_id/name/bg/fg/show_in_sidebar。
pub fn create_tag(
    conn: &Connection,
    name: &str,
    bg: Option<&str>,
    fg: Option<&str>,
) -> AnyResult<String> {
    let name = clean_text(name, 60, "标签名称")?;
    let bg = match bg {
        Some(raw) => clean_color(raw, "标签背景色")?,
        None => "#EFF6FF".to_string(),
    };
    let fg = match fg {
        Some(raw) => clean_color(raw, "标签前景色")?,
        None => "#2563EB".to_string(),
    };
    let workspace_id = crate::services::common::active_workspace(conn);
    let tag_id = format!("tag-{}", &Uuid::new_v4().to_string()[..8]);
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    require_role(conn, &workspace_id, &actor, &["owner"])?;
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "tag",
        &tag_id,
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
        "tag",
        &tag_id,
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
        "tag",
        &tag_id,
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
        "tag",
        &tag_id,
        "set",
        "bg",
        json!(bg),
        "human",
        None,
    )?;
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "tag",
        &tag_id,
        "set",
        "fg",
        json!(fg),
        "human",
        None,
    )?;
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "tag",
        &tag_id,
        "set",
        "show_in_sidebar",
        json!(true),
        "human",
        None,
    )?;
    Ok(tag_id)
}

/// 修改标签字段：name / bg / fg / showInSidebar。
pub fn update_tag_field(conn: &Connection, tag_id: &str, field: &str, value: &Value) -> AnyResult<()> {
    let workspace_id = crate::services::common::active_workspace(conn);
    let projection = build_projection(conn, &workspace_id)?;
    projection
        .tags
        .iter()
        .find(|tag| tag.id == tag_id)
        .ok_or_else(|| anyhow!("标签不存在"))?;
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    require_role(conn, &workspace_id, &actor, &["owner", "editor"])?;
    let (field, value) = match field {
        "name" => (
            "name",
            json!(clean_text(value.as_str().unwrap_or_default(), 60, "标签名称")?),
        ),
        "bg" => (
            "bg",
            json!(clean_color(value.as_str().unwrap_or_default(), "标签背景色")?),
        ),
        "fg" => (
            "fg",
            json!(clean_color(value.as_str().unwrap_or_default(), "标签前景色")?),
        ),
        "showInSidebar" | "show_in_sidebar" => {
            let flag = value
                .as_bool()
                .ok_or_else(|| anyhow!("侧栏显示必须是布尔值"))?;
            ("show_in_sidebar", json!(flag))
        }
        _ => return Err(anyhow!("不支持的标签字段")),
    };
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "tag",
        tag_id,
        "set",
        field,
        value,
        "human",
        None,
    )
}

/// 删除标签：写墓碑 op；任务上的 tag_ids 保留已删标签 id（与共享 testvector 一致）。
pub fn delete_tag(conn: &Connection, tag_id: &str) -> AnyResult<()> {
    let workspace_id = crate::services::common::active_workspace(conn);
    let projection = build_projection(conn, &workspace_id)?;
    projection
        .tags
        .iter()
        .find(|tag| tag.id == tag_id)
        .ok_or_else(|| anyhow!("标签不存在"))?;
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    require_role(conn, &workspace_id, &actor, &["owner"])?;
    append(
        conn,
        &device,
        &actor,
        &workspace_id,
        "tag",
        tag_id,
        "set",
        "__deleted",
        json!(true),
        "human",
        None,
    )
}
