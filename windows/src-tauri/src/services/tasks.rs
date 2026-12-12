//! 任务写入服务：新建、字段更新、删除、排序、子任务，以及复杂任务树命令。
//!
//! 所有函数接收 `&Connection` 与显式的 `workspace_id`，不含 Tauri 依赖。

use crate::core_domain::{Projection, Task};
use crate::services::common::{
    append, build_projection, default_list_id, map_field, next_task_order, validate_order,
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
    /// 新建复杂任务入口：创建即挂到这个父任务下；空表示顶层任务。
    #[serde(default)]
    pub parent_task_id: Option<String>,
    /// 在父任务详情里的位置；缺省时排在末尾（该父现有最大位置 + 1）。
    #[serde(default)]
    pub branch_order: Option<f64>,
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
    // 新建即挂载：父任务必须已存在且与当前工作区一致（投影里取不到已删除或别的工作区的
    // 任务），否则新任务会立刻成为孤儿。任务 ID 到下面才生成，所以新建不可能自引用或成环。
    let placement = match input
        .parent_task_id
        .as_deref()
        .map(str::trim)
        .filter(|value| !value.is_empty())
    {
        Some(parent_id) => {
            let projection = build_projection(conn, workspace_id)?;
            let parent = find_task(&projection, parent_id, "父任务")?;
            let branch_order = match input.branch_order {
                Some(value) => validate_order(&json!(value))?,
                None => json!(next_branch_order(&projection, parent)),
            };
            Some((
                parent.id.clone(),
                branch_order.as_f64().unwrap_or(0.0),
            ))
        }
        None => None,
    };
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

    // 父子归属与分支位置是任务属性：与创建同事务写入，避免「先有任务、后挂载」的中间态。
    if let Some((parent_task_id, branch_order)) = &placement {
        for (field, value) in [
            ("parent_task_id", json!(parent_task_id)),
            ("branch_order", json!(branch_order)),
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

/* ------------------------ 同父直接子项排序 ------------------------ */

/// 相邻两项位置值的最小间隔：小于它说明浮点已无法区分先后，改用批量等距重排。
pub const MIN_BRANCH_ORDER_GAP: f64 = 1e-6;

/// 同一父任务下直接子项的类型。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum BranchChildKind {
    /// 清单步骤：位置写父任务的 `__subtask:<id>:order`。
    Step,
    /// 完整子任务：位置写自身 `branch_order`。
    Task,
}

/// 混排序列里的一项。步骤与完整子任务共用一条序列，位置字段各自独立。
#[derive(Clone, Debug, PartialEq)]
pub struct BranchChild {
    pub id: String,
    pub kind: BranchChildKind,
    pub order: f64,
}

impl BranchChildKind {
    /// 同位置时的先后：清单步骤固定排在完整子任务之前（与三端投影同一口径）。
    fn rank(self) -> u8 {
        match self {
            BranchChildKind::Step => 0,
            BranchChildKind::Task => 1,
        }
    }
}

/// 按 `(order, kind, id)` 升序排列直接子项。
pub fn sort_branch_children(rows: &mut [BranchChild]) {
    rows.sort_by(|left, right| {
        left.order
            .partial_cmp(&right.order)
            .unwrap_or(std::cmp::Ordering::Equal)
            .then_with(|| left.kind.rank().cmp(&right.kind.rank()))
            .then_with(|| left.id.cmp(&right.id))
    });
}

/// 收集父任务的直接子项：步骤按步骤自身 `order`，完整子任务按 `branch_order`。
///
/// 完整子任务由调用方传入（只含 `parent_id` 指向父任务的存活任务），
/// 步骤取父任务投影里的 `subtasks`。
pub fn collect_branch_children(parent: &Task, child_tasks: &[&Task]) -> Vec<BranchChild> {
    let mut rows: Vec<BranchChild> = parent
        .subtasks
        .iter()
        .map(|step| BranchChild {
            id: step.id.clone(),
            kind: BranchChildKind::Step,
            order: step.order,
        })
        .collect();
    for child in child_tasks {
        rows.push(BranchChild {
            id: child.id.clone(),
            kind: BranchChildKind::Task,
            order: child.branch_order,
        });
    }
    sort_branch_children(&mut rows);
    rows
}

/// 一次排序要写入的位置值。
#[derive(Clone, Debug, PartialEq)]
pub struct BranchMove {
    pub id: String,
    pub kind: BranchChildKind,
    pub order: f64,
}

/// 计算把 `child_id` 移到 `target_index` 之后要写的位置值。
///
/// 只写被移动项，取相邻两项的中间值；`target_index` 是调整后的最终下标，
/// 越界按首/尾夹取。两端（或中间相邻）间隔小于 `MIN_BRANCH_ORDER_GAP` 时，
/// 改为对该父节点的全部直接子项等距重写（0,1,2,…）。位置未变化返回空计划，
/// 不产生无意义的同步 op。
pub fn plan_branch_move(
    sequence: &[BranchChild],
    child_id: &str,
    target_index: usize,
) -> AnyResult<Vec<BranchMove>> {
    let from = sequence
        .iter()
        .position(|row| row.id == child_id)
        .ok_or_else(|| anyhow!("未找到要调整顺序的子项"))?;
    let mut reordered: Vec<BranchChild> = sequence.to_vec();
    let moved = reordered.remove(from);
    let to = target_index.min(reordered.len());
    if to == from {
        return Ok(Vec::new());
    }
    reordered.insert(to, moved.clone());

    let previous = to.checked_sub(1).map(|index| &reordered[index]);
    let next = reordered.get(to + 1);
    let order = match (previous, next) {
        (Some(previous), Some(next)) => (previous.order + next.order) / 2.0,
        (None, Some(next)) => next.order - 1.0,
        (Some(previous), None) => previous.order + 1.0,
        // 空父节点不可达：被移动项至少占一项。
        (None, None) => 0.0,
    };
    let too_tight = match (previous, next) {
        (Some(previous), Some(next)) => (next.order - previous.order).abs() < MIN_BRANCH_ORDER_GAP,
        (None, Some(next)) => (next.order - order).abs() < MIN_BRANCH_ORDER_GAP,
        (Some(previous), None) => (order - previous.order).abs() < MIN_BRANCH_ORDER_GAP,
        (None, None) => false,
    };
    if too_tight {
        // 精度不足：对直接子项等距重写，顺带清掉历史累积的小数噪声。
        return Ok(reordered
            .iter()
            .enumerate()
            .map(|(index, row)| BranchMove {
                id: row.id.clone(),
                kind: row.kind,
                order: index as f64,
            })
            .collect());
    }
    Ok(vec![BranchMove {
        id: moved.id,
        kind: moved.kind,
        order,
    }])
}

/// 调整同一父任务下直接子项的位置（完整子任务与清单步骤混排）。
///
/// 只改位置字段：步骤写父任务的 `__subtask:<id>:order`，完整子任务写自身
/// `branch_order`；不动任务自身 `order`、清单归属与其它字段。返回被移动项的
/// 新位置值（位置未变化时返回当前值）。
pub fn move_branch_child(
    conn: &Connection,
    workspace_id: &str,
    parent_task_id: &str,
    child_id: &str,
    target_index: usize,
) -> AnyResult<f64> {
    let projection = build_projection(conn, workspace_id)?;
    let parent = find_task(&projection, parent_task_id, "父任务")?;
    let child_tasks: Vec<&Task> = projection
        .tasks
        .iter()
        .filter(|task| task.parent_id.as_deref() == Some(parent.id.as_str()))
        .collect();
    let sequence = collect_branch_children(parent, &child_tasks);
    let moves = plan_branch_move(&sequence, child_id, target_index)?;
    let current = sequence
        .iter()
        .find(|row| row.id == child_id)
        .map(|row| row.order)
        .unwrap_or(0.0);
    if moves.is_empty() {
        return Ok(current);
    }

    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    let mut applied = current;
    for item in &moves {
        let (entity_id, field) = match item.kind {
            BranchChildKind::Step => (
                parent.id.clone(),
                format!("__subtask:{}:order", item.id),
            ),
            BranchChildKind::Task => (item.id.clone(), "branch_order".to_string()),
        };
        append(
            conn,
            &device,
            &actor,
            workspace_id,
            "task",
            &entity_id,
            "set",
            &field,
            json!(item.order),
            "human",
            None,
        )?;
        if item.id == child_id {
            applied = item.order;
        }
    }
    Ok(applied)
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



/* --------------------------- 复杂任务树 --------------------------- */

/// 任务级默认视图的合法取值；`None` 表示清除任务默认，退回用户偏好。
const BRANCH_VIEW_LIST: &str = "list";
const BRANCH_VIEW_GRAPH: &str = "graph";

/// 删除分支的两条口径：只删当前任务并提升直属子任务、删整棵子树。
const DELETE_MODE_PROMOTE: &str = "promote";
const DELETE_MODE_CASCADE: &str = "cascade";

/// 按树投影取任务；`label` 只用于拼可读的中文错误。
fn find_task<'a>(projection: &'a Projection, task_id: &str, label: &str) -> AnyResult<&'a Task> {
    projection
        .tasks
        .iter()
        .find(|task| task.id == task_id)
        .ok_or_else(|| anyhow!("task_not_found: {label}不存在或不属于当前工作区"))
}

/// 直属完整子任务 ID（按树投影的有效父边，不含清单步骤）。
fn child_task_ids(projection: &Projection, task_id: &str) -> Vec<String> {
    projection
        .tasks
        .iter()
        .filter(|task| task.parent_id.as_deref() == Some(task_id))
        .map(|task| task.id.clone())
        .collect()
}

/// 新任务排在父任务详情末尾：该父下直接子项（清单步骤与完整子任务）位置的最大值 + 1。
///
/// 步骤写自己的 `order`、完整子任务写 `branch_order`，二者共用同一条位置序列，
/// 所以要把两边一起看，否则新任务会插到第一个步骤之后而不是末尾。
fn next_branch_order(projection: &Projection, parent: &Task) -> f64 {
    let child_max = projection
        .tasks
        .iter()
        .filter(|task| task.parent_id.as_deref() == Some(parent.id.as_str()))
        .map(|task| task.branch_order)
        .fold(-1.0_f64, f64::max);
    let step_max = parent
        .subtasks
        .iter()
        .map(|step| step.order)
        .fold(-1.0_f64, f64::max);
    child_max.max(step_max) + 1.0
}

/// 全部后代任务 ID。树投影本身无环，栈式遍历即可终止。
fn descendant_ids(projection: &Projection, task_id: &str) -> Vec<String> {
    let mut collected: Vec<String> = Vec::new();
    let mut stack = child_task_ids(projection, task_id);
    while let Some(id) = stack.pop() {
        stack.extend(child_task_ids(projection, &id));
        collected.push(id);
    }
    collected
}

/// 设置或解除父归属。
///
/// 只写 `parent_task_id`：任务 ID、原清单、日期、状态、提醒与历史全部保留，
/// 已有子树跟随此任务移动。父子归属限定在同一工作区（投影跨工作区取不到任务），
/// 且必须在命令层就拒绝自引用与成环；分布式并发形成的无效边由树投影兜底。
pub fn set_task_parent(
    conn: &Connection,
    workspace_id: &str,
    task_id: &str,
    parent_task_id: Option<&str>,
) -> AnyResult<()> {
    let projection = build_projection(conn, workspace_id)?;
    let task = find_task(&projection, task_id, "任务")?;

    let next_parent = match parent_task_id {
        // 解绑：写入 null，保留其余一切。
        None => None,
        Some(raw) if raw.trim().is_empty() => None,
        Some(parent_id) => {
            if parent_id == task_id {
                return Err(anyhow!("tree_cycle: 任务不能挂到自己下面"));
            }
            let parent = find_task(&projection, parent_id, "父任务")?;
            // 目标父任务是本任务的后代时，挂上去立即成环。
            if descendant_ids(&projection, task_id)
                .iter()
                .any(|id| id == &parent.id)
            {
                return Err(anyhow!("tree_cycle: 不能把任务挂到自己的子任务下"));
            }
            Some(parent.id.clone())
        }
    };

    // 原始父引用未变时不重复写 op，避免无意义的同步流量。
    if task.parent_task_id == next_parent {
        return Ok(());
    }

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
        "parent_task_id",
        json!(next_parent),
        "human",
        None,
    )
}

