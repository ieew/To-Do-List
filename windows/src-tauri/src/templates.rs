//! 任务模板：模板列表与「从模板新建」实例化。
//!
//! 模板定义住在服务端 op 投影里，实例化也由服务端完成：服务端把整棵任务树
//! 作为一组 op 原子写入，客户端只负责调用、随后拉取一次把新树落到本地。
//! 因此这里不做 `with_db_tx`——真正的写入发生在服务端；命令层在拉取成功后
//! `emit_projection` 让界面刷新。
//!
//! 本模块不依赖 tauri，可在 `--no-default-features` 下随库编译与测试。

use crate::sync::client::{normalize_base, parse_error, ApiError};
use crate::sync::engine;
use crate::AppState;
use reqwest::Client;
use serde_json::{json, Map, Value};
use std::time::Duration;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(5);
const TOTAL_TIMEOUT: Duration = Duration::from_secs(20);

/// `/v1/templates` 里的一条模板（只保留界面需要的字段）。
#[derive(Clone, Debug, PartialEq)]
pub struct TemplateRow {
    pub id: String,
    pub name: String,
    pub revision: i64,
    pub definition: Value,
    /// 定义里的节点数：界面用它提示「这个模板会生成几项内容」。
    pub node_count: usize,
}

/// 「从模板新建」的输入。覆盖项只作用于这一次实例化，不写回模板。
#[derive(Clone, Debug, Default, PartialEq)]
pub struct InstantiateInput {
    pub workspace_id: String,
    pub template_id: String,
    pub list_id: String,
    /// 根任务标题；空表示沿用模板里的标题。
    pub title: Option<String>,
    pub notes: Option<String>,
    /// high / mid / low。
    pub priority: Option<String>,
    /// 本次不生成的节点（连同子树）。
    pub skip_node_ids: Vec<String>,
    /// 本次生成但关闭分支的节点。
    pub deactivate_node_ids: Vec<String>,
    pub activate_node_ids: Vec<String>,
    /// false 表示整棵树生成但全部关闭分支（先预览再启用）。
    pub activate: bool,
}

impl InstantiateInput {
    pub fn with_defaults(
        workspace_id: impl Into<String>,
        template_id: impl Into<String>,
        list_id: impl Into<String>,
    ) -> Self {
        Self {
            workspace_id: workspace_id.into(),
            template_id: template_id.into(),
            list_id: list_id.into(),
            title: None,
            notes: None,
            priority: None,
            skip_node_ids: Vec::new(),
            deactivate_node_ids: Vec::new(),
            activate_node_ids: Vec::new(),
            activate: true,
        }
    }
}

/// 模板接口错误码的中文说明；未知码返回 None，由调用方回落到服务端的 message。
pub fn error_hint(code: &str) -> Option<&'static str> {
    let hint = match code {
        "invalid_template" => "模板定义不合法（结构、字段或时间写法有误），请检查模板后再试",
        "template_not_found" => "模板不存在或已被删除，请刷新模板列表",
        "revision_conflict" => "模板已被其他设备修改，请重新加载模板后再实例化",
        "template_too_large" => "模板节点过多，一次实例化超出单次写入上限",
        "unknown_list" => "目标清单不存在或不属于当前工作区",
        "entity_workspace_mismatch" => "模板与目标清单不在同一工作区",
        "auth_required" => "请先在设置中登录云端账户",
        "forbidden" => "当前账号没有该操作的权限",
        "invalid_request" => "请求参数不合法",
        _ => return None,
    };
    Some(hint)
}

/// 错误码 → 中文说明；未知码回落到服务端 message 并附上 code 便于排查。
fn fail(error: ApiError) -> String {
    match error_hint(&error.code) {
        Some(hint) => format!("{hint}（{}）", error.code),
        None => format!("{}（{}）", error.message, error.code),
    }
}

