//! 真实数据加载与写回：从 `todo-windows` 的 SQLite op_log 投影出主窗口数据。
//!
//! 读走 `storage::build_projection`；勾选完成走 `services::tasks::update_task_field`。

use chrono::Local;
use serde_json::json;
use todo_windows_lib::{core_domain::Projection, services::tasks, storage};

pub struct Snapshot {
    pub workspace: String,
    pub workspace_id: String,
    pub user: String,
    pub lists: Vec<SideItem>,
    pub tags: Vec<SideItem>,
    pub open: Vec<TaskView>,
    pub done: Vec<TaskView>,
}

pub struct SideItem {
    pub id: String,
    pub name: String,
    pub color: u32,
    pub count: usize,
}

#[derive(Clone)]
pub struct TaskView {
    pub id: String,
    pub title: String,
    pub notes: String,
    pub meta: String,
    pub priority_text: String,
    pub due_label: String,
    pub category_ids: Vec<String>,
    pub started: bool,
    pub done: bool,
    pub priority: u32,
}

/// 与 Tauri 版一致：今天 / 明天 / 本周内周X / 更远显示月日，后跟 HH:MM。
fn due_label(iso: &str) -> String {
    use chrono::Datelike;

    let Ok(dt) = chrono::DateTime::parse_from_rfc3339(iso) else {
        return String::new();
    };
    let local = dt.with_timezone(&Local);
    let today = Local::now().date_naive();
    let day = local.date_naive();
    let days = (day - today).num_days();
    let day_text = if days == 0 {
        "今天".to_string()
    } else if days == 1 {
        "明天".to_string()
    } else if days == -1 {
        "昨天".to_string()
    } else if (0..=6).contains(&days) {
        const WEEK: [&str; 7] = ["周一", "周二", "周三", "周四", "周五", "周六", "周日"];
        WEEK[day.weekday().num_days_from_monday() as usize].to_string()
    } else {
        format!("{}月{}日", day.month(), day.day())
    };
    format!("{} {}", day_text, local.format("%H:%M"))
}

fn priority_text(priority: &str) -> String {
    match priority {
        "high" => "高".into(),
        "low" => "低".into(),
        _ => "中".into(),
    }
}

pub fn priority_color(priority: &str) -> u32 {
    match priority {
        "high" => 0xEF4444,
        "low" => 0x3B82F6,
        _ => 0xF59E0B,
    }
}

fn parse_color(hex: &str) -> Option<u32> {
    let hex = hex.trim().trim_start_matches('#');
    if hex.len() != 6 {
        return None;
    }
    u32::from_str_radix(hex, 16).ok()
}

fn local_day(iso: &str) -> Option<String> {
    chrono::DateTime::parse_from_rfc3339(iso)
        .ok()
        .map(|dt| dt.with_timezone(&Local).format("%Y-%m-%d").to_string())
}

fn started(task: &todo_windows_lib::core_domain::Task, now: &str) -> bool {
    task.start_at.as_deref().map(|s| s <= now).unwrap_or(true)
}

fn list_name(projection: &Projection, list_id: &str) -> Option<String> {
    projection
        .lists
        .iter()
        .find(|list| list.id == list_id)
        .map(|list| list.name.clone())
}

fn tag_name(projection: &Projection, tag_id: &str) -> Option<String> {
    projection
        .tags
        .iter()
        .find(|tag| tag.id == tag_id)
        .map(|tag| tag.name.clone())
}

fn task_meta(projection: &Projection, task: &todo_windows_lib::core_domain::Task) -> String {
    let mut parts = Vec::new();
    let categories = if task.category_ids.is_empty() {
        list_name(projection, &task.list_id)
            .map(|name| vec![name])
            .unwrap_or_default()
    } else {
        task.category_ids
            .iter()
            .filter_map(|id| list_name(projection, id))
            .collect()
    };
    if !categories.is_empty() {
        parts.push(categories.join("/"));
    }
    for tag_id in &task.tag_ids {
        if let Some(name) = tag_name(projection, tag_id) {
            parts.push(format!("#{name}"));
        }
    }
    parts.join(" · ")
}

fn open_conn() -> Option<rusqlite::Connection> {
    let data_dir = storage::resolve_data_dir(None);
    storage::open(&data_dir.join(storage::DB_FILE)).ok()
}