/// 切换节点自己的分支开关（`branch_enabled`）。
///
/// 有效启用状态由自身与祖先一起决定，由树投影计算；这里只落节点字段。
pub fn set_branch_enabled(
    conn: &Connection,
    workspace_id: &str,
    task_id: &str,
    enabled: bool,
) -> AnyResult<()> {
    let projection = build_projection(conn, workspace_id)?;
    let task = find_task(&projection, task_id, "任务")?;
    if task.branch_enabled == enabled {
        return Ok(());
    }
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
        "branch_enabled",
        json!(enabled),
        "human",
        None,
    )?;
    if !enabled {
        // 关闭分支立即取消受影响子树（含自身）已安排的本地提醒：免打扰延迟
        // 记录与稍后提醒。原提醒时间与已触发记录保留，恢复后按补发窗口继续。
        let mut affected = descendant_ids(&projection, &task.id);
        affected.push(task.id.clone());
        for id in affected {
            storage::cancel_branch_reminders(conn, &id)?;
        }
    }
    Ok(())
}

/// 把清单步骤提升为完整子任务。
///
/// 一个命令内完成：新建任务（继承文字、完成状态与顺序、父归属、清单与分类），
/// 再从父任务移除原 `__subtask` 元素。调用方负责包在单个本地事务里，
/// 中途失败不会留下半截任务或重复步骤。
///
/// `expected_text` 给出时用于检测「提交前内容已变化」：与当前步骤文字不一致
/// 返回 `step_conflict`，由用户刷新后重试；步骤已被移除同样返回 `step_conflict`。
pub fn promote_checklist_step(
    conn: &Connection,
    workspace_id: &str,
    task_id: &str,
    subtask_id: &str,
    expected_text: Option<&str>,
) -> AnyResult<String> {
    let projection = build_projection(conn, workspace_id)?;
    let task = find_task(&projection, task_id, "任务")?;
    let position = task
        .subtasks
        .iter()
        .position(|item| item.id == subtask_id)
        .ok_or_else(|| anyhow!("step_conflict: 清单步骤已被移除，请刷新后重试"))?;
    let step = &task.subtasks[position];
    if let Some(expected) = expected_text {
        if expected.trim() != step.text {
            return Err(anyhow!("step_conflict: 清单步骤内容已变化，请刷新后重试"));
        }
    }

    let promoted_id = format!("task-{}", &Uuid::new_v4().to_string()[..8]);
    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    let now = chrono::Local::now().to_rfc3339();
    let order = next_task_order(conn, workspace_id)?;
    let status = if step.done { "done" } else { "todo" };

    append(
        conn,
        &device,
        &actor,
        workspace_id,
        "task",
        &promoted_id,
        "set",
        "__created",
        json!(now),
        "human",
        None,
    )?;
    for (field, value) in [
        ("title", json!(step.text)),
        ("notes", json!("")),
        ("start_at", json!(now)),
        ("due_at", json!(Value::Null)),
        ("remind_at", json!(Value::Null)),
        ("priority", json!("mid")),
        ("status", json!(status)),
        ("list_id", json!(task.list_id)),
        ("order", json!(order)),
        ("parent_task_id", json!(task_id)),
        // 按原位置落位：步骤顺序即父任务详情里的同级位置。
        ("branch_order", json!(position as f64)),
    ] {
        append(
            conn,
            &device,
            &actor,
            workspace_id,
            "task",
            &promoted_id,
            "set",
            field,
            value,
            "human",
            None,
        )?;
    }
    for category_id in &task.category_ids {
        append(
            conn,
            &device,
            &actor,
            workspace_id,
            "task",
            &promoted_id,
            "add",
            "__tag",
            json!(category_id),
            "human",
            None,
        )?;
    }
    // 原步骤从父任务移除；内容、完成状态已在新任务上，历史仍保留旧 op。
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
    )?;
    Ok(promoted_id)
}

