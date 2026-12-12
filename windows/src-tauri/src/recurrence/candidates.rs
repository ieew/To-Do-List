//! 离线候选：设备在执行前于本机展开本轮任务树，提交时带上候选与 ID 映射。
//!
//! 服务端收到候选后会用同一套 `validate_definition` 复核结构、比对来源修订，
//! 并采纳 `id_map` 里的本地 ID 生成整棵树，因此这里的校验口径必须与服务端一致：
//! 单根、父存在、无环、深度 ≤20、节点 ≤200，时间只有 `unset / absolute / relative` 三种写法。
//!
//! 本模块是纯函数：不依赖 tauri，也不读物理时钟——「本轮触发时刻」由调用方传入，
//! 相对时间只以它换算，保证同一次提交在任何时刻重放都得到同一棵候选树。

use serde_json::{json, Map, Value};
use std::collections::{BTreeMap, HashMap, HashSet};

/// 候选节点上限（与服务端 `MAX_NODES` 一致）。
pub const MAX_NODES: usize = 200;
/// 候选深度上限（与服务端 `MAX_DEPTH` 一致，根节点算第 1 层）。
pub const MAX_DEPTH: usize = 20;
/// 候选与模板共用同一份 schema 版本。
pub const SCHEMA_VERSION: i64 = 1;
/// 节点 ID 长度上限（服务端同样限制 1–64 字符）。
const MAX_NODE_ID_LEN: usize = 64;
/// 本地 ID 长度上限（服务端校验 `id_map` 值 1–64 字符）。
const MAX_LOCAL_ID_LEN: usize = 64;
/// 需要解析成绝对时间的任务字段。
const TIME_FIELDS: [&str; 3] = ["start_at", "due_at", "remind_at"];

/// 本地展开候选时的可识别错误。`code` 为英文（可跨 IPC 展示），`message` 为中文。
#[derive(Clone, Debug, PartialEq, Eq, thiserror::Error)]
pub enum CandidateError {
    #[error("任务定义必须是 JSON 对象")]
    NotObject,
    #[error("任务定义版本 {0} 不受支持")]
    UnsupportedSchema(i64),
    #[error("任务定义至少需要一个节点")]
    Empty,
    #[error("候选节点数 {0} 超过上限 200")]
    TooManyNodes(usize),
    #[error("候选节点必须是 JSON 对象")]
    NodeNotObject,
    #[error("节点标识必须为 1–64 字符")]
    InvalidNodeId,
    #[error("节点标识重复：{0}")]
    DuplicateNodeId(String),
    #[error("节点 {0} 的父节点标识必须是字符串或 null")]
    InvalidParent(String),
    #[error("节点 {0} 的类型必须是 task 或 checklist")]
    InvalidKind(String),
    #[error("节点 {0} 引用了不存在的父节点")]
    MissingParent(String),
    #[error("节点 {0} 形成了环")]
    Cycle(String),
    #[error("候选深度超过上限 20")]
    TooDeep,
    #[error("任务定义必须恰好有一个根节点（当前 {0} 个）")]
    MultipleRoots(usize),
    #[error("声明的根节点不存在")]
    RootMissing,
    #[error("根节点与声明不一致")]
    RootMismatch,
    #[error("任务字段必须是 JSON 对象")]
    FieldsNotObject,
    #[error("{field} 的时间写法无法识别")]
    InvalidTime { field: String },
    #[error("{field} 的相对偏移必须是整数秒")]
    InvalidOffset { field: String },
    #[error("{field} 超出可表示的时间范围")]
    TimeOutOfRange { field: String },
    #[error("本地节点 ID 必须为 1–64 字符")]
    InvalidLocalId,
    #[error("本地节点 ID 重复：{0}")]
    DuplicateLocalId(String),
    #[error("{0}")]
    SourceMissing(String),
}