/// 把 `/v1/templates` 的返回值拆成行；字段缺失或类型不对直接报格式错误，
/// 不让半截数据流进界面。
pub fn parse_templates(value: &Value) -> Result<Vec<TemplateRow>, String> {
    let rows = value
        .get("templates")
        .and_then(Value::as_array)
        .ok_or_else(|| "服务端返回格式不正确：缺少 templates 数组（invalid_response）".to_string())?;
    let mut parsed = Vec::with_capacity(rows.len());
    for row in rows {
        let id = row
            .get("id")
            .and_then(Value::as_str)
            .ok_or_else(|| "服务端返回的模板缺少 id（invalid_response）".to_string())?;
        let definition = row
            .get("definition")
            .ok_or_else(|| format!("模板 {id} 缺少 definition（invalid_response）"))?;
        let nodes = definition
            .get("nodes")
            .and_then(Value::as_array)
            .ok_or_else(|| format!("模板 {id} 的 definition 缺少 nodes（invalid_response）"))?;
        parsed.push(TemplateRow {
            id: id.to_string(),
            name: row
                .get("name")
                .and_then(Value::as_str)
                .unwrap_or("未命名模板")
                .to_string(),
            revision: row.get("revision").and_then(Value::as_i64).unwrap_or(1),
            definition: definition.clone(),
            node_count: nodes.len(),
        });
    }
    parsed.sort_by(|left, right| {
        right
            .revision
            .cmp(&left.revision)
            .then_with(|| left.id.cmp(&right.id))
    });
    Ok(parsed)
}

/// 构造 `overrides`：只带真正有值的项，空数组与空字符串一律省略。
/// 服务端对多余字段是 `extra="forbid"`，这里必须保持最小集合。
pub fn overrides_payload(
    title: Option<&str>,
    notes: Option<&str>,
    priority: Option<&str>,
    skip_node_ids: &[String],
    deactivate_node_ids: &[String],
    activate_node_ids: &[String],
) -> Result<Value, String> {
    let mut overrides = Map::new();
    if let Some(title) = title.map(str::trim).filter(|value| !value.is_empty()) {
        overrides.insert("title".into(), json!(title));
    }
    if let Some(notes) = notes {
        overrides.insert("notes".into(), json!(notes));
    }
    if let Some(priority) = priority.map(str::trim).filter(|value| !value.is_empty()) {
        if !matches!(priority, "high" | "mid" | "low") {
            return Err(format!("优先级只能是 high / mid / low（invalid_priority）：{priority}"));
        }
        overrides.insert("priority".into(), json!(priority));
    }
    let skip = clean_ids(skip_node_ids);
    if !skip.is_empty() {
        overrides.insert("skip_node_ids".into(), json!(skip));
    }
    let deactivate = clean_ids(deactivate_node_ids);
    if !deactivate.is_empty() {
        overrides.insert("deactivate_node_ids".into(), json!(deactivate));
    }
    let activate = clean_ids(activate_node_ids);
    if !activate.is_empty() {
        overrides.insert("activate_node_ids".into(), json!(activate));
    }
    Ok(Value::Object(overrides))
}

/// 去空、去重但保留用户勾选顺序：重复节点让服务端报错不如在这里收敛。
fn clean_ids(ids: &[String]) -> Vec<String> {
    let mut seen = Vec::with_capacity(ids.len());
    for id in ids {
        let id = id.trim();
        if id.is_empty() || seen.iter().any(|item: &String| item == id) {
            continue;
        }
        seen.push(id.to_string());
    }
    seen
}

/// `POST /v1/templates/{id}/instantiate` 的请求体。
pub fn instantiate_body(input: &InstantiateInput, command_id: &str) -> Result<Value, String> {
    if input.template_id.trim().is_empty() {
        return Err("缺少模板 ID（invalid_request）".to_string());
    }
    if input.list_id.trim().is_empty() {
        return Err("缺少目标清单（invalid_request）".to_string());
    }
    let overrides = overrides_payload(
        input.title.as_deref(),
        input.notes.as_deref(),
        input.priority.as_deref(),
        &input.skip_node_ids,
        &input.deactivate_node_ids,
        &input.activate_node_ids,
    )?;
    let mut body = json!({
        "workspace_id": input.workspace_id,
        "list_id": input.list_id,
        "command_id": command_id,
        "activate": input.activate,
    });
    if !overrides.as_object().map(|object| object.is_empty()).unwrap_or(true) {
        body["overrides"] = overrides;
    }
    Ok(body)
}

/// `POST /v1/templates/{id}/copy` 的请求体。
///
/// 名称只在用户显式给出时发送；省略时服务端用「原名（副本）」作默认名。
/// 复制只带走模板定义与名称，**不**带走引用它的重演计划——计划各自绑定
/// `source_id`，服务端保证副本名下没有任何计划，避免一次复制凭空多出定时任务。
pub fn copy_body(
    workspace_id: &str,
    name: Option<&str>,
    command_id: &str,
) -> Result<Value, String> {
    if workspace_id.trim().is_empty() {
        return Err("缺少工作区 ID（invalid_request）".to_string());
    }
    if command_id.trim().is_empty() {
        return Err("缺少命令 ID（invalid_request）".to_string());
    }
    let mut body = json!({
        "workspace_id": workspace_id,
        "command_id": command_id,
    });
    if let Some(name) = name.map(str::trim).filter(|value| !value.is_empty()) {
        // 服务端上限 60 个字符：先本地拦住，免得把 422 翻成一句含糊的错误。
        if name.chars().count() > 60 {
            return Err(format!(
                "模板名称最长 60 个字符（invalid_request）：{name}"
            ));
        }
        body["name"] = json!(name);
    }
    Ok(body)
}

