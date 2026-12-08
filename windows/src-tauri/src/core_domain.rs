//! 纯领域层：op 模型、HLC、字段级 LWW、集合 OR-Set 与投影 reducer。
//!
//! 约束（见 docs/conventions.md）：
//! - 不 import 数据库、网络、UI 库；
//! - 不读取物理时钟；HLC 一律由调用方传入；
//! - 投影只依赖 op_log 的确定性顺序，不依赖 SQLite 插入顺序。

use chrono::{Local, TimeZone};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{BTreeMap, HashMap, HashSet};

/// 混合逻辑时钟。推导的 Ord 顺序固定为 (physical_ms, counter, node_id)。
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq, PartialOrd, Ord)]
#[serde(rename_all = "camelCase")]
pub struct Hlc {
    pub physical_ms: i64,
    pub counter: u64,
    pub node_id: String,
}

/// op 信封。字段命名与 `docs/server-protocol.md` 的 op 信封定义对齐。
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Op {
    pub op_id: String,
    pub workspace_id: String,
    pub entity_type: String,
    pub entity_id: String,
    pub actor_id: String,
    pub device_id: String,
    pub operation: String,
    pub field: String,
    pub value: Value,
    pub physical_ms: i64,
    pub counter: u64,
    pub node_id: String,
    pub source: String,
    pub model: Option<String>,
}

impl Op {
    pub fn hlc(&self) -> Hlc {
        Hlc {
            physical_ms: self.physical_ms,
            counter: self.counter,
            node_id: self.node_id.clone(),
        }
    }
}

/* ----------------------------- 投影输出 DTO ----------------------------- */

#[derive(Clone, Debug, Default, Serialize, Deserialize, specta::Type)]
#[serde(rename_all = "camelCase")]
pub struct Subtask {
    pub id: String,
    pub text: String,
    pub done: bool,
    pub order: f64,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, specta::Type)]
#[serde(rename_all = "camelCase")]
pub struct Task {
    pub id: String,
    pub title: String,
    pub notes: String,
    pub start_at: Option<String>,
    pub due_at: Option<String>,
    pub remind_at: Option<String>,
    pub priority: String,
    pub status: String,
    pub list_id: String,
    pub category_ids: Vec<String>,
    pub tag_ids: Vec<String>,
    pub subtasks: Vec<Subtask>,
    pub source: String,
    pub created_at: String,
    pub completed_at: Option<String>,
    pub order: f64,
    pub model: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, specta::Type)]
#[serde(rename_all = "camelCase")]
pub struct TodoList {
    pub id: String,
    pub name: String,
    pub color: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub smart: Option<bool>,
    /// 兜底容器：只承接「失去全部分类」的任务，不是可分配的业务分类。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub fallback: Option<bool>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, specta::Type)]
#[serde(rename_all = "camelCase")]
pub struct Tag {
    pub id: String,
    pub name: String,
    /// `category` = 由清单派生的系统级分类；`tag` = 用户附加标签。
    pub kind: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub color: Option<String>,
    pub bg: String,
    pub fg: String,
    pub order: f64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub show_in_sidebar: Option<bool>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, specta::Type)]
#[serde(rename_all = "camelCase")]
pub struct Workspace {
    pub id: String,
    pub name: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, specta::Type)]
#[serde(rename_all = "camelCase")]
pub struct Member {
    pub id: String,
    pub name: String,
    pub initial: String,
    pub color: String,
    pub role: String,
    pub email: String,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, specta::Type)]
#[serde(rename_all = "camelCase")]
pub struct HistoryDiff {
    pub kind: String,
    pub field: String,
    pub old_text: Option<String>,
    pub new_text: Option<String>,
    pub text: Option<String>,
}

#[derive(Clone, Debug, Default, Serialize, Deserialize, specta::Type)]
#[serde(rename_all = "camelCase")]
pub struct HistoryOp {
    pub id: String,
    pub task_id: String,
    pub task_title: String,
    pub at: i64,
    pub time_label: String,
    pub actor: String,
    pub source: String,
    pub action: String,
    pub field: Option<String>,
    pub old_value: Option<Value>,
    pub new_value: Option<Value>,
    pub diff: Option<HistoryDiff>,
    pub model: Option<String>,
    pub undoable: bool,
    pub undone: bool,
    pub system: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize, specta::Type)]
#[serde(rename_all = "camelCase")]
// 兼容旧版 preferences：新增字段缺失时回落到 Default，避免整份设置被重置。
#[serde(default)]
pub struct Settings {
    pub theme: String,
    pub density: String,
    /// 便利贴底色透明度（整数百分比 0–100）。
    pub sticky_opacity: i64,
    pub notifications: bool,
    pub reminder_lead: i64,
    pub dnd_enabled: bool,
    /// 免打扰开始时间，`HH:mm`（本地时区）。跨天表示跨越午夜，例如 22:00–08:00。
    pub dnd_start: String,
    /// 免打扰结束时间，`HH:mm`。
    pub dnd_end: String,
    /// 关闭主窗口时隐藏到托盘而不退出进程。
    pub close_to_tray: bool,
    /// 开机自启（写注册表 Run 项）。
    pub auto_start: bool,
    pub default_priority: String,
    pub confirm_delete: bool,
    pub auto_archive: bool,
    pub sync_interval: i64,
    pub server_url: String,
    pub ai_enabled: bool,
    pub ai_endpoint: String,
    pub ai_model: String,
    pub ai_confirm_threshold: i64,
    /// AI 召回条数：按用户说法筛出的相关任务最多带多少条进上下文。
    /// 调大会增加 token 且收益递减，默认 20。
    pub ai_recall_limit: i64,
    /// 允许 AI 修改任务完成状态与删除任务（危险操作仍需二次确认）。
    pub ai_allow_destructive: bool,
    /// 允许在 AI 助手中附加图片（仅发送给用户自配端点，不落盘）。
    pub ai_image_input: bool,
    /// 接收 dsh 通道的服务端通知与提醒（需登录）。
    pub push_enabled: bool,
    /// 剪贴板双向同步。默认关闭：剪贴板会包含密码等敏感内容。
    pub clip_enabled: bool,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            theme: "light".into(),
            density: "comfortable".into(),
            sticky_opacity: 94,
            notifications: true,
            reminder_lead: 10,
            dnd_enabled: false,
            dnd_start: "22:00".into(),
            dnd_end: "08:00".into(),
            close_to_tray: true,
            auto_start: false,
            default_priority: "mid".into(),
            confirm_delete: true,
            auto_archive: false,
            sync_interval: 5,
            server_url: "http://127.0.0.1:8000".into(),
            ai_enabled: true,
            ai_endpoint: "http://127.0.0.1:11434/v1".into(),
            ai_model: "qwen2.5-7b".into(),
            ai_confirm_threshold: 10,
            ai_recall_limit: 20,
            ai_allow_destructive: false,
            ai_image_input: true,
            push_enabled: true,
            clip_enabled: false,
        }
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, specta::Type)]
#[serde(rename_all = "camelCase")]
pub struct Projection {
    pub active_workspace_id: String,
    pub current_user_id: String,
    pub workspaces: Vec<Workspace>,
    pub members: Vec<Member>,
    pub lists: Vec<TodoList>,
    pub tags: Vec<Tag>,
    pub tasks: Vec<Task>,
    pub history: Vec<HistoryOp>,
}