impl CandidateError {
    /// 跨 IPC 的错误码：结构问题统一为 `candidate_invalid`，超限与来源缺失各自成码。
    pub fn code(&self) -> &'static str {
        match self {
            Self::TooManyNodes(_) => "candidate_too_large",
            Self::SourceMissing(_) => "candidate_source_missing",
            _ => "candidate_invalid",
        }
    }
}

/// 计划来源解析出的定义：模板来源带来源修订，内联与快照来源没有。
#[derive(Clone, Debug, PartialEq)]
pub struct SourceDefinition {
    pub source_kind: String,
    pub definition: Value,
    /// 模板来源时为当前模板修订；提交时作为 `candidate_revision` 随候选一起上报。
    pub revision: Option<i64>,
}

/// 本地展开后的候选：已解析时间的任务树与本地 ID 映射。
#[derive(Clone, Debug, PartialEq)]
pub struct CandidateTree {
    /// 与模板 `definition` 同结构，时间已解析为绝对时间。
    pub candidates: Value,
    /// 模板 node_id → 本机生成的任务/步骤 ID。
    pub id_map: BTreeMap<String, String>,
    /// 节点数（父先子后排序后的长度），界面直接展示。
    pub node_count: usize,
}

/// 随提交携带的候选载荷：候选树、来源修订与 ID 映射。
#[derive(Clone, Debug, Default, PartialEq)]
pub struct DeviceRunCandidate {
    pub candidates: Value,
    pub candidate_revision: Option<i64>,
    pub id_map: BTreeMap<String, String>,
}

impl DeviceRunCandidate {
    /// 由展开结果组装提交载荷；非模板来源没有来源修订。
    pub fn new(tree: &CandidateTree, candidate_revision: Option<i64>) -> Self {
        Self {
            candidates: tree.candidates.clone(),
            candidate_revision,
            id_map: tree.id_map.clone(),
        }
    }
}

/// 一个已校验过的候选节点。
struct NodeRef<'a> {
    parent: Option<String>,
    kind: &'a str,
    raw: &'a Map<String, Value>,
}

/// 从计划来源解析本轮使用的定义。
///
/// - `template`：在 `GET /v1/templates` 的响应里找 `source_id` 对应的模板，
///   用它的 `definition` 与 `revision`（服务端会比对修订，过期则要求重新生成）。
/// - `inline` / `snapshot`：用计划自带的 `definition`，没有来源修订。
pub fn definition_for_source(
    source_kind: &str,
    source_id: Option<&str>,
    plan_definition: Option<&Value>,
    templates: Option<&Value>,
) -> Result<SourceDefinition, CandidateError> {
    let kind = if source_kind.trim().is_empty() {
        "inline"
    } else {
        source_kind
    };
    if kind != "template" {
        let definition = plan_definition
            .filter(|value| value.is_object())
            .ok_or_else(|| CandidateError::SourceMissing("计划缺少可用的任务定义".to_string()))?;
        return Ok(SourceDefinition {
            source_kind: kind.to_string(),
            definition: definition.clone(),
            revision: None,
        });
    }

    let source_id = source_id
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .ok_or_else(|| CandidateError::SourceMissing("计划没有绑定模板".to_string()))?;
    let entries = templates
        .and_then(|value| value.get("templates"))
        .and_then(Value::as_array)
        .ok_or_else(|| {
            CandidateError::SourceMissing("模板列表无法解析，无法生成本轮候选".to_string())
        })?;
    let entry = entries
        .iter()
        .find(|item| item.get("id").and_then(Value::as_str) == Some(source_id))
        .ok_or_else(|| {
            CandidateError::SourceMissing(format!("模板 {source_id} 不存在或已被删除"))
        })?;
    let definition = entry
        .get("definition")
        .filter(|value| value.is_object())
        .ok_or_else(|| CandidateError::SourceMissing("模板缺少可用的任务定义".to_string()))?;
    Ok(SourceDefinition {
        source_kind: "template".to_string(),
        definition: definition.clone(),
        revision: entry.get("revision").and_then(number_to_i64),
    })
}