/// 删除任务分支。
///
/// - `promote`：只墓碑当前任务，并把直属完整子任务的父引用置 null（根任务的子任务
///   因此恢复为独立待办）；清单步骤随父任务一起消失。
/// - `cascade`：墓碑当前任务与整棵子树。
///
/// `expected_child_ids` 是提交时界面看到的直属子任务集合。与当前投影不一致时
/// 返回 `tree_conflict`，避免按过期的树范围删掉别人的任务。
pub fn delete_task_branch(
    conn: &Connection,
    workspace_id: &str,
    task_id: &str,
    mode: &str,
    expected_child_ids: &[String],
) -> AnyResult<u32> {
    let projection = build_projection(conn, workspace_id)?;
    find_task(&projection, task_id, "任务")?;

    let mut actual = child_task_ids(&projection, task_id);
    actual.sort();
    let mut expected: Vec<String> = expected_child_ids
        .iter()
        .filter(|id| !id.trim().is_empty())
        .cloned()
        .collect();
    expected.sort();
    expected.dedup();
    if actual != expected {
        return Err(anyhow!("tree_conflict: 分支结构已变化，请刷新后重试"));
    }

    let deleted: Vec<String> = match mode {
        DELETE_MODE_PROMOTE => vec![task_id.to_string()],
        DELETE_MODE_CASCADE => {
            let mut ids = vec![task_id.to_string()];
            ids.extend(descendant_ids(&projection, task_id));
            ids
        }
        _ => return Err(anyhow!("tree_invalid_mode: 删除模式必须是 promote 或 cascade")),
    };
    let promoted: Vec<String> = if mode == DELETE_MODE_PROMOTE {
        actual.clone()
    } else {
        Vec::new()
    };

    let device = storage::device_id(conn)?;
    let actor = storage::current_user_id(conn);
    for removed_id in &deleted {
        append(
            conn,
            &device,
            &actor,
            workspace_id,
            "task",
            removed_id,
            "set",
            "__deleted",
            json!(true),
            "human",
            None,
        )?;
        // 墓碑后清掉本地提醒态，避免遗留 deferred 记录。
        storage::clear_task_local(conn, removed_id)?;
    }
    for child_id in &promoted {
        append(
            conn,
            &device,
            &actor,
            workspace_id,
            "task",
            child_id,
            "set",
            "parent_task_id",
            json!(Value::Null),
            "human",
            None,
        )?;
    }
    Ok(deleted.len() as u32)
}