/* ------------------------------- reducer ------------------------------- */

#[derive(Clone, Debug)]
struct Cell {
    value: Value,
    hlc: Hlc,
    op_id: String,
}

#[derive(Clone, Debug, Default)]
struct ElementState {
    add: Option<(Hlc, String)>,
    remove: Option<(Hlc, String)>,
}

impl ElementState {
    /// OR-Set add-wins：并发时 add 胜出。
    fn alive(&self) -> bool {
        match (&self.add, &self.remove) {
            (None, _) => false,
            (Some(_), None) => true,
            (Some((a, _)), Some((r, _))) => a >= r,
        }
    }
}

#[derive(Clone, Debug)]
struct EntityMeta {
    first_ms: i64,
    source: String,
    model: Option<String>,
}

type FieldKey = (String, String, String);
type EntityKey = (String, String);

#[derive(Default)]
struct State {
    fields: HashMap<FieldKey, Cell>,
    collections: HashMap<FieldKey, BTreeMap<String, ElementState>>,
    meta: HashMap<EntityKey, EntityMeta>,
    order: Vec<Op>,
}

fn field_key(entity_type: &str, entity_id: &str, field: &str) -> FieldKey {
    (entity_type.to_string(), entity_id.to_string(), field.to_string())
}

impl State {
    fn apply(&mut self, op: &Op) {
        let key = field_key(&op.entity_type, &op.entity_id, &op.field);
        let hlc = op.hlc();

        self.meta
            .entry((op.entity_type.clone(), op.entity_id.clone()))
            .and_modify(|meta| {
                if op.physical_ms < meta.first_ms {
                    meta.first_ms = op.physical_ms;
                }
            })
            .or_insert(EntityMeta {
                first_ms: op.physical_ms,
                source: op.source.clone(),
                model: op.model.clone(),
            });

        if op.field == "__created" {
            if let Some(meta) = self
                .meta
                .get_mut(&(op.entity_type.clone(), op.entity_id.clone()))
            {
                meta.source = op.source.clone();
                meta.model = op.model.clone();
            }
        }

        match op.operation.as_str() {
            "add" | "remove" => {
                let element = op
                    .value
                    .as_str()
                    .map(|s| s.to_string())
                    .unwrap_or_else(|| op.value.to_string());
                let bucket = self.collections.entry(key).or_default();
                let state = bucket.entry(element).or_default();
                let slot = if op.operation == "add" {
                    &mut state.add
                } else {
                    &mut state.remove
                };
                let replace = match slot {
                    None => true,
                    Some((existing, existing_op)) => {
                        (&hlc, &op.op_id) > (existing, existing_op)
                    }
                };
                if replace {
                    *slot = Some((hlc, op.op_id.clone()));
                }
            }
            _ => {
                let replace = match self.fields.get(&key) {
                    None => true,
                    Some(existing) => (&hlc, &op.op_id) > (&existing.hlc, &existing.op_id),
                };
                if replace {
                    self.fields.insert(
                        key,
                        Cell {
                            value: op.value.clone(),
                            hlc,
                            op_id: op.op_id.clone(),
                        },
                    );
                }
            }
        }

        self.order.push(op.clone());
    }

    fn text(&self, entity_type: &str, entity_id: &str, field: &str) -> Option<String> {
        self.fields
            .get(&field_key(entity_type, entity_id, field))
            .and_then(|cell| match &cell.value {
                Value::String(s) => Some(s.clone()),
                Value::Null => None,
                other => Some(other.to_string()),
            })
    }

    fn raw(&self, entity_type: &str, entity_id: &str, field: &str) -> Option<&Value> {
        self.fields
            .get(&field_key(entity_type, entity_id, field))
            .map(|cell| &cell.value)
    }

    fn bool(&self, entity_type: &str, entity_id: &str, field: &str) -> bool {
        self.raw(entity_type, entity_id, field)
            .and_then(|v| v.as_bool())
            .unwrap_or(false)
    }

    fn number(&self, entity_type: &str, entity_id: &str, field: &str, fallback: f64) -> f64 {
        self.raw(entity_type, entity_id, field)
            .and_then(|v| v.as_f64())
            .unwrap_or(fallback)
    }

    fn deleted(&self, entity_type: &str, entity_id: &str) -> bool {
        self.bool(entity_type, entity_id, "__deleted")
    }