/// 数值字段兼容整数与浮点：服务端用 float 存修订号。
fn number_to_i64(value: &Value) -> Option<i64> {
    match value {
        Value::Number(number) => number
            .as_i64()
            .or_else(|| number.as_f64().map(|value| value.round() as i64)),
        _ => None,
    }
}

/// 本地展开候选：为每个节点生成 `cand-<uuid>` 形式的本地 ID。
///
/// `reference_ms` 是「本轮触发时刻」：定时轮次用服务端的 `next_due_ms`，
/// 手动轮次用本机提交时刻。相对偏移只以它为基准换算。
pub fn expand_definition(
    definition: &Value,
    reference_ms: i64,
) -> Result<CandidateTree, CandidateError> {
    expand_definition_with(definition, reference_ms, |_node_id| {
        format!("cand-{}", uuid::Uuid::new_v4())
    })
}

/// 展开候选并注入本地 ID 生成器（测试用确定性 ID；生产用 uuid）。
pub fn expand_definition_with<'a, F>(
    definition: &Value,
    reference_ms: i64,
    mut local_id: F,
) -> Result<CandidateTree, CandidateError>
where
    F: FnMut(&str) -> String,
{
    let object = definition.as_object().ok_or(CandidateError::NotObject)?;
    let schema = object
        .get("schema_version")
        .and_then(Value::as_i64)
        .unwrap_or_default();
    if schema != SCHEMA_VERSION {
        return Err(CandidateError::UnsupportedSchema(schema));
    }
    let raw_nodes = object
        .get("nodes")
        .and_then(Value::as_array)
        .ok_or(CandidateError::Empty)?;
    if raw_nodes.is_empty() {
        return Err(CandidateError::Empty);
    }
    if raw_nodes.len() > MAX_NODES {
        return Err(CandidateError::TooManyNodes(raw_nodes.len()));
    }

    let mut nodes: HashMap<String, NodeRef<'_>> = HashMap::new();
    let mut order_index: HashMap<String, usize> = HashMap::new();
    for (index, raw) in raw_nodes.iter().enumerate() {
        let node = raw.as_object().ok_or(CandidateError::NodeNotObject)?;
        let node_id = node
            .get("node_id")
            .and_then(Value::as_str)
            .unwrap_or_default();
        if node_id.is_empty() || node_id.chars().count() > MAX_NODE_ID_LEN {
            return Err(CandidateError::InvalidNodeId);
        }
        if nodes.contains_key(node_id) {
            return Err(CandidateError::DuplicateNodeId(node_id.to_string()));
        }
        let parent = match node.get("parent_node_id") {
            None | Some(Value::Null) => None,
            Some(Value::String(value)) => Some(value.clone()),
            Some(_) => return Err(CandidateError::InvalidParent(node_id.to_string())),
        };
        let kind = node.get("kind").and_then(Value::as_str).unwrap_or_default();
        if kind != "task" && kind != "checklist" {
            return Err(CandidateError::InvalidKind(node_id.to_string()));
        }
        order_index.insert(node_id.to_string(), index);
        nodes.insert(
            node_id.to_string(),
            NodeRef {
                parent,
                kind,
                raw: node,
            },
        );
    }

    // 父引用必须存在，且不能成环；同时算出每个节点的深度（根为 1）。
    let mut depth: HashMap<String, usize> = HashMap::new();
    for node_id in nodes.keys() {
        let mut chain: Vec<String> = Vec::new();
        let mut current = Some(node_id.clone());
        // 用 clone 取当前节点，循环结束后 `current` 仍可用于读取已知祖先深度。
        while let Some(id) = current.clone() {
            if depth.contains_key(&id) {
                break;
            }
            if chain.contains(&id) {
                return Err(CandidateError::Cycle(id));
            }
            chain.push(id.clone());
            let parent = match nodes.get(&id) {
                Some(node) => node.parent.clone(),
                None => return Err(CandidateError::MissingParent(id)),
            };
            if let Some(parent_id) = parent.as_deref() {
                if !nodes.contains_key(parent_id) {
                    return Err(CandidateError::MissingParent(parent_id.to_string()));
                }
            }
            current = parent;
        }
        let base = current
            .as_deref()
            .and_then(|id| depth.get(id).copied())
            .unwrap_or_default();
        for (offset, item) in chain.iter().rev().enumerate() {
            depth.insert(item.clone(), base + offset + 1);
        }
    }
    if depth.values().any(|value| *value > MAX_DEPTH) {
        return Err(CandidateError::TooDeep);
    }

    let roots: Vec<&String> = nodes
        .iter()
        .filter(|(_, node)| node.parent.is_none())
        .map(|(node_id, _)| node_id)
        .collect();
    if roots.len() != 1 {
        return Err(CandidateError::MultipleRoots(roots.len()));
    }
    let root_id = roots[0].clone();
    match object.get("root_id") {
        None | Some(Value::Null) => {}
        Some(Value::String(declared)) => {
            if !nodes.contains_key(declared) {
                return Err(CandidateError::RootMissing);
            }
            if declared != &root_id {
                return Err(CandidateError::RootMismatch);
            }
        }
        Some(_) => return Err(CandidateError::RootMismatch),
    }

    // 父先子后：按深度稳定排序，同深度保持定义里的书写顺序（与服务端一致）。
    let mut ordered: Vec<&String> = nodes.keys().collect();
    ordered.sort_by_key(|node_id| {
        (
            depth.get(*node_id).copied().unwrap_or_default(),
            order_index.get(*node_id).copied().unwrap_or_default(),
        )
    });

    let mut out_nodes: Vec<Value> = Vec::with_capacity(ordered.len());
    let mut id_map: BTreeMap<String, String> = BTreeMap::new();
    let mut seen_ids: HashSet<String> = HashSet::new();
    for node_id in &ordered {
        let node = nodes
            .get(*node_id)
            .ok_or_else(|| CandidateError::MissingParent((*node_id).clone()))?;
        let mut out = node.raw.clone();
        if node.kind == "task" {
            if let Some(fields) = node.raw.get("fields") {
                let fields = fields.as_object().ok_or(CandidateError::FieldsNotObject)?;
                let mut resolved = Map::new();
                for (field_name, value) in fields {
                    if TIME_FIELDS.contains(&field_name.as_str()) {
                        // `unset` 不输出该字段，避免服务端把「无时间」当成显式值。
                        if let Some(value) = resolve_time(field_name, value, reference_ms)? {
                            resolved.insert(field_name.clone(), value);
                        }
                    } else {
                        resolved.insert(field_name.clone(), value.clone());
                    }
                }
                out.insert("fields".to_string(), Value::Object(resolved));
            }
        }
        let generated = local_id((*node_id).as_str());
        if generated.is_empty() || generated.chars().count() > MAX_LOCAL_ID_LEN {
            return Err(CandidateError::InvalidLocalId);
        }
        if !seen_ids.insert(generated.clone()) {
            return Err(CandidateError::DuplicateLocalId(generated));
        }
        id_map.insert((*node_id).clone(), generated);
        out_nodes.push(Value::Object(out));
    }

    let mut root_object = Map::new();
    root_object.insert("schema_version".to_string(), json!(SCHEMA_VERSION));
    root_object.insert("root_id".to_string(), Value::String(root_id));
    root_object.insert("nodes".to_string(), Value::Array(out_nodes));
    Ok(CandidateTree {
        candidates: Value::Object(root_object),
        id_map,
        node_count: ordered.len(),
    })
}