/// 设置任务默认视图（`branch_view_default`）。
///
/// 只存任务级默认；用户「上次使用视图」属于个人偏好，不能写进共享字段。
pub fn set_task_view_default(
    conn: &Connection,
    workspace_id: &str,
    task_id: &str,
    view: Option<&str>,
) -> AnyResult<()> {
    let projection = build_projection(conn, workspace_id)?;
    let task = find_task(&projection, task_id, "任务")?;
    let normalized = match view.map(str::trim) {
        None => None,
        Some(raw) if raw.is_empty() => None,
        Some(raw) if raw == BRANCH_VIEW_LIST => Some(BRANCH_VIEW_LIST),
        Some(raw) if raw == BRANCH_VIEW_GRAPH => Some(BRANCH_VIEW_GRAPH),
        Some(_) => return Err(anyhow!("invalid_view: 默认视图只能是 list 或 graph")),
    };
    if task.branch_view_default.as_deref() == normalized {
        return Ok(());
    }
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
        "branch_view_default",
        json!(normalized),
        "human",
        None,
    )
}

#[cfg(test)]
mod tests {
    //! 复杂任务树命令的本地单元测试：全部在内存 SQLite 上真实走「写 op → 投影」路径。

    use super::*;
    use crate::services::common::build_projection;

    fn setup() -> (Connection, String) {
        // 走真实 open 路径（含迁移），库文件放系统临时目录，避免污染数据目录。
        let path = std::env::temp_dir().join(format!("todo-tree-{}.sqlite3", Uuid::new_v4()));
        let conn = storage::open(&path).expect("打开临时库失败");
        storage::seed_if_empty(&conn).expect("种子失败");
        let workspace = storage::active_workspace_id(&conn).unwrap_or_else(|| "ws-me".to_string());
        (conn, workspace)
    }

    fn title_input(title: &str) -> CreateTaskInput {
        CreateTaskInput {
            title: title.to_string(),
            notes: String::new(),
            start_at: None,
            due_at: None,
            remind_at: None,
            priority: None,
            list_id: None,
            category_ids: Vec::new(),
            tag_ids: Vec::new(),
            source: None,
            subtasks: Vec::new(),
            model: None,
            parent_task_id: None,
            branch_order: None,
        }
    }

    fn new_task(conn: &Connection, workspace: &str, title: &str) -> String {
        create_task(conn, workspace, &title_input(title)).expect("创建任务失败")
    }

    fn task_of(conn: &Connection, workspace: &str, task_id: &str) -> Task {
        build_projection(conn, workspace)
            .expect("投影失败")
            .tasks
            .into_iter()
            .find(|task| task.id == task_id)
            .expect("任务不在投影里")
    }

    #[test]
    fn set_parent_binds_and_unbinds_without_touching_other_fields() {
        let (conn, ws) = setup();
        let parent = new_task(&conn, &ws, "设备维护");
        let child = new_task(&conn, &ws, "联系供应商");
        let before = task_of(&conn, &ws, &child);

        set_task_parent(&conn, &ws, &child, Some(&parent)).expect("绑定父任务失败");
        let bound = task_of(&conn, &ws, &child);
        assert_eq!(bound.parent_id.as_deref(), Some(parent.as_str()));
        assert_eq!(bound.parent_status.as_deref(), Some("ok"));
        // 绑定不拷贝业务字段：清单、日期、状态、提醒全部保留。
        assert_eq!(bound.list_id, before.list_id);
        assert_eq!(bound.start_at, before.start_at);
        assert_eq!(bound.status, before.status);
        assert_eq!(bound.remind_at, before.remind_at);

        set_task_parent(&conn, &ws, &child, None).expect("解除归属失败");
        let unbound = task_of(&conn, &ws, &child);
        assert_eq!(unbound.parent_task_id, None);
        assert_eq!(unbound.parent_id, None);
        assert_eq!(unbound.list_id, before.list_id);
        assert_eq!(unbound.status, before.status);
    }

    #[test]
    fn set_parent_rejects_self_reference_and_cycles() {
        let (conn, ws) = setup();
        let a = new_task(&conn, &ws, "A");
        let b = new_task(&conn, &ws, "B");
        set_task_parent(&conn, &ws, &b, Some(&a)).expect("B 挂 A 失败");

        let self_error = set_task_parent(&conn, &ws, &a, Some(&a)).expect_err("自引用必须被拒绝");
        assert!(self_error.to_string().contains("tree_cycle"), "{self_error}");

        let cycle_error = set_task_parent(&conn, &ws, &a, Some(&b)).expect_err("成环必须被拒绝");
        assert!(cycle_error.to_string().contains("tree_cycle"), "{cycle_error}");
    }