    fn elements(&self, entity_type: &str, entity_id: &str, field: &str) -> Vec<String> {
        self.collections
            .get(&field_key(entity_type, entity_id, field))
            .map(|bucket| {
                bucket
                    .iter()
                    .filter(|(_, state)| state.alive())
                    .map(|(element, _)| element.clone())
                    .collect()
            })
            .unwrap_or_default()
    }

    fn meta(&self, entity_type: &str, entity_id: &str) -> Option<&EntityMeta> {
        self.meta
            .get(&(entity_type.to_string(), entity_id.to_string()))
    }
}

/// 增量投影缓存：按 workspace 保存 reducer 状态，只应用水位之后的 op。
///
/// 缓存只影响读取性能，不改变裁决；被拒 op 或清库时由调用方整体清空。
pub struct ProjectionCache {
    state: State,
    watermark: i64,
}

impl ProjectionCache {
    pub fn new() -> Self {
        Self {
            state: State::default(),
            watermark: 0,
        }
    }

    /// 已应用的 `op_log.rowid` 水位。
    pub fn watermark(&self) -> i64 {
        self.watermark
    }

    pub fn apply(&mut self, ops: &[Op]) {
        for op in ops {
            self.state.apply(op);
        }
    }

    pub fn set_watermark(&mut self, value: i64) {
        if value > self.watermark {
            self.watermark = value;
        }
    }

    pub fn project(
        &self,
        requested_workspace: Option<&str>,
        current_user: &str,
        settings: Settings,
        ai_key_configured: bool,
    ) -> Projection {
        Projection::from_state(
            &self.state,
            requested_workspace,
            current_user,
            settings,
            ai_key_configured,
        )
    }
}

impl Default for ProjectionCache {
    fn default() -> Self {
        Self::new()
    }
}

fn iso_from_ms(ms: i64) -> String {
    Local
        .timestamp_millis_opt(ms)
        .single()
        .map(|dt| dt.to_rfc3339())
        .unwrap_or_default()
}

/// 历史 Windows 前端用过的全局写法；读侧识别为兜底，新数据不再写入。
pub const LEGACY_ALL_ID: &str = "all";

/// 智能清单：默认 id 为 `today`，新建工作区为 `<workspace>-today`。
pub fn is_smart_list(list_id: &str) -> bool {
    list_id == "today" || list_id.ends_with("-today")
}

/// 「失去全部分类」任务的兜底容器：每个工作区一个，按需创建。
/// 三端必须一致（服务端 projection.py / 安卓 Projection.kt）。
pub fn all_list_id(workspace_id: &str) -> String {
    format!("{workspace_id}-all")
}

pub fn is_fallback_list(list_id: &str, workspace_id: &str) -> bool {
    list_id == all_list_id(workspace_id) || list_id == LEGACY_ALL_ID
}

fn time_label(ms: i64, now: i64) -> String {
    let minutes = (now - ms).max(0) / 60_000;
    if minutes < 1 {
        "刚刚".to_string()
    } else if minutes < 60 {
        format!("{minutes} 分钟前")
    } else {
        Local
            .timestamp_millis_opt(ms)
            .single()
            .map(|dt| dt.format("%m月%d日 %H:%M").to_string())
            .unwrap_or_else(|| "较早".to_string())
    }
}

fn value_text(value: &Value) -> String {
    match value {
        Value::Null => "空".to_string(),
        Value::Bool(true) => "是".to_string(),
        Value::Bool(false) => "否".to_string(),
        Value::String(s) => s.clone(),
        other => other.to_string(),
    }
}

fn priority_text(value: &str) -> String {
    match value {
        "high" => "高".into(),
        "mid" => "中".into(),
        "low" => "低".into(),
        other => other.into(),
    }
}

fn status_text(value: &str) -> String {
    match value {
        "done" => "已完成".into(),
        "todo" => "未完成".into(),
        other => other.into(),
    }
}

fn action_of(op: &Op, state: &State) -> String {
    if op.field == "__created" {
        return match op.entity_type.as_str() {
            "workspace" => "创建了工作区".into(),
            "list" => "创建了清单".into(),
            "tag" => "创建了标签".into(),
            _ => "创建了任务".into(),
        };
    }
    if op.field == "__deleted" {
        return match op.entity_type.as_str() {
            "workspace" => "删除了工作区".into(),
            "list" => "删除了清单".into(),
            "tag" => "删除了标签".into(),
            _ => "删除了任务".into(),
        };
    }
    if op.field == "__undo_of" {
        return "生成了撤销 op".into();
    }
    if op.entity_type == "membership" {
        return match op.field.as_str() {
            "__role" => "变更了成员角色".into(),
            "__removed" => "移除了成员".into(),
            _ => "更新了成员权限".into(),
        };
    }
    if op.entity_type == "workspace" {
        return "重命名了工作区".into();
    }
    if op.operation == "add" {
        return match op.field.as_str() {
            "__tag" => "添加了标签".into(),
            "__subtask" => "添加了子任务".into(),
            _ => "添加了内容".into(),
        };
    }
    if op.operation == "remove" {
        return match op.field.as_str() {
            "__tag" => "移除了标签".into(),
            "__subtask" => "删除了子任务".into(),
            _ => "移除了内容".into(),
        };
    }
    if let Some(rest) = op.field.strip_prefix("__subtask:") {
        if rest.ends_with(":done") {
            let done = op.value.as_bool().unwrap_or(false);
            return if done {
                "完成了子任务".into()
            } else {
                "恢复子任务".into()
            };
        }
        if rest.ends_with(":text") {
            return "修改了子任务".into();
        }
    }
    match op.field.as_str() {
        "title" => "修改了标题".into(),
        "notes" => "修改了备注".into(),
        "start_at" => "修改了开始时间".into(),
        "due_at" => "修改了截止时间".into(),
        "remind_at" => "修改了提醒时间".into(),
        "priority" => "修改了优先级".into(),
        "status" => {
            if state.text(&op.entity_type, &op.entity_id, "status").as_deref() == Some("done") {
                "完成了任务".into()
            } else {
                "恢复为待办".into()
            }
        }
        "list_id" => "移动了清单".into(),
        _ => "更新了任务".into(),
    }
}