/// 把三种时间写法解析成候选里的写法。
///
/// `unset` → `None`（该字段不输出）；`absolute` 原样保留定义里的值；
/// `relative` 以 `reference_ms` 为基准换算成带 `Z` 的 RFC 3339（秒精度）。
pub fn resolve_time(
    field: &str,
    value: &Value,
    reference_ms: i64,
) -> Result<Option<Value>, CandidateError> {
    let object = value.as_object().ok_or_else(|| CandidateError::InvalidTime {
        field: field.to_string(),
    })?;
    let kind = object.get("kind").and_then(Value::as_str).unwrap_or_default();
    match kind {
        "unset" => Ok(None),
        "absolute" => {
            let raw = object
                .get("value")
                .and_then(Value::as_str)
                .ok_or_else(|| CandidateError::InvalidTime {
                    field: field.to_string(),
                })?;
            Ok(Some(json!({ "kind": "absolute", "value": raw })))
        }
        "relative" => {
            let offset = object
                .get("offset_seconds")
                .and_then(Value::as_i64)
                .ok_or_else(|| CandidateError::InvalidOffset {
                    field: field.to_string(),
                })?;
            let delta = offset
                .checked_mul(1000)
                .ok_or_else(|| CandidateError::InvalidOffset {
                    field: field.to_string(),
                })?;
            let at_ms = reference_ms
                .checked_add(delta)
                .ok_or_else(|| CandidateError::TimeOutOfRange {
                    field: field.to_string(),
                })?;
            Ok(Some(json!({
                "kind": "absolute",
                "value": rfc3339(at_ms, field)?,
            })))
        }
        _ => Err(CandidateError::InvalidTime {
            field: field.to_string(),
        }),
    }
}