    #[test]
    fn moving_branch_keeps_children_following() {
        let (conn, ws) = setup();
        let root = new_task(&conn, &ws, "顶层");
        let middle = new_task(&conn, &ws, "中层");
        let leaf = new_task(&conn, &ws, "叶子");
        set_task_parent(&conn, &ws, &middle, Some(&root)).expect("中层挂顶层失败");
        set_task_parent(&conn, &ws, &leaf, Some(&middle)).expect("叶子挂中层失败");

        // 整棵树只有一条父边链，叶子仍在中层下。
        let leaf_task = task_of(&conn, &ws, &leaf);
        assert_eq!(leaf_task.parent_id.as_deref(), Some(middle.as_str()));
        let projection = build_projection(&conn, &ws).expect("投影失败");
        let mut children = child_task_ids(&projection, &middle);
        children.sort();
        assert_eq!(children, vec![leaf.clone()]);
        assert_eq!(descendant_ids(&projection, &root).len(), 2);
    }

    #[test]
    fn branch_switch_drives_effective_state_and_progress() {
        let (conn, ws) = setup();
        let parent = new_task(&conn, &ws, "父");
        let child = new_task(&conn, &ws, "子");
        let step = add_subtask(&conn, &ws, &parent, "步骤一").expect("加步骤失败");
        set_task_parent(&conn, &ws, &child, Some(&parent)).expect("绑定失败");

        // 关闭父分支后：子任务有效启用为假，进度分母不含关闭项。
        set_branch_enabled(&conn, &ws, &parent, false).expect("关闭分支失败");
        let closed_parent = task_of(&conn, &ws, &parent);
        let closed_child = task_of(&conn, &ws, &child);
        assert!(!closed_parent.branch_enabled);
        assert!(!closed_parent.effective_enabled);
        assert!(!closed_child.effective_enabled);
        assert!(closed_child.branch_enabled);
        assert_eq!(closed_parent.progress_total, 1, "关闭的子任务不计分母");

        // 恢复后子任务重新有效启用。
        set_branch_enabled(&conn, &ws, &parent, true).expect("恢复分支失败");
        let reopened = task_of(&conn, &ws, &parent);
        assert!(reopened.effective_enabled);
        assert!(task_of(&conn, &ws, &child).effective_enabled);
        assert_eq!(reopened.progress_total, 2);
        assert_eq!(reopened.progress_done, 0);
        toggle_subtask(&conn, &ws, &parent, &step).expect("勾选步骤失败");
        assert_eq!(task_of(&conn, &ws, &parent).progress_done, 1);
    }

    #[test]
    fn promote_step_creates_child_task_and_removes_step() {
        let (conn, ws) = setup();
        let parent = new_task(&conn, &ws, "耗材检查");
        let step = add_subtask(&conn, &ws, &parent, "更换备件").expect("加步骤失败");
        add_subtask(&conn, &ws, &parent, "后续步骤").expect("加步骤失败");
        toggle_subtask(&conn, &ws, &parent, &step).expect("勾选步骤失败");
        let parent_list = task_of(&conn, &ws, &parent).list_id;

        let promoted = promote_checklist_step(&conn, &ws, &parent, &step, Some("更换备件"))
            .expect("提升步骤失败");
        let created = task_of(&conn, &ws, &promoted);
        assert_eq!(created.title, "更换备件");
        assert_eq!(created.status, "done", "完成状态必须继承");
        assert_eq!(created.parent_id.as_deref(), Some(parent.as_str()));
        assert_eq!(created.branch_order, 0.0, "顺序必须保持原位置");
        assert_eq!(created.list_id, parent_list);
        assert!(created.category_ids.contains(&parent_list));

        let after = task_of(&conn, &ws, &parent);
        assert!(after.subtasks.iter().all(|item| item.id != step), "原步骤必须移除");
        assert_eq!(after.subtasks.len(), 1);
        assert_eq!(after.subtasks[0].text, "后续步骤");
    }

    #[test]
    fn promote_step_reports_conflict_for_removed_or_changed_step() {
        let (conn, ws) = setup();
        let parent = new_task(&conn, &ws, "耗材检查");
        let step = add_subtask(&conn, &ws, &parent, "更换备件").expect("加步骤失败");

        let changed = promote_checklist_step(&conn, &ws, &parent, &step, Some("旧的文字"))
            .expect_err("内容变化必须冲突");
        assert!(changed.to_string().contains("step_conflict"), "{changed}");

        remove_subtask(&conn, &ws, &parent, &step).expect("移除步骤失败");
        let missing = promote_checklist_step(&conn, &ws, &parent, &step, None)
            .expect_err("步骤不存在必须冲突");
        assert!(missing.to_string().contains("step_conflict"), "{missing}");
    }

    #[test]
    fn delete_branch_promote_keeps_direct_children_as_roots() {
        let (conn, ws) = setup();
        let root = new_task(&conn, &ws, "顶层");
        let child = new_task(&conn, &ws, "直属子任务");
        let grandchild = new_task(&conn, &ws, "孙任务");
        set_task_parent(&conn, &ws, &child, Some(&root)).expect("绑定失败");
        set_task_parent(&conn, &ws, &grandchild, Some(&child)).expect("绑定失败");

        let expected = vec![child.clone()];
        let removed = delete_task_branch(&conn, &ws, &root, "promote", &expected).expect("删除失败");
        assert_eq!(removed, 1, "promote 只墓碑当前任务");

        let projection = build_projection(&conn, &ws).expect("投影失败");
        assert!(projection.tasks.iter().all(|task| task.id != root), "当前任务已被墓碑");
        let kept_child = projection
            .tasks
            .iter()
            .find(|task| task.id == child)
            .expect("直属子任务必须保留");
        assert_eq!(kept_child.parent_task_id, None, "直属子任务提升为顶层");
        assert_eq!(kept_child.parent_id, None);
        // 子树跟随：孙任务仍在直属子任务下。
        let kept_grandchild = projection
            .tasks
            .iter()
            .find(|task| task.id == grandchild)
            .expect("孙任务必须保留");
        assert_eq!(kept_grandchild.parent_id.as_deref(), Some(child.as_str()));
    }