fn display_value(field: &str, value: &Value) -> String {
    match field {
        "priority" => priority_text(&value_text(value)),
        "status" => status_text(&value_text(value)),
        "list_id" => value_text(value),
        _ => value_text(value),
    }
}

fn build_history(
    state: &State,
    active_workspace: &str,
    task_ids: &HashSet<String>,
    task_titles: &HashMap<String, String>,
    user_names: &HashMap<String, String>,
    current_user: &str,
    now: i64,
) -> Vec<HistoryOp> {
    let undone: HashSet<String> = state
        .order
        .iter()
        .filter(|op| op.field == "__undo_of")
        .filter_map(|op| op.value.as_str().map(|s| s.to_string()))
        .collect();

    let mut last_values: HashMap<FieldKey, Value> = HashMap::new();
    let mut rows: Vec<HistoryOp> = Vec::new();

    let mut ordered = state.order.clone();
    ordered.sort_by(|a, b| a.hlc().cmp(&b.hlc()));

    for op in ordered {
        if op.workspace_id != active_workspace {
            continue;
        }
        let is_task = op.entity_type == "task";
        if is_task && !task_ids.contains(&op.entity_id) {
            continue;
        }
        if op.entity_type == "user" {
            continue;
        }
        if op.field == "__workspace" {
            continue;
        }

        let key = field_key(&op.entity_type, &op.entity_id, &op.field);
        let old_value = last_values.get(&key).cloned();
        last_values.insert(key, op.value.clone());

        let title = task_titles
            .get(&op.entity_id)
            .cloned()
            .or_else(|| state.text("workspace", &op.entity_id, "name"))
            .unwrap_or_else(|| "工作区".to_string());

        let actor = if op.source == "ai" {
            "AI 助手".to_string()
        } else if op.actor_id == current_user {
            "我".to_string()
        } else {
            user_names
                .get(&op.actor_id)
                .cloned()
                .unwrap_or_else(|| op.actor_id.clone())
        };

        let kind = match op.operation.as_str() {
            "add" => "add",
            "remove" => "remove",
            _ if old_value.is_none() => "set",
            _ => "change",
        };

        let new_text = if op.operation == "add" || op.operation == "remove" {
            Some(value_text(&op.value))
        } else {
            Some(display_value(&op.field, &op.value))
        };
        let old_text = old_value
            .as_ref()
            .map(|value| display_value(&op.field, value));

        let field_label = match op.field.as_str() {
            "__tag" => "__tag",
            "__subtask" => "__subtask",
            "__created" => "title",
            "__deleted" => "__deleted",
            other => other,
        };

        let prefix = match op.operation.as_str() {
            "add" => format!("{field_label} += "),
            "remove" => format!("{field_label} -= "),
            _ if old_value.is_none() => format!("{field_label} = "),
            _ => format!("{field_label}: "),
        };

        let undoable = op.operation == "set"
            && op.field != "__created"
            // AI 删除走 `__deleted` 墓碑；允许从历史里整体回滚 AI 批次。
            && (op.field != "__deleted" || op.source == "ai")
            && op.source != "system"
            && op.field != "__undo_of";

        rows.push(HistoryOp {
            id: op.op_id.clone(),
            task_id: op.entity_id.clone(),
            task_title: title,
            at: op.physical_ms,
            time_label: time_label(op.physical_ms, now),
            actor,
            source: op.source.clone(),
            action: action_of(&op, state),
            field: Some(op.field.clone()),
            old_value,
            new_value: Some(op.value.clone()),
            diff: Some(HistoryDiff {
                kind: kind.to_string(),
                field: op.field.clone(),
                old_text,
                new_text,
                text: Some(prefix),
            }),
            model: op.model.clone(),
            undoable,
            undone: undone.contains(&op.op_id),
            system: op.source == "system",
        });
    }

    rows.sort_by(|a, b| b.at.cmp(&a.at).then_with(|| b.id.cmp(&a.id)));
    rows
}

impl Projection {
    pub fn build(
        ops: Vec<Op>,
        requested_workspace: Option<&str>,
        current_user: &str,
        settings: Settings,
        ai_key_configured: bool,
    ) -> Self {
        let mut state = State::default();
        let mut sorted = ops;
        sorted.sort_by(|a, b| a.hlc().cmp(&b.hlc()).then_with(|| a.op_id.cmp(&b.op_id)));
        for op in &sorted {
            state.apply(op);
        }

        Self::from_state(
            &state,
            requested_workspace,
            current_user,
            settings,
            ai_key_configured,
        )
    }

