//! 设备身份与重演计划的 HTTP 客户端（`/v1/devices/*`、`/v1/recurrence/*`）。
//!
//! 只依赖 reqwest，复用同步客户端的错误解析与地址规范化，不接触 SQLite 与 UI。
//! 计划与轮次都以服务端 HTTP 为准（不是 op 投影），因此这里返回原始 JSON 值，
//! 由命令层透传给前端。

use crate::sync::client::{normalize_base, parse_error, ApiError};
use super::candidates::DeviceRunCandidate;
use reqwest::{Client, RequestBuilder};
use serde::Deserialize;
use serde_json::{json, Map, Value};
use std::time::Duration;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(5);
const TOTAL_TIMEOUT: Duration = Duration::from_secs(20);

/// `POST /v1/devices/challenge` 的响应：一次性 nonce 与绝对过期时刻（毫秒）。
#[derive(Clone, Debug, Deserialize)]
pub struct ChallengeResponse {
    pub nonce: String,
    pub expires_at_ms: i64,
}

/// `POST /v1/devices/prove` 的响应：短期持有证明。
#[derive(Clone, Debug, Deserialize)]
pub struct ProofResponse {
    pub proof_token: String,
    pub expires_at_ms: i64,
}

#[derive(Clone, Debug)]
pub struct RecurrenceApi {
    base_url: String,
    http: Client,
}

impl RecurrenceApi {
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
        request: RequestBuilder,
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

    /* ---------- 设备身份 ---------- */

    /// 登记（或轮换）本机公钥。设备必须已通过 `/v1/dsh/devices/register` 归属当前账号。
    pub async fn register_key(
        &self,
        access_token: &str,
        device_id: &str,
        public_key: &str,
    ) -> Result<Value, ApiError> {
        self.send(
            self.http
                .post(self.url("/devices/key"))
                .bearer_auth(access_token)
                .json(&json!({ "device_id": device_id, "public_key": public_key })),
        )
        .await
    }

    pub async fn challenge(
        &self,
        access_token: &str,
        device_id: &str,
    ) -> Result<ChallengeResponse, ApiError> {
        self.send(
            self.http
                .post(self.url("/devices/challenge"))
                .bearer_auth(access_token)
                .json(&json!({ "device_id": device_id })),
        )
        .await
    }

    pub async fn prove(
        &self,
        access_token: &str,
        device_id: &str,
        nonce: &str,
        signature: &str,
    ) -> Result<ProofResponse, ApiError> {
        self.send(
            self.http
                .post(self.url("/devices/prove"))
                .bearer_auth(access_token)
                .json(&json!({
                    "device_id": device_id,
                    "nonce": nonce,
                    "signature": signature,
                })),
        )
        .await
    }

    /// 复用既有 dsh 设备注册：设备必须先归属当前账号，`/v1/devices/key` 才接受公钥。
    pub async fn register_dsh_device(
        &self,
        access_token: &str,
        name: &str,
        platform: &str,
        device_id: Option<&str>,
    ) -> Result<Value, ApiError> {
        let mut body = json!({ "name": name, "platform": platform });
        if let Some(device_id) = device_id {
            body["device_id"] = Value::String(device_id.to_string());
        }
        self.send(
            self.http
                .post(self.url("/dsh/devices/register"))
                .bearer_auth(access_token)
                .json(&body),
        )
        .await
    }

    /* ---------- 重演计划 ---------- */

    pub async fn list_plans(
        &self,
        access_token: &str,
        workspace_id: &str,
    ) -> Result<Value, ApiError> {
        self.send(
            self.http
                .get(self.url("/recurrence/plans"))
                .bearer_auth(access_token)
                .query(&[("workspace_id", workspace_id)]),
        )
        .await
    }

    pub async fn preview_schedule(&self, access_token: &str, body: &Value) -> Result<Value, ApiError> {
        self.send(
            self.http
                .post(self.url("/recurrence/schedule-preview"))
                .bearer_auth(access_token)
                .json(body),
        )
        .await
    }

    pub async fn save_plan(
        &self,
        access_token: &str,
        plan_id: Option<&str>,
        body: &Value,
    ) -> Result<Value, ApiError> {
        let request = match plan_id {
            Some(id) => self.http.patch(self.url(&format!("/recurrence/plans/{id}"))),
            None => self.http.post(self.url("/recurrence/plans")),
        };
        self.send(request.bearer_auth(access_token).json(body)).await
    }

    pub async fn list_runs(
        &self,
        access_token: &str,
        workspace_id: &str,
        plan_id: &str,
    ) -> Result<Value, ApiError> {
        self.send(
            self.http
                .get(self.url(&format!("/recurrence/plans/{plan_id}/runs")))
                .bearer_auth(access_token)
                .query(&[("workspace_id", workspace_id)]),
        )
        .await
    }

    /// 列出工作区模板。本地展开候选要用模板的 `definition` 与当前 `revision`，
    /// 服务端据此校验 `candidate_revision` 是否过期。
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