    #[test]
    fn delete_branch_cascade_removes_whole_subtree() {
        let (conn, ws) = setup();
        let root = new_task(&conn, &ws, "顶层");
        let child = new_task(&conn, &ws, "子");
        add_subtask(&conn, &ws, &child, "步骤").expect("加步骤失败");
        set_task_parent(&conn, &ws, &child, Some(&root)).expect("绑定失败");

        let removed = delete_task_branch(&conn, &ws, &root, "cascade", &[child.clone()])
            .expect("删除失败");
        assert_eq!(removed, 2);

        let projection = build_projection(&conn, &ws).expect("投影失败");
        assert_eq!(projection.tasks.len(), 0, "整棵子树都被墓碑");
    }

    #[test]
    fn delete_branch_rejects_stale_child_set_and_unknown_mode() {
        let (conn, ws) = setup();
        let root = new_task(&conn, &ws, "顶层");
        let child = new_task(&conn, &ws, "子");
        set_task_parent(&conn, &ws, &child, Some(&root)).expect("绑定失败");

        let stale = delete_task_branch(&conn, &ws, &root, "promote", &[])
            .expect_err("直属子任务集合不一致必须冲突");
        assert!(stale.to_string().contains("tree_conflict"), "{stale}");

        let bad_mode = delete_task_branch(&conn, &ws, &root, "everything", &[child.clone()])
            .expect_err("未知模式必须报错");
        assert!(bad_mode.to_string().contains("tree_invalid_mode"), "{bad_mode}");
    }

    #[test]
    fn view_default_accepts_list_graph_and_null_only() {
        let (conn, ws) = setup();
        let task = new_task(&conn, &ws, "任务");

        set_task_view_default(&conn, &ws, &task, Some("graph")).expect("设置 graph 失败");
        assert_eq!(
            task_of(&conn, &ws, &task).branch_view_default.as_deref(),
            Some("graph")
        );
        set_task_view_default(&conn, &ws, &task, Some("list")).expect("设置 list 失败");
        assert_eq!(
            task_of(&conn, &ws, &task).branch_view_default.as_deref(),
            Some("list")
        );
        set_task_view_default(&conn, &ws, &task, None).expect("清除失败");
        assert_eq!(task_of(&conn, &ws, &task).branch_view_default, None);

        let invalid = set_task_view_default(&conn, &ws, &task, Some("timeline"))
            .expect_err("非法视图必须报错");
        assert!(invalid.to_string().contains("invalid_view"), "{invalid}");
    }

    /// 该父任务当前混排后的直接子项 ID（与三端投影同一顺序）。
    fn branch_ids(conn: &Connection, workspace: &str, parent_id: &str) -> Vec<String> {
        let projection = build_projection(conn, workspace).expect("投影失败");
        let parent = find_task(&projection, parent_id, "父任务").expect("父任务不在投影里");
        let children: Vec<&Task> = projection
            .tasks
            .iter()
            .filter(|task| task.parent_id.as_deref() == Some(parent.id.as_str()))
            .collect();
        collect_branch_children(parent, &children)
            .into_iter()
            .map(|row| row.id)
            .collect()
    }

    /// 三个子任务按 0/1/2 的位置挂在同一个父任务下。
    fn three_children(conn: &Connection, workspace: &str) -> (String, Vec<String>) {
        let parent = new_task(conn, workspace, "父");
        let mut children = Vec::new();
        for (index, title) in ["一", "二", "三"].iter().enumerate() {
            let child = new_task(conn, workspace, title);
            set_task_parent(conn, workspace, &child, Some(&parent)).expect("绑定失败");
            update_task_field(conn, workspace, &child, "branch_order", json!(index as f64))
                .expect("写位置失败");
            children.push(child);
        }
        (parent, children)
    }

    #[test]
    fn move_branch_child_to_head_writes_value_before_first() {
        let (conn, ws) = setup();
        let (parent, children) = three_children(&conn, &ws);
        assert_eq!(branch_ids(&conn, &ws, &parent), children);

        let order = move_branch_child(&conn, &ws, &parent, &children[2], 0).expect("置顶失败");
        assert_eq!(
            branch_ids(&conn, &ws, &parent),
            vec![children[2].clone(), children[0].clone(), children[1].clone()]
        );
        assert!(
            order < task_of(&conn, &ws, &children[0]).branch_order,
            "置顶项的位置值必须小于原第一项"
        );
    }

    #[test]
    fn move_branch_child_into_middle_uses_neighbour_average() {
        let (conn, ws) = setup();
        let (parent, children) = three_children(&conn, &ws);

        let order = move_branch_child(&conn, &ws, &parent, &children[2], 1).expect("移到中间失败");
        assert_eq!(
            branch_ids(&conn, &ws, &parent),
            vec![children[0].clone(), children[2].clone(), children[1].clone()]
        );
        // 相邻两项是 0 与 1，取中间值。
        assert_eq!(order, 0.5);
    }

    #[test]
    fn move_branch_child_to_tail_appends_after_last() {
        let (conn, ws) = setup();
        let (parent, children) = three_children(&conn, &ws);

        let order = move_branch_child(&conn, &ws, &parent, &children[0], 2).expect("移到末尾失败");
        assert_eq!(
            branch_ids(&conn, &ws, &parent),
            vec![children[1].clone(), children[2].clone(), children[0].clone()]
        );
        assert!(
            order > task_of(&conn, &ws, &children[2]).branch_order,
            "末尾项的位置值必须大于原最后一项"
        );
    }