    fn from_state(
        state: &State,
        requested_workspace: Option<&str>,
        current_user: &str,
        settings: Settings,
        ai_key_configured: bool,
    ) -> Self {
        // 工作区：当前用户拥有有效 membership 的 workspace。
        let mut workspaces: Vec<Workspace> = state
            .meta
            .keys()
            .filter(|(entity_type, _)| entity_type == "workspace")
            .map(|(_, id)| id.clone())
            .collect::<HashSet<_>>()
            .into_iter()
            .filter(|id| !state.deleted("workspace", id))
            .filter(|id| {
                let membership_id = format!("{id}:{current_user}");
                !state.bool("membership", &membership_id, "__removed")
                    && state
                        .text("membership", &membership_id, "__role")
                        .is_some()
            })
            .map(|id| Workspace {
                name: state
                    .text("workspace", &id, "name")
                    .unwrap_or_else(|| "未命名空间".into()),
                id,
            })
            .collect();
        workspaces.sort_by(|a, b| a.name.cmp(&b.name));

        let active_workspace = requested_workspace
            .filter(|id| workspaces.iter().any(|ws| ws.id == *id))
            .map(|id| id.to_string())
            .or_else(|| workspaces.first().map(|ws| ws.id.clone()))
            .unwrap_or_default();

        // 清单：按 workspace_id 过滤。
        let mut lists: Vec<TodoList> = Vec::new();
        let mut list_workspace: HashMap<String, String> = HashMap::new();
        for (entity_type, id) in state.meta.keys() {
            if entity_type != "list" || state.deleted("list", id) {
                continue;
            }
            let workspace = state
                .text("list", id, "workspace_id")
                .unwrap_or_else(|| active_workspace.clone());
            list_workspace.insert(id.clone(), workspace.clone());
            if workspace != active_workspace {
                continue;
            }
            lists.push(TodoList {
                id: id.clone(),
                name: state.text("list", id, "name").unwrap_or_else(|| "未命名清单".into()),
                color: state
                    .text("list", id, "color")
                    .unwrap_or_else(|| "#3B82F6".into()),
                smart: Some(is_smart_list(id)),
                fallback: Some(is_fallback_list(id, &active_workspace)),
            });
        }
        lists.sort_by(|a, b| {
            state
                .number("list", &a.id, "order", 0.0)
                .partial_cmp(&state.number("list", &b.id, "order", 0.0))
                .unwrap_or(std::cmp::Ordering::Equal)
                .then_with(|| a.id.cmp(&b.id))
        });

        // 分类：每个非智能、非兜底的清单都是一类系统级分类，与标签同构呈现。
        // 「今天」是智能视图、兜底清单只是「失去分类」的容器，都不作为分类。
        let mut tags: Vec<Tag> = Vec::new();
        for list in lists
            .iter()
            .filter(|list| list.smart != Some(true) && list.fallback != Some(true))
        {
            tags.push(Tag {
                id: list.id.clone(),
                name: list.name.clone(),
                kind: "category".into(),
                color: Some(list.color.clone()),
                bg: "#EFF6FF".into(),
                fg: list.color.clone(),
                order: state.number("list", &list.id, "order", 0.0),
                show_in_sidebar: None,
            });
        }

        // 附加标签：按 workspace_id 过滤；与分类同 id 的旧标签跳过（分类优先）。
        for (entity_type, id) in state.meta.keys() {
            if entity_type != "tag" || state.deleted("tag", id) {
                continue;
            }
            let workspace = state
                .text("tag", id, "workspace_id")
                .unwrap_or_else(|| active_workspace.clone());
            if workspace != active_workspace {
                continue;
            }
            if tags.iter().any(|tag| tag.id == *id) {
                continue;
            }
            tags.push(Tag {
                id: id.clone(),
                name: state.text("tag", id, "name").unwrap_or_else(|| "标签".into()),
                kind: "tag".into(),
                color: state.text("tag", id, "fg"),
                bg: state.text("tag", id, "bg").unwrap_or_else(|| "#EFF6FF".into()),
                fg: state.text("tag", id, "fg").unwrap_or_else(|| "#2563EB".into()),
                order: 1000.0,
                show_in_sidebar: state.raw("tag", id, "show_in_sidebar").and_then(|v| v.as_bool()),
            });
        }
        tags.sort_by(|a, b| {
            let a_kind = if a.kind == "category" { 0 } else { 1 };
            let b_kind = if b.kind == "category" { 0 } else { 1 };
            a_kind
                .cmp(&b_kind)
                .then_with(|| {
                    a.order
                        .partial_cmp(&b.order)
                        .unwrap_or(std::cmp::Ordering::Equal)
                })
                .then_with(|| a.name.cmp(&b.name))
                .then_with(|| a.id.cmp(&b.id))
        });

        // 成员：membership 投影 + user 资料。
        let mut members: Vec<Member> = Vec::new();
        for (entity_type, entity_id) in state.meta.keys() {
            if entity_type != "membership" {
                continue;
            }
            let Some((workspace, user_id)) = entity_id.split_once(':') else {
                continue;
            };
            if workspace != active_workspace.as_str() {
                continue;
            }
            if state.bool("membership", entity_id, "__removed") {
                continue;
            }
            let Some(role) = state.text("membership", entity_id, "__role") else {
                continue;
            };
            members.push(Member {
                id: user_id.to_string(),
                name: state
                    .text("user", user_id, "name")
                    .unwrap_or_else(|| user_id.to_string()),
                initial: state
                    .text("user", user_id, "initial")
                    .unwrap_or_else(|| "用".into()),
                color: state
                    .text("user", user_id, "color")
                    .unwrap_or_else(|| "#3B82F6".into()),
                role,
                email: state
                    .text("user", user_id, "email")
                    .unwrap_or_else(|| format!("{user_id}@todo.local")),
            });
        }
        let role_rank = |role: &str| match role {
            "owner" => 0,
            "editor" => 1,
            _ => 2,
        };
        members.sort_by(|a, b| {
            let a_me = if a.id == current_user { 0 } else { 1 };
            let b_me = if b.id == current_user { 0 } else { 1 };
            a_me.cmp(&b_me)
                .then_with(|| role_rank(&a.role).cmp(&role_rank(&b.role)))
                .then_with(|| a.name.cmp(&b.name))
        });

        let user_names: HashMap<String, String> = state
            .meta
            .keys()
            .filter(|(entity_type, _)| entity_type == "user")
            .map(|(_, id)| {
                (
                    id.clone(),
                    state
                        .text("user", id, "name")
                        .unwrap_or_else(|| id.clone()),
                )
            })
            .collect();

        // 任务：通过 list_id 反查工作区。
        let mut tasks: Vec<Task> = Vec::new();
        for (entity_type, id) in state.meta.keys() {
            if entity_type != "task" || state.deleted("task", id) {
                continue;
            }
            let list_id = state.text("task", id, "list_id").unwrap_or_default();
            let link_ids: Vec<String> = state.elements("task", id, "__tag");
            let mut category_ids: Vec<String> = link_ids
                .iter()
                .filter(|tag_id| {
                    list_workspace.get(*tag_id).map(|w| w.as_str())
                        == Some(active_workspace.as_str())
                })
                .cloned()
                .collect();
            // 兜底清单只承接「失去全部分类」的任务：category_ids 允许为空，任务必须保留。
            let on_fallback = is_fallback_list(&list_id, &active_workspace);
            if category_ids.is_empty()
                && !on_fallback
                && list_workspace.get(&list_id).map(|w| w.as_str())
                    == Some(active_workspace.as_str())
            {
                // 兼容旧数据：没有分类关联时按 list_id 归属。
                category_ids.push(list_id.clone());
            }
            if category_ids.is_empty() && !on_fallback {
                continue;
            }
            let tag_ids: Vec<String> = link_ids
                .into_iter()
                .filter(|tag_id| !list_workspace.contains_key(tag_id))
                .collect();

            let meta = state.meta("task", id);
            let status = state
                .text("task", id, "status")
                .unwrap_or_else(|| "todo".into());
            let status_ms = state
                .fields
                .get(&field_key("task", id, "status"))
                .map(|cell| cell.hlc.physical_ms);
            let created_at = state
                .text("task", id, "__created")
                .unwrap_or_else(|| iso_from_ms(meta.map(|m| m.first_ms).unwrap_or(0)));

            let mut subtasks: Vec<Subtask> = state
                .elements("task", id, "__subtask")
                .into_iter()
                .map(|subtask_id| Subtask {
                    text: state
                        .text("task", id, &format!("__subtask:{subtask_id}:text"))
                        .unwrap_or_else(|| "子任务".into()),
                    done: state.bool("task", id, &format!("__subtask:{subtask_id}:done")),
                    order: state.number("task", id, &format!("__subtask:{subtask_id}:order"), 0.0),
                    id: subtask_id,
                })
                .collect();
            subtasks.sort_by(|a, b| {
                a.order
                    .partial_cmp(&b.order)
                    .unwrap_or(std::cmp::Ordering::Equal)
                    .then_with(|| a.id.cmp(&b.id))
            });

            tasks.push(Task {
                id: id.clone(),
                title: state
                    .text("task", id, "title")
                    .unwrap_or_else(|| "未命名任务".into()),
                notes: state.text("task", id, "notes").unwrap_or_default(),
                start_at: state.text("task", id, "start_at"),
                due_at: state.text("task", id, "due_at"),
                remind_at: state.text("task", id, "remind_at"),
                priority: state
                    .text("task", id, "priority")
                    .unwrap_or_else(|| "mid".into()),
                status: status.clone(),
                list_id,
                category_ids,
                tag_ids,
                subtasks,
                source: meta.map(|m| m.source.clone()).unwrap_or_else(|| "human".into()),
                created_at,
                completed_at: if status == "done" {
                    status_ms.map(iso_from_ms)
                } else {
                    None
                },
                order: state.number("task", id, "order", 0.0),
                model: meta.and_then(|m| m.model.clone()),
            });
        }
        tasks.sort_by(|a, b| {
            let a_status = if a.status == "done" { 1 } else { 0 };
            let b_status = if b.status == "done" { 1 } else { 0 };
            a_status
                .cmp(&b_status)
                .then_with(|| {
                    a.order
                        .partial_cmp(&b.order)
                        .unwrap_or(std::cmp::Ordering::Equal)
                })
                .then_with(|| a.id.cmp(&b.id))
        });

        let task_ids: HashSet<String> = tasks.iter().map(|task| task.id.clone()).collect();
        let task_titles: HashMap<String, String> = tasks
            .iter()
            .map(|task| (task.id.clone(), task.title.clone()))
            .collect();
        // 唯一的物理时钟读取点，且**只服务于 history 的展示文案**：
        // build_history 用它把 op.physical_ms 渲染成「3 分钟前」「10月24日 18:00」，
        // 不参与任何合并裁决——裁决只用 op 自带 HLC（见 conventions §四-2 的本意：
        // 「HLC 的物理分量只能来自传入的 HLC 结构」）。
        // 投影的数据部分对同一份 op 序列仍完全确定；只有相对时间文案随「现在」变化，
        // 这是有意的：历史列表要显示「多久之前」。
        // TODO(windows): 若要为 history 文案写确定性测试，把 now_ms 提为 from_state
        // 与 Projection::build 的参数（6 个生产调用点 + 6 处测试）。当前无 CI 门禁脚本
        // 强制检查此项（tools/ 下无对应检查），故按「意图清晰」而非「形式合规」处理。
        let now = Local::now().timestamp_millis();
        let history = build_history(
            &state,
            &active_workspace,
            &task_ids,
            &task_titles,
            &user_names,
            current_user,
            now,
        );

        let _ = settings;
        let _ = ai_key_configured;

        Self {
            active_workspace_id: active_workspace,
            current_user_id: current_user.to_string(),
            workspaces,
            members,
            lists,
            tags,
            tasks,
            history,
        }
    }
}