/// 只读模板 API 客户端；复用同步客户端的地址规范化与错误解析。
pub struct TemplateApi {
    base_url: String,
    http: Client,
}

impl TemplateApi {
    pub fn new(server_url: &str) -> Result<Self, ApiError> {
        let http = Client::builder()
            .connect_timeout(CONNECT_TIMEOUT)
            .timeout(TOTAL_TIMEOUT)
            .build()
            .map_err(ApiError::network)?;
        Ok(Self {
            base_url: normalize_base(server_url),
            http,
        })
    }

    fn url(&self, path: &str) -> String {
        format!("{}/v1{path}", self.base_url)
    }

    async fn send<T: serde::de::DeserializeOwned>(
        &self,
        request: reqwest::RequestBuilder,
    ) -> Result<T, ApiError> {
        let response = request.send().await.map_err(ApiError::network)?;
        let status = response.status().as_u16();
        let text = response.text().await.map_err(ApiError::network)?;
        if !(200..300).contains(&status) {
            return Err(parse_error(status, &text));
        }
        serde_json::from_str::<T>(&text).map_err(|error| ApiError {
            status,
            code: "invalid_response".into(),
            message: format!("服务端返回格式不正确：{error}"),
            retryable: false,
            server_hlc: None,
            network: false,
        })
    }

    pub async fn list_templates(
        &self,
        access_token: &str,
        workspace_id: &str,
    ) -> Result<Value, ApiError> {
        self.send(
            self.http
                .get(self.url("/templates"))
                .bearer_auth(access_token)
                .query(&[("workspace_id", workspace_id)]),
        )
        .await
    }

    async fn save(&self, access_token: &str, body: &Value) -> Result<Value, ApiError> {
        self.send(
            self.http
                .post(self.url("/templates"))
                .bearer_auth(access_token)
                .json(body),
        )
        .await
    }

    pub async fn instantiate(
        &self,
        access_token: &str,
        template_id: &str,
        body: &Value,
    ) -> Result<Value, ApiError> {
        self.send(
            self.http
                .post(self.url(&format!("/templates/{template_id}/instantiate")))
                .bearer_auth(access_token)
                .json(body),
        )
        .await
    }

    pub async fn copy(
        &self,
        access_token: &str,
        template_id: &str,
        body: &Value,
    ) -> Result<Value, ApiError> {
        self.send(
            self.http
                .post(self.url(&format!("/templates/{template_id}/copy")))
                .bearer_auth(access_token)
                .json(body),
        )
        .await
    }
}

/// 取登录态；未登录给出可直接展示的中文提示。
async fn session(state: &AppState) -> Result<(TemplateApi, String), String> {
    let Some((_api, session)) = engine::authorized_session(state).await.map_err(fail)? else {
        return Err("请先在设置中登录云端账户（auth_required）".to_string());
    };
    let api = TemplateApi::new(&session.account.server_url).map_err(fail)?;
    Ok((api, session.tokens.access_token))
}

/// 列出工作区模板（界面按修订号倒序展示）。
pub async fn list(state: &AppState, workspace_id: &str) -> Result<Vec<TemplateRow>, String> {
    let (api, token) = session(state).await?;
    let value = api
        .list_templates(&token, workspace_id)
        .await
        .map_err(fail)?;
    parse_templates(&value)
}

pub async fn save(state: &AppState, body: &Value) -> Result<Value, String> {
    let (api, token) = session(state).await?;
    api.save(&token, body).await.map_err(fail)
}