    #[test]
    fn tight_neighbour_gap_rewrites_direct_children_evenly() {
        let (conn, ws) = setup();
        let (parent, children) = three_children(&conn, &ws);
        // 把第二项压到 1e-7：与 0 的间隔小于 1e-6，中间插入无法用浮点表示。
        update_task_field(&conn, &ws, &children[1], "branch_order", json!(1e-7))
            .expect("写位置失败");

        let order = move_branch_child(&conn, &ws, &parent, &children[2], 1).expect("移到中间失败");
        assert_eq!(
            branch_ids(&conn, &ws, &parent),
            vec![children[0].clone(), children[2].clone(), children[1].clone()]
        );
        // 批量等距重写：0/1/2。
        assert_eq!(task_of(&conn, &ws, &children[0]).branch_order, 0.0);
        assert_eq!(order, 1.0);
        assert_eq!(task_of(&conn, &ws, &children[1]).branch_order, 2.0);
    }

    #[test]
    fn mixed_steps_and_tasks_keep_steps_first_at_same_position() {
        let (conn, ws) = setup();
        let parent = new_task(&conn, &ws, "父");
        let step_a = add_subtask(&conn, &ws, &parent, "步骤一").expect("加步骤失败");
        let step_b = add_subtask(&conn, &ws, &parent, "步骤二").expect("加步骤失败");
        let child = new_task(&conn, &ws, "完整子任务");
        set_task_parent(&conn, &ws, &child, Some(&parent)).expect("绑定失败");
        update_task_field(&conn, &ws, &child, "branch_order", json!(0.0)).expect("写位置失败");

        // 同位置 0：清单步骤排在完整子任务之前。
        assert_eq!(
            branch_ids(&conn, &ws, &parent),
            vec![step_a.clone(), child.clone(), step_b.clone()]
        );

        // 完整子任务移到最前，位置取 -1，仍排在步骤之前。
        move_branch_child(&conn, &ws, &parent, &child, 0).expect("置顶失败");
        assert_eq!(
            branch_ids(&conn, &ws, &parent),
            vec![child.clone(), step_a.clone(), step_b.clone()]
        );

        // 清单步骤移到两者之间：位置取 -0.5，跨类型插队后顺序稳定。
        move_branch_child(&conn, &ws, &parent, &step_b, 1).expect("移到中间失败");
        assert_eq!(
            branch_ids(&conn, &ws, &parent),
            vec![child.clone(), step_b.clone(), step_a.clone()]
        );
    }

    #[test]
    fn move_branch_child_is_noop_at_same_position_and_rejects_unknown_child() {
        let (conn, ws) = setup();
        let (parent, children) = three_children(&conn, &ws);

        let unchanged =
            move_branch_child(&conn, &ws, &parent, &children[1], 1).expect("同位置不应报错");
        assert_eq!(unchanged, 1.0, "位置未变化时返回当前值");
        assert_eq!(branch_ids(&conn, &ws, &parent), children);

        let error = move_branch_child(&conn, &ws, &parent, "task-missing", 0)
            .expect_err("不存在的子项必须报错");
        assert!(error.to_string().contains("未找到要调整顺序的子项"), "{error}");
    }

    #[test]
    fn closing_parent_branch_cancels_child_scheduled_reminders() {
        let (conn, ws) = setup();
        let parent = new_task(&conn, &ws, "父");
        let sent_child = new_task(&conn, &ws, "已提醒过的子任务");
        let pending_child = new_task(&conn, &ws, "待投递的子任务");
        for child in [&sent_child, &pending_child] {
            set_task_parent(&conn, &ws, child, Some(&parent)).expect("绑定失败");
            update_task_field(
                &conn,
                &ws,
                child,
                "remind_at",
                json!("2026-01-01T09:00:00+08:00"),
            )
            .expect("写提醒时间失败");
        }
        // 一条已有发送记录，一条还在延迟/稍后队列里等投递。
        storage::mark_reminder_fired(&conn, &sent_child, 1_000).expect("写发送记录失败");
        storage::add_deferred_reminder(&conn, &pending_child, 2_000, 3_000)
            .expect("写延迟提醒失败");
        storage::set_reminder_snooze(&conn, &pending_child, 4_000).expect("写稍后提醒失败");

        set_branch_enabled(&conn, &ws, &parent, false).expect("关闭父分支失败");

        // 关闭分支：受影响的已安排提醒全部取消。
        assert!(
            storage::deferred_reminders(&conn)
                .expect("读延迟提醒失败")
                .is_empty(),
            "关闭分支后不应残留延迟提醒"
        );
        let pending = storage::task_local_get(&conn, &pending_child).expect("读本地提醒态失败");
        assert_eq!(pending.snooze_until, None, "稍后提醒必须被取消");
        // 已发送记录与原提醒时间保留，恢复后按补发窗口与去重账本处理。
        let sent = storage::task_local_get(&conn, &sent_child).expect("读本地提醒态失败");
        assert_eq!(sent.last_fired_at, Some(1_000), "已发送记录必须保留");
        assert_eq!(
            task_of(&conn, &ws, &pending_child).remind_at.as_deref(),
            Some("2026-01-01T09:00:00+08:00"),
            "原提醒时间不因关分支而改写"
        );
        assert!(!task_of(&conn, &ws, &pending_child).effective_enabled);
    }

    #[test]
    fn closing_own_branch_cancels_only_its_reminders() {
        let (conn, ws) = setup();
        let parent = new_task(&conn, &ws, "父");
        let closing = new_task(&conn, &ws, "要关闭的子任务");
        let sibling = new_task(&conn, &ws, "兄弟子任务");
        for child in [&closing, &sibling] {
            set_task_parent(&conn, &ws, child, Some(&parent)).expect("绑定失败");
            storage::add_deferred_reminder(&conn, child, 2_000, 3_000).expect("写延迟提醒失败");
            storage::set_reminder_snooze(&conn, child, 4_000).expect("写稍后提醒失败");
        }

        set_branch_enabled(&conn, &ws, &closing, false).expect("关闭自身失败");

        let closed = storage::task_local_get(&conn, &closing).expect("读本地提醒态失败");
        assert_eq!(closed.snooze_until, None, "关闭自身后稍后提醒必须取消");
        let kept = storage::task_local_get(&conn, &sibling).expect("读本地提醒态失败");
        assert_eq!(kept.snooze_until, Some(4_000), "兄弟分支不受影响");
        let deferred = storage::deferred_reminders(&conn).expect("读延迟提醒失败");
        assert_eq!(deferred.len(), 1, "只取消被关闭任务自己的延迟提醒");
        assert_eq!(deferred[0].0, sibling);
    }