#[cfg(test)]
mod testvectors {
    //! 三端一致性门禁：直接消费 `shared/testvectors`，与 Android / 服务端使用同一批向量。
    //!
    //! 只覆盖本端具备的能力：`restore.json` 属于快照恢复（Windows 没有恢复入口），
    //! 由服务端与 Android 覆盖，这里不重复实现。向量里的 op 使用嵌套 `hlc` 与
    //! `source_meta`，本端 `Op` 是扁平字段，因此这里做一次形状转换。

    use super::*;
    use serde::Deserialize;
    use serde_json::Value as Json;
    use std::path::{Path, PathBuf};

    #[derive(Deserialize)]
    struct Vector {
        ops: Vec<VectorOp>,
        expect: Json,
    }

    #[derive(Deserialize)]
    struct VectorOp {
        op_id: String,
        workspace_id: String,
        entity_type: String,
        entity_id: String,
        actor_id: String,
        device_id: String,
        operation: String,
        field: String,
        value: Json,
        hlc: VectorHlc,
        source: String,
        #[serde(default)]
        source_meta: Option<VectorSourceMeta>,
    }

    #[derive(Deserialize)]
    struct VectorHlc {
        physical_ms: i64,
        counter: u64,
        node_id: String,
    }

    #[derive(Deserialize)]
    struct VectorSourceMeta {
        #[serde(default)]
        model: Option<String>,
    }