/// 毫秒时间戳 → 带 `Z` 的秒精度 RFC 3339（服务端只把它当字符串存进字段）。
fn rfc3339(at_ms: i64, field: &str) -> Result<String, CandidateError> {
    use chrono::{SecondsFormat, TimeZone, Utc};
    let datetime = Utc
        .timestamp_millis_opt(at_ms)
        .single()
        .ok_or_else(|| CandidateError::TimeOutOfRange {
            field: field.to_string(),
        })?;
    Ok(datetime.to_rfc3339_opts(SecondsFormat::Secs, true))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 构造一份最小定义：根任务 + 两个步骤，节点顺序故意打乱。
    fn sample_definition() -> Value {
        json!({
            "schema_version": 1,
            "root_id": "n0",
            "nodes": [
                { "node_id": "n2", "parent_node_id": "n0", "kind": "checklist", "text": "断电", "done": false, "order": 2 },
                { "node_id": "n0", "parent_node_id": null, "kind": "task", "title": "设备维护",
                  "branch_enabled": true,
                  "fields": {
                      "due_at": { "kind": "relative", "offset_seconds": 172800 },
                      "start_at": { "kind": "unset" },
                      "remind_at": { "kind": "absolute", "value": "2026-12-01T09:00:00+08:00" },
                      "priority": 2
                  } },
                { "node_id": "n1", "parent_node_id": "n0", "kind": "checklist", "text": "清洁", "order": 1 }
            ]
        })
    }

    fn template_list(revision: i64, definition: Value) -> Value {
        json!({
            "workspace_id": "ws-1",
            "templates": [
                { "id": "tpl-1", "name": "维护模板", "revision": revision, "definition": definition }
            ]
        })
    }

    #[test]
    fn expand_orders_parent_before_child() {
        let tree = expand_definition_with(&sample_definition(), 0, |node_id| {
            format!("local-{node_id}")
        })
        .expect("合法定义应能展开");
        let nodes = tree.candidates["nodes"]
            .as_array()
            .map(|nodes| nodes.to_vec())
            .unwrap_or_default();
        let order: Vec<&str> = nodes
            .iter()
            .filter_map(|node| node.get("node_id").and_then(Value::as_str))
            .collect();
        // 根必须最先出现；两个步骤同深度时保持书写顺序（n2 在前）。
        assert_eq!(order, vec!["n0", "n2", "n1"]);
        assert_eq!(nodes[0]["kind"], "task");
        assert_eq!(nodes[1]["kind"], "checklist");
        assert_eq!(tree.node_count, 3);
        assert_eq!(tree.candidates["root_id"], "n0");
    }

    #[test]
    fn relative_time_is_resolved_against_reference() {
        // 基准 = 2026-12-11T10:00:00+08:00（UTC 02:00:00），+172800 秒 = 两天后。
        let reference_ms = 1_796_954_400_000;
        let tree = expand_definition_with(&sample_definition(), reference_ms, |node_id| {
            format!("local-{node_id}")
        })
        .expect("相对时间应能换算");
        let due = &tree.candidates["nodes"][0]["fields"]["due_at"];
        assert_eq!(due["kind"], "absolute");
        assert_eq!(due["value"], "2026-12-13T02:00:00Z");
    }

    #[test]
    fn unset_time_is_dropped_and_absolute_is_kept() {
        let tree = expand_definition_with(&sample_definition(), 0, |node_id| {
            format!("local-{node_id}")
        })
        .expect("时间三种写法都应能处理");
        let fields = &tree.candidates["nodes"][0]["fields"];
        assert!(fields.get("start_at").is_none(), "unset 不应输出");
        assert_eq!(
            fields["remind_at"],
            json!({ "kind": "absolute", "value": "2026-12-01T09:00:00+08:00" })
        );
        // 非时间字段原样保留。
        assert_eq!(fields["priority"], 2);
    }

    #[test]
    fn id_map_covers_every_node_and_is_unique() {
        let tree = expand_definition_with(&sample_definition(), 0, |node_id| {
            format!("local-{node_id}")
        })
        .expect("ID 映射应覆盖全部节点");
        assert_eq!(tree.id_map.len(), 3);
        let unique: HashSet<&String> = tree.id_map.values().collect();
        assert_eq!(unique.len(), tree.id_map.len());
        for value in tree.id_map.values() {
            assert!(value.len() <= MAX_LOCAL_ID_LEN);
            assert!(!value.is_empty());
        }
        assert_eq!(tree.id_map.get("n0").map(String::as_str), Some("local-n0"));
    }

    #[test]
    fn uuid_ids_have_expected_prefix_and_are_unique() {
        let tree = expand_definition(&sample_definition(), 0).expect("uuid 本地 ID 应能生成");
        assert!(tree.id_map.values().all(|value| value.starts_with("cand-")));
        let unique: HashSet<&String> = tree.id_map.values().collect();
        assert_eq!(unique.len(), tree.id_map.len());
    }

    #[test]
    fn rejects_multiple_roots() {
        let definition = json!({
            "schema_version": 1,
            "nodes": [
                { "node_id": "n0", "parent_node_id": null, "kind": "task", "title": "A" },
                { "node_id": "n1", "parent_node_id": null, "kind": "task", "title": "B" }
            ]
        });
        let error = expand_definition(&definition, 0).expect_err("多根必须被拒绝");
        assert_eq!(error, CandidateError::MultipleRoots(2));
        assert_eq!(error.code(), "candidate_invalid");
    }

    #[test]
    fn rejects_cycle() {
        let definition = json!({
            "schema_version": 1,
            "nodes": [
                { "node_id": "n0", "parent_node_id": "n1", "kind": "task", "title": "A" },
                { "node_id": "n1", "parent_node_id": "n0", "kind": "task", "title": "B" }
            ]
        });
        let error = expand_definition(&definition, 0).expect_err("环必须被拒绝");
        assert!(matches!(error, CandidateError::Cycle(_)));
    }

    #[test]
    fn rejects_missing_parent() {
        let definition = json!({
            "schema_version": 1,
            "nodes": [
                { "node_id": "n0", "parent_node_id": null, "kind": "task", "title": "A" },
                { "node_id": "n1", "parent_node_id": "n9", "kind": "checklist", "text": "步骤" }
            ]
        });
        let error = expand_definition(&definition, 0).expect_err("父节点缺失必须被拒绝");
        assert_eq!(error, CandidateError::MissingParent("n9".to_string()));
    }

    #[test]
    fn rejects_too_many_nodes() {
        let mut nodes = vec![json!({ "node_id": "n0", "parent_node_id": null, "kind": "task", "title": "根" })];
        for index in 1..=MAX_NODES {
            nodes.push(json!({
                "node_id": format!("n{index}"),
                "parent_node_id": "n0",
                "kind": "checklist",
                "text": format!("步骤 {index}")
            }));
        }
        let definition = json!({ "schema_version": 1, "root_id": "n0", "nodes": nodes });
        let error = expand_definition(&definition, 0).expect_err("超过 200 节点必须被拒绝");
        assert_eq!(error, CandidateError::TooManyNodes(MAX_NODES + 1));
        assert_eq!(error.code(), "candidate_too_large");
    }

    #[test]
    fn rejects_too_deep() {
        let mut nodes = vec![json!({ "node_id": "n0", "parent_node_id": null, "kind": "task", "title": "根" })];
        for index in 1..=MAX_DEPTH {
            nodes.push(json!({
                "node_id": format!("n{index}"),
                "parent_node_id": format!("n{}", index - 1),
                "kind": if index % 2 == 0 { "task" } else { "checklist" },
                "title": format!("任务 {index}"),
                "text": format!("步骤 {index}")
            }));
        }
        let definition = json!({ "schema_version": 1, "root_id": "n0", "nodes": nodes });
        let error = expand_definition(&definition, 0).expect_err("深度超过 20 必须被拒绝");
        assert_eq!(error, CandidateError::TooDeep);
    }

    #[test]
    fn rejects_duplicate_local_ids() {
        let error = expand_definition_with(&sample_definition(), 0, |_node_id| "same-id".to_string())
            .expect_err("本地 ID 重复必须被拒绝");
        assert_eq!(error, CandidateError::DuplicateLocalId("same-id".to_string()));
    }

    #[test]
    fn rejects_unknown_time_kind() {
        let definition = json!({
            "schema_version": 1,
            "nodes": [
                { "node_id": "n0", "parent_node_id": null, "kind": "task", "title": "A",
                  "fields": { "due_at": { "kind": "soon" } } }
            ]
        });
        let error = expand_definition(&definition, 0).expect_err("未知时间写法必须被拒绝");
        assert_eq!(
            error,
            CandidateError::InvalidTime {
                field: "due_at".to_string()
            }
        );
    }

    #[test]
    fn inline_and_snapshot_sources_use_plan_definition() {
        let definition = sample_definition();
        for kind in ["inline", "snapshot"] {
            let source = definition_for_source(kind, None, Some(&definition), None)
                .expect("内联与快照来源都直接用计划定义");
            assert_eq!(source.source_kind, kind);
            assert_eq!(source.definition, definition);
            assert_eq!(source.revision, None);
        }
    }

    #[test]
    fn template_source_reads_template_definition_and_revision() {
        let definition = sample_definition();
        let templates = template_list(3, definition.clone());
        let source = definition_for_source("template", Some("tpl-1"), None, Some(&templates))
            .expect("模板来源应取模板定义");
        assert_eq!(source.source_kind, "template");
        assert_eq!(source.definition, definition);
        assert_eq!(source.revision, Some(3));
    }

    #[test]
    fn template_source_missing_is_identifiable() {
        let templates = template_list(1, sample_definition());
        let error = definition_for_source("template", Some("tpl-9"), None, Some(&templates))
            .expect_err("模板不存在必须报可识别错误");
        assert_eq!(error.code(), "candidate_source_missing");
        assert!(matches!(error, CandidateError::SourceMissing(_)));

        let error = definition_for_source("template", None, None, Some(&templates))
            .expect_err("模板来源缺少 source_id 必须报错");
        assert_eq!(error.code(), "candidate_source_missing");

        let error = definition_for_source("inline", None, None, None)
            .expect_err("内联来源缺少定义必须报错");
        assert_eq!(error.code(), "candidate_source_missing");
    }
}