    #[test]
    fn reopening_branch_restores_reminder_ledger_and_original_time() {
        let (conn, ws) = setup();
        let parent = new_task(&conn, &ws, "父");
        let child = new_task(&conn, &ws, "子");
        set_task_parent(&conn, &ws, &child, Some(&parent)).expect("绑定失败");
        update_task_field(
            &conn,
            &ws,
            &child,
            "remind_at",
            json!("2026-02-02T08:30:00+08:00"),
        )
        .expect("写提醒时间失败");
        storage::mark_reminder_fired(&conn, &child, 9_000).expect("写发送记录失败");

        // 关闭祖先：子任务不候选，发送记录与提醒时间都保留。
        set_branch_enabled(&conn, &ws, &parent, false).expect("关闭失败");
        assert!(!task_of(&conn, &ws, &child).effective_enabled);
        assert_eq!(
            storage::task_local_get(&conn, &child)
                .expect("读本地提醒态失败")
                .last_fired_at,
            Some(9_000)
        );

        // 恢复：重新有效启用，原提醒时间与去重账本可以继续使用。
        set_branch_enabled(&conn, &ws, &parent, true).expect("恢复失败");
        let reopened = task_of(&conn, &ws, &child);
        assert!(reopened.effective_enabled);
        assert_eq!(
            reopened.remind_at.as_deref(),
            Some("2026-02-02T08:30:00+08:00"),
            "恢复后保留原提醒时间"
        );
        assert_eq!(
            storage::task_local_get(&conn, &child)
                .expect("读本地提醒态失败")
                .last_fired_at,
            Some(9_000),
            "恢复后保留已发送记录"
        );
    }

    fn placement_input(title: &str, parent: Option<&str>, branch_order: Option<f64>) -> CreateTaskInput {
        CreateTaskInput {
            parent_task_id: parent.map(str::to_string),
            branch_order,
            ..title_input(title)
        }
    }

    fn branch_rows(conn: &Connection, workspace: &str, parent_id: &str) -> Vec<String> {
        let projection = build_projection(conn, workspace).expect("投影失败");
        let parent = projection
            .tasks
            .iter()
            .find(|task| task.id == parent_id)
            .expect("父任务不在投影里");
        let child_tasks: Vec<&Task> = projection
            .tasks
            .iter()
            .filter(|task| task.parent_id.as_deref() == Some(parent_id))
            .collect();
        collect_branch_children(parent, &child_tasks)
            .into_iter()
            .map(|row| row.id)
            .collect()
    }

    #[test]
    fn create_task_with_parent_binds_under_it_and_appends_at_end() {
        let (conn, ws) = setup();
        let parent = new_task(&conn, &ws, "发布流程");
        let step = add_subtask(&conn, &ws, &parent, "先写按钮").expect("新增步骤失败");

        let first = create_task(&conn, &ws, &placement_input("子一", Some(&parent), None))
            .expect("带父任务创建失败");
        let second =
            create_task(&conn, &ws, &placement_input("子二", Some(&parent), None)).expect("创建失败");

        let created = task_of(&conn, &ws, &first);
        assert_eq!(created.parent_task_id.as_deref(), Some(parent.as_str()));
        assert_eq!(created.parent_id.as_deref(), Some(parent.as_str()));
        assert_eq!(created.parent_status.as_deref(), Some("ok"));
        // 父下已有步骤 order = 0：新任务接着排，缺省位置是「最大位置 + 1」。
        assert_eq!(created.branch_order, 1.0);
        assert_eq!(task_of(&conn, &ws, &second).branch_order, 2.0);
        // 混排序列里步骤在前，两个新任务依次排在最后。
        assert_eq!(branch_rows(&conn, &ws, &parent), vec![step, first, second]);
    }

    #[test]
    fn create_task_without_parent_stays_top_level() {
        let (conn, ws) = setup();
        let loose = new_task(&conn, &ws, "顶层任务");
        let task = task_of(&conn, &ws, &loose);
        assert_eq!(task.parent_task_id, None);
        assert_eq!(task.parent_id, None);
        // 没写 branch_order 时投影回退到任务自己的 order，不会出现位置空洞。
        assert_eq!(task.branch_order, task.order);
    }

    #[test]
    fn create_task_honours_explicit_branch_order() {
        let (conn, ws) = setup();
        let parent = new_task(&conn, &ws, "父");
        let late = create_task(&conn, &ws, &placement_input("后", Some(&parent), Some(2.0)))
            .expect("创建失败");
        let early = create_task(&conn, &ws, &placement_input("前", Some(&parent), Some(0.5)))
            .expect("创建失败");
        assert_eq!(task_of(&conn, &ws, &late).branch_order, 2.0);
        assert_eq!(task_of(&conn, &ws, &early).branch_order, 0.5);
        assert_eq!(branch_rows(&conn, &ws, &parent), vec![early, late]);
    }

    #[test]
    fn create_task_rejects_missing_parent_and_out_of_range_position() {
        let (conn, ws) = setup();
        let missing = create_task(
            &conn,
            &ws,
            &placement_input("孤儿", Some("task-not-exist"), None),
        )
        .expect_err("父任务不存在必须拒绝");
        assert!(missing.to_string().contains("task_not_found"), "{missing}");

        let parent = new_task(&conn, &ws, "父");
        let out_of_range = create_task(
            &conn,
            &ws,
            &placement_input("超限", Some(&parent), Some(1e10)),
        )
        .expect_err("位置超限必须拒绝");
        assert!(out_of_range.to_string().contains("排序值超出范围"), "{out_of_range}");
    }
}