/// 复制一份模板（定义 + 名称，不含引用它的重演计划）。
///
/// 模板不落本地投影，界面每次从服务端读列表，所以这里不需要 pull；
/// 调用方拿到新 `templateId` 后重新 `list` 一次并选中它即可。
/// 同一 `command_id` 的重复复制返回同一个副本（`created=false`）。
pub async fn copy(
    state: &AppState,
    workspace_id: &str,
    template_id: &str,
    name: Option<&str>,
) -> Result<Value, String> {
    if template_id.trim().is_empty() {
        return Err("缺少模板 ID（invalid_request）".to_string());
    }
    let command_id = format!("template-copy:{}", uuid::Uuid::new_v4());
    let body = copy_body(workspace_id, name, &command_id)?;
    let (api, token) = session(state).await?;
    let result = api
        .copy(&token, template_id, &body)
        .await
        .map_err(fail)?;
    Ok(json!({
        "templateId": result.get("template_id").cloned().unwrap_or(Value::Null),
        "sourceTemplateId": result.get("source_template_id").cloned().unwrap_or(Value::Null),
        "created": result.get("created").and_then(Value::as_bool).unwrap_or(false),
        "revision": result.get("revision").and_then(Value::as_i64).unwrap_or(1),
        "commandId": command_id,
    }))
}

/// 用模板实例化一棵任务树，然后拉取一次把它落到本地，返回主任务 ID。
pub async fn instantiate(state: &AppState, input: &InstantiateInput) -> Result<Value, String> {
    let command_id = format!("template:{}", uuid::Uuid::new_v4());
    let body = instantiate_body(input, &command_id)?;
    let (api, token) = session(state).await?;
    let result = api
        .instantiate(&token, &input.template_id, &body)
        .await
        .map_err(fail)?;
    // 服务端已经原子写完整棵树：这里拉一次让本地 op 与投影与之一致。
    // 拉取失败时如实报错——树已经在服务端，重试同步即可，不会重复生成
    //（同一 command_id 的重复实例化返回同一棵树）。
    let outcome = engine::pull_initial(state).await.map_err(fail)?;
    Ok(json!({
        "rootTaskId": result.get("root_task_id").cloned().unwrap_or(Value::Null),
        "created": result.get("created").and_then(Value::as_bool).unwrap_or(false),
        "taskCount": result.get("task_count").and_then(Value::as_i64).unwrap_or(0),
        "templateRevision": result.get("template_revision").and_then(Value::as_i64),
        "commandId": command_id,
        "pulled": outcome.pulled,
        "changed": outcome.changed,
    }))
}

#[cfg(test)]
mod tests {
    //! 模板模块的纯函数测试：解析、覆盖项与请求体，全部不联网。

    use super::*;

    fn template_value() -> Value {
        json!({
            "workspace_id": "ws-1",
            "templates": [
                {
                    "id": "tpl-old",
                    "name": "旧模板",
                    "revision": 2,
                    "definition": {
                        "schema_version": 1,
                        "root_id": "n1",
                        "nodes": [
                            {"node_id": "n1", "parent_node_id": null, "kind": "task", "title": "根"},
                            {"node_id": "n2", "parent_node_id": "n1", "kind": "checklist", "text": "步骤"}
                        ]
                    }
                },
                {
                    "id": "tpl-new",
                    "name": "新模板",
                    "revision": 7,
                    "definition": {
                        "schema_version": 1,
                        "nodes": [
                            {"node_id": "a", "parent_node_id": null, "kind": "task", "title": "发布"}
                        ]
                    }
                }
            ]
        })
    }

    #[test]
    fn parse_templates_sorts_by_revision_and_counts_nodes() {
        let rows = parse_templates(&template_value()).expect("解析失败");
        assert_eq!(
            rows.iter().map(|row| row.id.as_str()).collect::<Vec<_>>(),
            vec!["tpl-new", "tpl-old"],
            "修订号大的模板排在前面"
        );
        assert_eq!(rows[0].node_count, 1);
        assert_eq!(rows[1].node_count, 2);
        assert_eq!(rows[1].name, "旧模板");
        assert_eq!(rows[1].revision, 2);
    }

    #[test]
    fn parse_templates_rejects_malformed_payload() {
        let error = parse_templates(&json!({"workspace_id": "ws-1"})).expect_err("缺少 templates 必须报错");
        assert!(error.contains("invalid_response"), "{error}");

        let missing_nodes = json!({
            "templates": [{"id": "tpl", "name": "模板", "revision": 1, "definition": {"root_id": "n1"}}]
        });
        let error = parse_templates(&missing_nodes).expect_err("缺少 nodes 必须报错");
        assert!(error.contains("tpl"), "{error}");
    }