pub fn load() -> Option<Snapshot> {
    let conn = open_conn()?;
    storage::seed_if_empty(&conn).ok()?;

    let workspace_id = storage::active_workspace_id(&conn).or_else(|| {
        let mut ids = Vec::new();
        if let Ok(rows) = storage::load_all_ops(&conn) {
            for op in rows {
                if op.entity_type == "workspace" && op.field == "name" && !ids.contains(&op.entity_id)
                {
                    ids.push(op.entity_id.clone());
                }
            }
        }
        ids.into_iter().next()
    })?;

    let projection = storage::build_projection(&conn, &workspace_id).ok()?;
    let workspace_name = projection
        .workspaces
        .iter()
        .find(|workspace| workspace.id == workspace_id)
        .map(|workspace| workspace.name.clone())
        .unwrap_or_else(|| "我的空间".into());
    let user_name = projection
        .members
        .iter()
        .find(|member| member.id == projection.current_user_id)
        .map(|member| member.name.clone())
        .unwrap_or_else(|| "我".into());

    let now = Local::now().to_rfc3339();
    let today_prefix = Local::now().format("%Y-%m-%d").to_string();

    let mut lists = Vec::new();
    lists.push(SideItem {
        id: "today".into(),
        name: "今天".into(),
        color: 0x3B82F6,
        count: projection
            .tasks
            .iter()
            .filter(|task| task.status != "done" && started(task, &now))
            .count(),
    });
    for list in projection.lists.iter().filter(|list| list.smart != Some(true)) {
        let count = projection
            .tasks
            .iter()
            .filter(|task| task.status != "done")
            .filter(|task| task.list_id == list.id || task.category_ids.iter().any(|id| id == &list.id))
            .count();
        lists.push(SideItem {
            id: list.id.clone(),
            name: list.name.clone(),
            color: parse_color(&list.color).unwrap_or(0x3B82F6),
            count,
        });
    }
    lists.push(SideItem {
        id: "all".into(),
        name: "全部".into(),
        color: 0x64748B,
        count: projection.tasks.iter().filter(|task| task.status != "done").count(),
    });

    let tags: Vec<SideItem> = projection
        .tags
        .iter()
        .filter(|tag| tag.kind == "tag" && tag.show_in_sidebar == Some(true))
        .map(|tag| SideItem {
            id: tag.id.clone(),
            name: tag.name.clone(),
            color: parse_color(&tag.fg).unwrap_or(0xF59E0B),
            count: projection
                .tasks
                .iter()
                .filter(|task| task.status != "done" && task.tag_ids.iter().any(|id| id == &tag.id))
                .count(),
        })
        .collect();

    let mut open = Vec::new();
    let mut done = Vec::new();
    for task in &projection.tasks {
        if task.status == "done" {
            let is_today = task
                .completed_at
                .as_deref()
                .and_then(local_day)
                .map(|day| day == today_prefix)
                .unwrap_or(false);
            if is_today {
                done.push(TaskView {
                    id: task.id.clone(),
                    title: task.title.clone(),
                    notes: task.notes.clone(),
                    meta: task_meta(&projection, task),
                    priority_text: priority_text(&task.priority),
                    due_label: task.due_at.as_deref().map(due_label).unwrap_or_default(),
                    category_ids: task.category_ids.clone(),
                    started: true,
                    done: true,
                    priority: priority_color(&task.priority),
                });
            }
        } else {
            open.push(TaskView {
                id: task.id.clone(),
                title: task.title.clone(),
                notes: task.notes.clone(),
                meta: task_meta(&projection, task),
                priority_text: priority_text(&task.priority),
                due_label: task.due_at.as_deref().map(due_label).unwrap_or_default(),
                category_ids: task.category_ids.clone(),
                started: started(task, &now),
                done: false,
                priority: priority_color(&task.priority),
            });
        }
    }
    open.sort_by(|a, b| a.title.cmp(&b.title));
    done.sort_by(|a, b| a.title.cmp(&b.title));

    Some(Snapshot {
        workspace: workspace_name,
        workspace_id,
        user: user_name,
        lists,
        tags,
        open,
        done,
    })
}

/// 勾选/取消完成：写一条 status op，成功返回 true。
pub fn set_done(workspace_id: &str, task_id: &str, done: bool) -> bool {
    let Some(conn) = open_conn() else {
        return false;
    };
    let status = if done { "done" } else { "todo" };
    tasks::update_task_field(&conn, workspace_id, task_id, "status", json!(status)).is_ok()
}

/// 新建任务：标题 + 归属分类（清单 id），成功返回 true。
pub fn create_task(workspace_id: &str, title: &str, category_id: &str) -> bool {
    let Some(conn) = open_conn() else {
        return false;
    };
    let input = tasks::CreateTaskInput {
        title: title.to_string(),
        notes: String::new(),
        start_at: None,
        due_at: None,
        remind_at: None,
        priority: None,
        list_id: Some(category_id.to_string()),
        category_ids: vec![category_id.to_string()],
        tag_ids: Vec::new(),
        source: Some("human".into()),
        subtasks: Vec::new(),
        model: None,
    };
    tasks::create_task(&conn, workspace_id, &input).is_ok()
}

/// 修改标题。
pub fn set_title(workspace_id: &str, task_id: &str, title: &str) -> bool {
    let Some(conn) = open_conn() else {
        return false;
    };
    tasks::update_task_field(&conn, workspace_id, task_id, "title", json!(title)).is_ok()
}

/// 修改备注。
pub fn set_notes(workspace_id: &str, task_id: &str, notes: &str) -> bool {
    let Some(conn) = open_conn() else {
        return false;
    };
    tasks::update_task_field(&conn, workspace_id, task_id, "notes", json!(notes)).is_ok()
}

/// 删除任务（写墓碑）。
pub fn delete_task(workspace_id: &str, task_id: &str) -> bool {
    let Some(conn) = open_conn() else {
        return false;
    };
    tasks::delete_task(&conn, workspace_id, task_id).is_ok()
}