    /// 暂停 / 恢复。恢复只向前调度，本身不生成任务。
    pub async fn set_status(
        &self,
        access_token: &str,
        workspace_id: &str,
        plan_id: &str,
        action: &str,
    ) -> Result<Value, ApiError> {
        self.send(
            self.http
                .post(self.url(&format!("/recurrence/plans/{plan_id}/status")))
                .bearer_auth(access_token)
                .json(&json!({ "workspace_id": workspace_id, "action": action })),
        )
        .await
    }

    /// 在历史累计量上追加额度；`resume` 同时把耗尽（exhausted）的计划恢复为 active。
    pub async fn add_quota(
        &self,
        access_token: &str,
        workspace_id: &str,
        plan_id: &str,
        extra: i64,
        resume: bool,
    ) -> Result<Value, ApiError> {
        self.send(
            self.http
                .post(self.url(&format!("/recurrence/plans/{plan_id}/quota")))
                .bearer_auth(access_token)
                .json(&json!({
                    "workspace_id": workspace_id,
                    "extra": extra,
                    "resume": resume,
                })),
        )
        .await
    }

    /// 执行方交接：只有 `confirm` 才真正切换执行方并把 `executor_epoch` 加一。
    pub async fn set_executor(
        &self,
        access_token: &str,
        workspace_id: &str,
        plan_id: &str,
        action: &str,
        executor_kind: &str,
        executor_id: Option<&str>,
    ) -> Result<Value, ApiError> {
        self.send(
            self.http
                .post(self.url(&format!("/recurrence/plans/{plan_id}/executor")))
                .bearer_auth(access_token)
                .json(&json!({
                    "workspace_id": workspace_id,
                    "action": action,
                    "executor_kind": executor_kind,
                    "executor_id": executor_id,
                })),
        )
        .await
    }

    /// 手动触发一轮；`request_id` 幂等，重复提交返回原轮次。
    pub async fn request_run(
        &self,
        access_token: &str,
        workspace_id: &str,
        plan_id: &str,
        request_id: &str,
    ) -> Result<Value, ApiError> {
        self.send(
            self.http
                .post(self.url(&format!("/recurrence/plans/{plan_id}/run")))
                .bearer_auth(access_token)
                .json(&json!({ "workspace_id": workspace_id, "request_id": request_id })),
        )
        .await
    }

    /// 列出计划的手动请求：默认只列待处理的，`include_handled` 时连已处理/已取消一起返回。
    ///
    /// 设备执行的计划由非执行方设备发起时只会排队，界面靠这个接口更新等待态。
    pub async fn list_requests(
        &self,
        access_token: &str,
        workspace_id: &str,
        plan_id: &str,
        include_handled: bool,
    ) -> Result<Value, ApiError> {
        let handled = if include_handled { "true" } else { "false" };
        self.send(
            self.http
                .get(self.url(&format!("/recurrence/plans/{plan_id}/requests")))
                .bearer_auth(access_token)
                .query(&[("workspace_id", workspace_id), ("include_handled", handled)]),
        )
        .await
    }

    /// 取消一个仍在等待的手动请求；已被处理时服务端返回 `cancelled=false`。
    pub async fn cancel_request(
        &self,
        access_token: &str,
        workspace_id: &str,
        plan_id: &str,
        request_id: &str,
    ) -> Result<Value, ApiError> {
        self.send(
            self.http
                .delete(self.url(&format!(
                    "/recurrence/plans/{plan_id}/requests/{request_id}"
                )))
                .bearer_auth(access_token)
                .query(&[("workspace_id", workspace_id)]),
        )
        .await
    }

    pub async fn delete_plan(
        &self,
        access_token: &str,
        workspace_id: &str,
        plan_id: &str,
    ) -> Result<Value, ApiError> {
        self.send(
            self.http
                .delete(self.url(&format!("/recurrence/plans/{plan_id}")))
                .bearer_auth(access_token)
                .query(&[("workspace_id", workspace_id)]),
        )
        .await
    }

    /// 设备提交一轮：必须带 `X-Device-Proof`（10 分钟短期证明），同一 `trigger_key` 幂等。
    ///
    /// `candidate` 非空表示本轮任务树已在本机展开：服务端会复核结构与来源修订，
    /// 并采纳 `id_map` 里的本地 ID，不再由服务端按来源展开。
    pub async fn submit_device_run(
        &self,
        access_token: &str,
        proof_token: &str,
        workspace_id: &str,
        plan_id: &str,
        trigger_kind: &str,
        trigger_key: &str,
        candidate: Option<&DeviceRunCandidate>,
    ) -> Result<Value, ApiError> {
        let mut body = json!({
            "workspace_id": workspace_id,
            "trigger_kind": trigger_kind,
            "trigger_key": trigger_key,
        });
        if let Some(candidate) = candidate {
            let mut id_map = Map::new();
            for (node_id, local_id) in &candidate.id_map {
                id_map.insert(node_id.clone(), Value::String(local_id.clone()));
            }
            body["candidates"] = candidate.candidates.clone();
            body["id_map"] = Value::Object(id_map);
            if let Some(revision) = candidate.candidate_revision {
                body["candidate_revision"] = json!(revision);
            }
        }
        self.send(
            self.http
                .post(self.url(&format!("/recurrence/plans/{plan_id}/runs")))
                .bearer_auth(access_token)
                .header("X-Device-Proof", proof_token)
                .json(&body),
        )
        .await
    }
}