    #[test]
    fn overrides_only_carry_effective_values() {
        let empty = overrides_payload(None, None, None, &[], &[], &[]).expect("构造失败");
        assert_eq!(empty, json!({}), "没有覆盖项时必须是空对象");

        let skip = vec!["  n2  ".to_string(), "n2".to_string(), String::new()];
        let filled = overrides_payload(Some("  重命名  "), Some(""), Some("high"), &skip, &[], &[])
            .expect("构造失败");
        assert_eq!(
            filled,
            json!({"title": "重命名", "notes": "", "priority": "high", "skip_node_ids": ["n2"]}),
            "标题去空白、节点去重、空串节点被丢弃"
        );
    }

    #[test]
    fn overrides_reject_unknown_priority() {
        let error = overrides_payload(None, None, Some("urgent"), &[], &[], &[]).expect_err("非法优先级必须报错");
        assert!(error.contains("invalid_priority"), "{error}");
    }

    #[test]
    fn instantiate_body_omits_empty_overrides() {
        let body = instantiate_body(
            &InstantiateInput::with_defaults("ws-1", "tpl-1", "list-1"),
            "cmd-1",
        )
        .expect("构造失败");
        assert_eq!(
            body,
            json!({
                "workspace_id": "ws-1",
                "list_id": "list-1",
                "command_id": "cmd-1",
                "activate": true
            }),
            "没有覆盖项时不发 overrides 字段"
        );

        let mut input = InstantiateInput::with_defaults("ws-1", "tpl-1", "list-1");
        input.title = Some("今天的发布".into());
        input.priority = Some("low".into());
        input.deactivate_node_ids = vec!["n2".into()];
        input.activate = false;
        let body = instantiate_body(&input, "cmd-2").expect("构造失败");
        assert_eq!(body["activate"], json!(false));
        assert_eq!(
            body["overrides"],
            json!({"title": "今天的发布", "priority": "low", "deactivate_node_ids": ["n2"]})
        );
    }

    #[test]
    fn instantiate_body_requires_template_and_list() {
        let mut input = InstantiateInput::with_defaults("ws-1", "", "list-1");
        let error = instantiate_body(&input, "cmd").expect_err("缺模板必须报错");
        assert!(error.contains("invalid_request"), "{error}");

        input.template_id = "tpl-1".into();
        input.list_id = "  ".into();
        let error = instantiate_body(&input, "cmd").expect_err("缺清单必须报错");
        assert!(error.contains("invalid_request"), "{error}");
    }

    #[test]
    fn error_hints_cover_template_codes() {
        for code in ["invalid_template", "template_not_found", "revision_conflict"] {
            let hint = error_hint(code).unwrap_or_else(|| panic!("{code} 缺少中文说明"));
            assert!(!hint.is_empty());
        }
        assert!(error_hint("template_not_found").unwrap().contains("模板不存在"));
        assert!(error_hint("revision_conflict").unwrap().contains("模板已被其他设备修改"));
        assert_eq!(error_hint("plan_not_found"), None, "未知码回落服务端 message");
    }

    #[test]
    fn copy_body_omits_name_when_unset() {
        let body = copy_body("ws-1", None, "cmd-1").expect("构造失败");
        assert_eq!(
            body,
            json!({"workspace_id": "ws-1", "command_id": "cmd-1"}),
            "没有名称时不发 name 字段，由服务端生成「原名（副本）」"
        );

        let blank = copy_body("ws-1", Some("   "), "cmd-1").expect("构造失败");
        assert_eq!(blank, body, "空白名称与省略等价");
    }

    #[test]
    fn copy_body_trims_explicit_name() {
        let body = copy_body("ws-1", Some("  发布流程副本  "), "cmd-2").expect("构造失败");
        assert_eq!(body["name"], json!("发布流程副本"));
        assert_eq!(body["workspace_id"], json!("ws-1"));
        assert_eq!(body["command_id"], json!("cmd-2"));
    }

    #[test]
    fn copy_body_requires_workspace_and_command() {
        let error = copy_body("  ", None, "cmd").expect_err("缺工作区必须报错");
        assert!(error.contains("invalid_request"), "{error}");

        let error = copy_body("ws-1", None, "").expect_err("缺命令 ID 必须报错");
        assert!(error.contains("invalid_request"), "{error}");
    }

    #[test]
    fn copy_body_rejects_overlong_name() {
        let name = "模".repeat(61);
        let error = copy_body("ws-1", Some(&name), "cmd").expect_err("超长名称必须本地拦住");
        assert!(error.contains("invalid_request"), "{error}");
        assert!(error.contains("60"), "{error}");

        let ok = "模".repeat(60);
        assert!(copy_body("ws-1", Some(&ok), "cmd").is_ok(), "正好 60 个字符必须放行");
    }
}