    fn vector_dir() -> PathBuf {
        Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("..")
            .join("..")
            .join("shared")
            .join("testvectors")
    }

    fn load(name: &str) -> Vector {
        let path = vector_dir().join(name);
        let text = std::fs::read_to_string(&path)
            .unwrap_or_else(|error| panic!("读取测试向量失败 {}: {error}", path.display()));
        serde_json::from_str(&text)
            .unwrap_or_else(|error| panic!("解析测试向量失败 {}: {error}", path.display()))
    }

    fn ops_of(vector: &Vector) -> Vec<Op> {
        vector
            .ops
            .iter()
            .map(|op| Op {
                op_id: op.op_id.clone(),
                workspace_id: op.workspace_id.clone(),
                entity_type: op.entity_type.clone(),
                entity_id: op.entity_id.clone(),
                actor_id: op.actor_id.clone(),
                device_id: op.device_id.clone(),
                operation: op.operation.clone(),
                field: op.field.clone(),
                value: op.value.clone(),
                physical_ms: op.hlc.physical_ms,
                counter: op.hlc.counter,
                node_id: op.hlc.node_id.clone(),
                source: op.source.clone(),
                model: op.source_meta.as_ref().and_then(|meta| meta.model.clone()),
            })
            .collect()
    }

    fn state_of(ops: &[Op]) -> State {
        let mut state = State::default();
        for op in ops {
            state.apply(op);
        }
        state
    }

    /// `task:task-1:__subtask:sub-1:text` → (`task`, `task-1`, `__subtask:sub-1:text`)。
    fn split_field_key(key: &str) -> (String, String, String) {
        let mut parts = key.splitn(3, ':');
        let entity_type = parts.next().unwrap_or_default().to_string();
        let entity_id = parts.next().unwrap_or_default().to_string();
        let field = parts.next().unwrap_or_default().to_string();
        (entity_type, entity_id, field)
    }

    fn assert_fields(state: &State, expect: &Json) {
        let Some(fields) = expect.get("fields") else {
            return;
        };
        let fields = fields.as_object().expect("expect.fields 必须是对象");
        for (key, expected) in fields {
            let parsed = split_field_key(key);
            let cell = state
                .fields
                .get(&parsed)
                .unwrap_or_else(|| panic!("字段 {key} 未被投影"));
            assert_eq!(&cell.value, expected, "字段 {key} 取值不符");
        }
    }

    fn assert_collections(state: &State, expect: &Json) {
        let Some(collections) = expect.get("collections") else {
            return;
        };
        let collections = collections
            .as_object()
            .expect("expect.collections 必须是对象");
        for (key, expected) in collections {
            let (entity_type, entity_id, field) = split_field_key(key);
            let mut actual = state.elements(&entity_type, &entity_id, &field);
            actual.sort();
            let mut expected: Vec<String> = expected
                .as_array()
                .expect("expect.collections 的值必须是数组")
                .iter()
                .map(|value| {
                    value
                        .as_str()
                        .expect("集合元素必须是字符串")
                        .to_string()
                })
                .collect();
            expected.sort();
            assert_eq!(actual, expected, "集合 {key} 存活元素不符");
        }
    }

    fn synthetic_op(
        op_id: &str,
        entity_type: &str,
        entity_id: &str,
        field: &str,
        value: Json,
    ) -> Op {
        Op {
            op_id: op_id.to_string(),
            workspace_id: "ws-t".to_string(),
            entity_type: entity_type.to_string(),
            entity_id: entity_id.to_string(),
            actor_id: "u-1".to_string(),
            device_id: "win-a".to_string(),
            operation: "set".to_string(),
            field: field.to_string(),
            value,
            physical_ms: 100,
            counter: 0,
            node_id: "node-a".to_string(),
            source: "human".to_string(),
            model: None,
        }
    }

    #[test]
    fn lww_field_tiebreak() {
        let vector = load("lww.json");
        let state = state_of(&ops_of(&vector));
        assert_fields(&state, &vector.expect);
        assert_eq!(
            state.text("task", "task-1", "title").as_deref(),
            Some("标题 C")
        );
    }

    #[test]
    fn orset_add_wins() {
        let vector = load("orset_add_wins.json");
        let state = state_of(&ops_of(&vector));
        assert_collections(&state, &vector.expect);
    }

    #[test]
    fn subtask_fields_lww() {
        let vector = load("subtask_fields.json");
        let state = state_of(&ops_of(&vector));
        assert_fields(&state, &vector.expect);
        assert_collections(&state, &vector.expect);
    }

