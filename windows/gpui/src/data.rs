//! 真实数据加载：从 `todo-windows` 的 SQLite op_log 投影出主窗口需要的数据。
//!
//! 只读、不写；后续交互（勾选、新建）通过 services 层写 op。

use chrono::Local;
use todo_windows_lib::{core_domain::Projection, storage};

pub struct Snapshot {
    pub workspace: String,
    pub user: String,
    pub lists: Vec<SideItem>,
    pub total_count: usize,
    pub tags: Vec<SideItem>,
    pub today: Vec<TaskView>,
    pub completed: Vec<TaskView>,
    pub open_count: usize,
    pub done_count: usize,
}

#[allow(dead_code)]
pub struct SideItem {
    pub id: String,
    pub name: String,
    pub color: u32,
    pub count: usize,
}

pub struct TaskView {
    pub title: String,
    pub meta: String,
    pub done: bool,
    pub priority: u32,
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

pub fn load() -> Option<Snapshot> {
    let data_dir = storage::resolve_data_dir(None);
    let conn = storage::open(&data_dir.join(storage::DB_FILE)).ok()?;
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

    let mut today = Vec::new();
    let mut completed = Vec::new();
    for task in &projection.tasks {
        let done = task.status == "done";
        if done {
            let is_today = task
                .completed_at
                .as_deref()
                .and_then(local_day)
                .map(|day| day == today_prefix)
                .unwrap_or(false);
            if is_today {
                completed.push(TaskView {
                    title: task.title.clone(),
                    meta: task_meta(&projection, task),
                    done: true,
                    priority: priority_color(&task.priority),
                });
            }
        } else if started(task, &now) {
            today.push(TaskView {
                title: task.title.clone(),
                meta: task_meta(&projection, task),
                done: false,
                priority: priority_color(&task.priority),
            });
        }
    }
    today.sort_by(|a, b| a.title.cmp(&b.title));
    completed.sort_by(|a, b| a.title.cmp(&b.title));

    let total_count = projection.tasks.iter().filter(|task| task.status != "done").count();

    Some(Snapshot {
        workspace: workspace_name,
        user: user_name,
        lists,
        total_count,
        tags,
        open_count: today.len(),
        done_count: completed.len(),
        today,
        completed,
    })
}