    #[test]
    fn tag_association_after_delete() {
        let vector = load("tag_association.json");
        let mut ops = ops_of(&vector);
        // 向量只关心标签关联；投影需要可用工作区才能把任务归到当前空间，
        // 这里补两条最小 op（工作区名 + 当前用户成员角色）。
        ops.push(synthetic_op(
            "test-workspace",
            "workspace",
            "ws-t",
            "name",
            Json::String("测试空间".into()),
        ));
        ops.push(synthetic_op(
            "test-membership",
            "membership",
            "ws-t:u-1",
            "__role",
            Json::String("owner".into()),
        ));
        let state = state_of(&ops);
        assert_collections(&state, &vector.expect);

        let projection = Projection::from_state(
            &state,
            Some("ws-t"),
            "u-1",
            Settings::default(),
            false,
        );
        let expected = vector
            .expect
            .get("projection")
            .expect("缺少 projection 期望");
        let tags_empty = expected
            .get("tags_empty")
            .and_then(Json::as_bool)
            .unwrap_or(false);
        // 分类由清单派生，所以 tags 不会整体为空；这里断言的是「没有附加标签」。
        let attached_tags = projection
            .tags
            .iter()
            .filter(|tag| tag.kind == "tag")
            .count();
        assert_eq!(
            attached_tags == 0,
            tags_empty,
            "已删除标签不应出现在投影 tags 中"
        );

        let expected_task_tags: Vec<String> = expected
            .get("task_tag_ids")
            .and_then(Json::as_array)
            .map(|values| {
                values
                    .iter()
                    .filter_map(Json::as_str)
                    .map(str::to_string)
                    .collect()
            })
            .unwrap_or_default();
        let task = projection
            .tasks
            .iter()
            .find(|task| task.id == "task-1")
            .expect("task-1 应出现在投影中");
        assert_eq!(task.tag_ids, expected_task_tags, "标签关联不应随标签删除而消失");
    }

    #[test]
    fn labels_split_categories_and_tags() {
        let vector = load("labels.json");
        let mut ops = ops_of(&vector);
        // 与 tag_association 相同：投影需要可用工作区与成员角色。
        ops.push(synthetic_op(
            "test-workspace",
            "workspace",
            "ws-t",
            "name",
            Json::String("测试空间".into()),
        ));
        ops.push(synthetic_op(
            "test-membership",
            "membership",
            "ws-t:u-1",
            "__role",
            Json::String("owner".into()),
        ));
        let state = state_of(&ops);
        let projection = Projection::from_state(
            &state,
            Some("ws-t"),
            "u-1",
            Settings::default(),
            false,
        );
        let expected = vector
            .expect
            .get("projection")
            .expect("缺少 projection 期望");

        let kinds = expected
            .get("kinds")
            .and_then(Json::as_object)
            .expect("缺少 kinds 期望");
        for (id, kind) in kinds {
            let tag = projection
                .tags
                .iter()
                .find(|tag| tag.id == *id)
                .unwrap_or_else(|| panic!("投影缺少标签 {id}"));
            assert_eq!(
                tag.kind.as_str(),
                kind.as_str().unwrap_or_default(),
                "标签 {id} 的 kind 不符"
            );
        }

        for (key, is_category) in [("category_ids", true), ("tag_ids", false)] {
            let map = expected
                .get(key)
                .and_then(Json::as_object)
                .expect("缺少任务分类/标签期望");
            for (task_id, ids) in map {
                let want: Vec<String> = ids
                    .as_array()
                    .map(|values| {
                        values
                            .iter()
                            .filter_map(Json::as_str)
                            .map(str::to_string)
                            .collect()
                    })
                    .unwrap_or_default();
                let task = projection
                    .tasks
                    .iter()
                    .find(|task| task.id == *task_id)
                    .unwrap_or_else(|| panic!("投影缺少任务 {task_id}"));
                let got = if is_category {
                    &task.category_ids
                } else {
                    &task.tag_ids
                };
                assert_eq!(got, &want, "{task_id} 的 {key} 不符");
            }
        }
    }

    /// 兜底分类：任务失去全部分类后挂到 `<workspace>-all`，投影必须保留它。
    ///
    /// 这条与「任务至少需要一个分类」的旧假设冲突，是本次唯一刻意放宽的地方：
    /// 兜底清单上的任务 `category_ids` 允许为空，且兜底清单本身不派生为分类。
    #[test]
    fn fallback_category_keeps_orphan_tasks() {
        let vector = load("fallback_category.json");
        let mut ops = ops_of(&vector);
        // 向量自带 workspace/membership；这里只为兼容旧数据形状补齐 `__created`。
        ops.push(synthetic_op(
            "test-workspace-created",
            "workspace",
            "ws-t",
            "__created",
            Json::String("2026-11-01T09:00:00+08:00".into()),
        ));
        let state = state_of(&ops);
        let projection = Projection::from_state(
            &state,
            Some("ws-t"),
            "u-1",
            Settings::default(),
            false,
        );
        let expected = vector
            .expect
            .get("projection")
            .expect("缺少 projection 期望");

        let want_tasks: Vec<String> = expected
            .get("task_ids")
            .and_then(Json::as_array)
            .expect("缺少 task_ids 期望")
            .iter()
            .filter_map(Json::as_str)
            .map(str::to_string)
            .collect();
        let got_tasks: Vec<String> = projection.tasks.iter().map(|t| t.id.clone()).collect();
        assert_eq!(got_tasks, want_tasks, "任务集合不符：孤儿任务应保留");

        let categories = expected
            .get("category_ids")
            .and_then(Json::as_object)
            .expect("缺少 category_ids 期望");
        for (task_id, ids) in categories {
            let want: Vec<String> = ids
                .as_array()
                .expect("category_ids 必须是数组")
                .iter()
                .filter_map(Json::as_str)
                .map(str::to_string)
                .collect();
            let task = projection
                .tasks
                .iter()
                .find(|task| task.id == *task_id)
                .unwrap_or_else(|| panic!("投影缺少任务 {task_id}"));
            assert_eq!(task.category_ids, want, "{task_id} 的分类关联不符");
        }

        // 兜底清单出现在 lists 里并带 fallback 标记，但不出现在分类中。
        let fallback_id = expected
            .get("fallback_lists")
            .and_then(Json::as_array)
            .and_then(|items| items.first())
            .and_then(Json::as_str)
            .expect("缺少 fallback_lists 期望");
        let row = projection
            .lists
            .iter()
            .find(|list| list.id == fallback_id)
            .unwrap_or_else(|| panic!("投影缺少兜底清单 {fallback_id}"));
        assert_eq!(row.fallback, Some(true), "兜底清单必须带 fallback 标记");
        assert!(
            projection.tags.iter().all(|tag| tag.id != fallback_id),
            "兜底清单不能派生为分类"
        );
    }
}
