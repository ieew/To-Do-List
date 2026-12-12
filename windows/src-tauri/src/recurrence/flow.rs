//! 重演计划的业务流程：设备注册编排、持有证明获取、计划命令透传。
//!
//! 刻意不依赖 tauri：Tauri 命令层只做参数转发，这里的逻辑可以在
//! `--no-default-features` 下随库一起编译与测试，避免桌面端构建环境才能暴露错误。

use super::api::RecurrenceApi;
use super::candidates::{self, CandidateTree, DeviceRunCandidate};
use super::device_key::{self, DeviceKey};
use super::{error_hint, manual_trigger_key, scheduler};
use crate::logging;
use crate::sync::client::ApiError;
use crate::sync::engine;
use crate::storage;
use crate::AppState;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

/// dsh 设备注册元数据（与 `dsh::worker` 共用同一个 meta 键，保证设备身份一致）。
#[derive(Clone, Debug, Serialize, Deserialize)]
struct DeviceMeta {
    server_url: String,
    user_id: String,
    device_id: String,
}

const META_KEY: &str = "dsh_device";

/// 一次服务端调用的上下文：登录态 + 本机设备标识。
struct SessionDevice {
    api: RecurrenceApi,
    access_token: String,
    server_url: String,
    user_id: String,
    device_id: String,
}

/// 错误码 → 中文说明；未知码回落到服务端 message，并附上 code 便于排查。
fn fail(error: ApiError) -> String {
    match error_hint(&error.code) {
        Some(hint) => format!("{hint}（{}）", error.code),
        None => format!("{}（{}）", error.message, error.code),
    }
}

fn key_fail(error: device_key::DeviceKeyError) -> String {
    format!("{}（{}）", error, error.code())
}

fn read_device_meta(state: &AppState) -> Option<DeviceMeta> {
    let conn = state.db.lock().ok()?;
    storage::meta_get(&conn, META_KEY).and_then(|raw| serde_json::from_str(&raw).ok())
}

fn save_device_meta(state: &AppState, meta: &DeviceMeta) {
    if let Ok(conn) = state.db.lock() {
        if let Ok(raw) = serde_json::to_string(meta) {
            let _ = storage::meta_set(&conn, META_KEY, &raw);
        }
    }
}

/// 已登录时返回（服务端地址, 账号 ID, access token）。
fn session_identity(state: &AppState) -> Option<(String, String, String)> {
    let conn = state.db.lock().ok()?;
    let session = crate::sync::session::load_session(&conn).ok()??;
    Some((
        session.account.server_url,
        session.account.user_id,
        session.tokens.access_token,
    ))
}

/// 取登录态并确保本机已在服务端注册为 dsh 设备（`/v1/devices/key` 要求设备归属当前账号）。
/// 设备标识沿用 `dsh_device` 元数据：同一台机器在推送通道与设备执行里是同一身份。
async fn session_device(state: &AppState) -> Result<SessionDevice, String> {
    let Some((_api, session)) = engine::authorized_session(state).await.map_err(fail)? else {
        return Err("请先在设置中登录云端账户（auth_required）".to_string());
    };
    let api = RecurrenceApi::new(&session.account.server_url).map_err(fail)?;
    let server_url = session.account.server_url.clone();
    let user_id = session.account.user_id.clone();

    let existing = read_device_meta(state).filter(|meta| {
        meta.server_url == server_url && meta.user_id == user_id && !meta.device_id.is_empty()
    });
    let device_id = match existing {
        Some(meta) => meta.device_id,
        None => {
            let name = std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Windows".to_string());
            let value = api
                .register_dsh_device(&session.tokens.access_token, &name, "windows", None)
                .await
                .map_err(fail)?;
            let device_id = value
                .get("device_id")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            if device_id.is_empty() {
                return Err("服务端未返回设备标识（invalid_response）".to_string());
            }
            save_device_meta(
                state,
                &DeviceMeta {
                    server_url: server_url.clone(),
                    user_id: user_id.clone(),
                    device_id: device_id.clone(),
                },
            );
            device_id
        }
    };

    Ok(SessionDevice {
        api,
        access_token: session.tokens.access_token,
        server_url,
        user_id,
        device_id,
    })
}

/// 确保本机有可用密钥，并在需要时把公钥登记到服务端。
async fn ensure_key(
    state: &AppState,
    force_register: bool,
) -> Result<(SessionDevice, DeviceKey), String> {
    let ctx = session_device(state).await?;
    let data_dir = state.data_dir.clone();
    let loaded = device_key::load(&data_dir).map_err(key_fail)?;

    let (key, mut file) = match loaded {
        Some((key, file)) if key.device_id() == ctx.device_id => (key, file),
        _ => {
            // 首次运行或设备身份变了（换账号、服务端换发了 device_id）：
            // 重新生成密钥对，并作废旧身份下的持有证明。
            state.recurrence.clear();
            let key = DeviceKey::generate(&ctx.device_id).map_err(key_fail)?;
            let file = key.to_file(None, None);
            device_key::save(&data_dir, &file).map_err(key_fail)?;
            (key, file)
        }
    };

    let registered = file.server_url.as_deref() == Some(ctx.server_url.as_str())
        && file.user_id.as_deref() == Some(ctx.user_id.as_str())
        && file.public_key.eq_ignore_ascii_case(key.public_key_hex());
    if force_register || !registered {
        ctx.api
            .register_key(&ctx.access_token, &ctx.device_id, key.public_key_hex())
            .await
            .map_err(fail)?;
        file = key.to_file(Some(&ctx.server_url), Some(&ctx.user_id));
        device_key::save(&data_dir, &file).map_err(key_fail)?;
    }
    Ok((ctx, key))
}

/// 取持有证明：优先用内存缓存，过期或强制刷新时走 challenge → 本地签名 → prove。
async fn proof_token(
    state: &AppState,
    ctx: &SessionDevice,
    key: &DeviceKey,
    force: bool,
) -> Result<String, String> {
    ensure_proof(
        state,
        &ctx.api,
        &ctx.access_token,
        &ctx.device_id,
        key,
        force,
    )
    .await
    .map_err(fail)
}

/// 取持有证明的底层实现。保留 `ApiError`，让调度器能按错误码区分「换证明重试」与「跳过本轮」。
async fn ensure_proof(
    state: &AppState,
    api: &RecurrenceApi,
    access_token: &str,
    device_id: &str,
    key: &DeviceKey,
    force: bool,
) -> Result<String, ApiError> {
    let now = storage::now_ms();
    if !force {
        if let Some(token) = state.recurrence.cached_proof(device_id, now) {
            return Ok(token);
        }
    }
    let challenge = api.challenge(access_token, device_id).await?;
    let signature = key.sign_hex(&format!("{device_id}:{}", challenge.nonce));
    let proof = api
        .prove(access_token, device_id, &challenge.nonce, &signature)
        .await?;
    state
        .recurrence
        .store_proof(device_id, &proof.proof_token, proof.expires_at_ms);
    Ok(proof.proof_token)
}

/// 本机设备身份与密钥状态；不联网，未登录也能读。
pub fn device_info(state: &AppState) -> Result<Value, String> {
    let identity = session_identity(state);
    let local_device_id = read_device_meta(state)
        .map(|meta| meta.device_id)
        .or_else(|| {
            let conn = state.db.lock().ok()?;
            storage::device_id(&conn).ok()
        });
    let key_file = device_key::load(&state.data_dir).map_err(key_fail)?;
    let (public_key, registered, key_device_id) = match key_file {
        Some((key, file)) => {
            let registered = match &identity {
                Some((server_url, user_id, _)) => {
                    file.server_url.as_deref() == Some(server_url.as_str())
                        && file.user_id.as_deref() == Some(user_id.as_str())
                }
                None => false,
            };
            (
                Some(key.public_key_hex().to_string()),
                registered,
                Some(key.device_id().to_string()),
            )
        }
        None => (None, false, None),
    };
    let now = storage::now_ms();
    let proof_expires_at_ms = local_device_id
        .as_deref()
        .and_then(|device_id| state.recurrence.cached_proof_expiry(device_id, now));
    // 序列化失败时回落 null：界面显示「未运行」，不影响设备信息展示。
    let scheduler_status =
        serde_json::to_value(state.recurrence.scheduler_status()).unwrap_or(Value::Null);
    Ok(json!({
        "signedIn": identity.is_some(),
        "deviceId": local_device_id,
        "keyDeviceId": key_device_id,
        "publicKey": public_key,
        "registered": registered,
        "proofExpiresAtMs": proof_expires_at_ms,
        "scheduler": scheduler_status,
    }))
}

pub async fn ensure_device(state: &AppState, force_register: bool) -> Result<Value, String> {
    let (ctx, key) = ensure_key(state, force_register).await?;
    Ok(json!({
        "deviceId": ctx.device_id,
        "publicKey": key.public_key_hex(),
        "serverUrl": ctx.server_url,
        "registered": true,
    }))
}

pub async fn prove_device(state: &AppState, force: bool) -> Result<Value, String> {
    let (ctx, key) = ensure_key(state, false).await?;
    let now = storage::now_ms();
    let cached = !force && state.recurrence.cached_proof(&ctx.device_id, now).is_some();
    let _token = proof_token(state, &ctx, &key, force).await?;
    let expires_at_ms = state
        .recurrence
        .cached_proof_expiry(&ctx.device_id, now)
        .or(Some(now));
    Ok(json!({
        "deviceId": ctx.device_id,
        "expiresAtMs": expires_at_ms,
        "cached": cached,
    }))
}

pub async fn plan_list(state: &AppState, workspace_id: &str) -> Result<Value, String> {
    let (ctx, _key) = ensure_key(state, false).await?;
    ctx.api
        .list_plans(&ctx.access_token, workspace_id)
        .await
        .map_err(fail)
}

pub async fn schedule_preview(state: &AppState, body: Value) -> Result<Value, String> {
    let Some((_client, session)) = engine::authorized_session(state).await.map_err(fail)? else {
        return Err("请先登录云端账户（auth_required）".to_owned());
    };
    let api = RecurrenceApi::new(&session.account.server_url).map_err(fail)?;
    api.preview_schedule(&session.tokens.access_token, &body)
        .await
        .map_err(fail)
}

pub async fn plan_save(
    state: &AppState,
    plan_id: Option<&str>,
    body: Value,
) -> Result<Value, String> {
    let Some((_client, session)) = engine::authorized_session(state).await.map_err(fail)? else {
        return Err("请先登录云端账户（auth_required）".to_owned());
    };
    let api = RecurrenceApi::new(&session.account.server_url).map_err(fail)?;
    api.save_plan(&session.tokens.access_token, plan_id, &body)
        .await
        .map_err(fail)
}

pub async fn plan_runs(
    state: &AppState,
    workspace_id: &str,
    plan_id: &str,
) -> Result<Value, String> {
    let (ctx, _key) = ensure_key(state, false).await?;
    ctx.api
        .list_runs(&ctx.access_token, workspace_id, plan_id)
        .await
        .map_err(fail)
}

pub async fn plan_status(
    state: &AppState,
    workspace_id: &str,
    plan_id: &str,
    action: &str,
) -> Result<Value, String> {
    if !matches!(action, "pause" | "resume") {
        return Err("非法动作，只支持 pause / resume（invalid_action）".to_string());
    }
    let (ctx, _key) = ensure_key(state, false).await?;
    ctx.api
        .set_status(&ctx.access_token, workspace_id, plan_id, action)
        .await
        .map_err(fail)
}

pub async fn plan_quota(
    state: &AppState,
    workspace_id: &str,
    plan_id: &str,
    extra: i64,
    resume: bool,
) -> Result<Value, String> {
    if !(1..=10_000).contains(&extra) {
        return Err("追加次数需在 1–10000 之间（invalid_quota）".to_string());
    }
    let (ctx, _key) = ensure_key(state, false).await?;
    ctx.api
        .add_quota(&ctx.access_token, workspace_id, plan_id, extra, resume)
        .await
        .map_err(fail)
}

/// 执行方交接。`request` 置为 transferring 并停调度，只有 `confirm` 才真正切换执行权。
pub async fn plan_executor(
    state: &AppState,
    workspace_id: &str,
    plan_id: &str,
    action: &str,
    executor_kind: &str,
    executor_id: Option<&str>,
) -> Result<Value, String> {
    if !matches!(action, "request" | "confirm" | "abort") {
        return Err("非法动作，只支持 request / confirm / abort（invalid_action）".to_string());
    }
    if !matches!(executor_kind, "server" | "device") {
        return Err("非法执行方类型（invalid_executor_kind）".to_string());
    }
    let executor_id = executor_id.map(str::trim).filter(|value| !value.is_empty());
    if executor_kind == "device" && executor_id.is_none() {
        return Err("切换为设备执行时需指定设备标识（invalid_executor_id）".to_string());
    }
    let (ctx, _key) = ensure_key(state, false).await?;
    ctx.api
        .set_executor(
            &ctx.access_token,
            workspace_id,
            plan_id,
            action,
            executor_kind,
            executor_id,
        )
        .await
        .map_err(fail)
}

pub async fn plan_run(
    state: &AppState,
    workspace_id: &str,
    plan_id: &str,
) -> Result<Value, String> {
    let (ctx, _key) = ensure_key(state, false).await?;
    let request_id = format!("manual:{}", uuid::Uuid::new_v4());
    ctx.api
        .request_run(&ctx.access_token, workspace_id, plan_id, &request_id)
        .await
        .map_err(fail)
}

/// 列出计划待处理的手动请求：执行方不在线时界面靠它显示「已排队」。
pub async fn plan_requests(
    state: &AppState,
    workspace_id: &str,
    plan_id: &str,
) -> Result<Value, String> {
    let (ctx, _key) = ensure_key(state, false).await?;
    ctx.api
        .list_requests(&ctx.access_token, workspace_id, plan_id, false)
        .await
        .map_err(fail)
}

/// 取消一个仍在等待的手动请求（已在等待中才能取消）。
pub async fn plan_request_cancel(
    state: &AppState,
    workspace_id: &str,
    plan_id: &str,
    request_id: &str,
) -> Result<Value, String> {
    let request_id = request_id.trim();
    if request_id.is_empty() {
        return Err("缺少请求标识（invalid_request）".to_string());
    }
    let (ctx, _key) = ensure_key(state, false).await?;
    ctx.api
        .cancel_request(&ctx.access_token, workspace_id, plan_id, request_id)
        .await
        .map_err(fail)
}

pub async fn plan_delete(
    state: &AppState,
    workspace_id: &str,
    plan_id: &str,
) -> Result<Value, String> {
    let (ctx, _key) = ensure_key(state, false).await?;
    ctx.api
        .delete_plan(&ctx.access_token, workspace_id, plan_id)
        .await
        .map_err(fail)
}

/// 用本机设备提交一轮：只有计划当前执行方可以提交，`trigger_key` 幂等。
///
/// 本轮任务树在本机展开后随提交带上；模板修订冲突会重新拉模板重试一次，
/// 候选 ID 冲突则留存失败草稿并直接失败（不自动重试，等人工处理）。
pub async fn device_run(
    state: &AppState,
    workspace_id: &str,
    plan_id: &str,
    trigger_kind: &str,
) -> Result<Value, String> {
    let kind = if trigger_kind == "cron" { "cron" } else { "manual" };
    // 同一计划不允许并发提交：自动调度正在提交时，手动按钮直接返回可读原因。
    let _lease = state
        .recurrence
        .lease_plan(plan_id)
        .ok_or_else(|| "该计划正在提交中，请稍后重试（plan_busy）".to_string())?;
    let (ctx, key) = ensure_key(state, false).await?;
    // 候选要按计划当前的来源展开，因此先读一次最新计划列表（不信任本地缓存）。
    let body = ctx
        .api
        .list_plans(&ctx.access_token, workspace_id)
        .await
        .map_err(fail)?;
    let plan = scheduler::parse_plans(workspace_id, &body)
        .map_err(|error| format!("计划列表无法解析：{error}（{}）", error.code()))?
        .into_iter()
        .find(|item| item.plan_id == plan_id)
        .ok_or_else(|| "计划不存在或已被删除（plan_not_found）".to_string())?;

    let now = storage::now_ms();
    let trigger_key = manual_trigger_key(&ctx.device_id, now);
    let mut cached_proof = Some(proof_token(state, &ctx, &key, false).await?);
    let env = SubmitEnv {
        state,
        api: &ctx.api,
        access_token: &ctx.access_token,
        device_id: &ctx.device_id,
        key: &key,
    };
    let request = RunRequest {
        workspace_id,
        plan_id,
        trigger_kind: kind,
        trigger_key: &trigger_key,
        source_kind: &plan.source_kind,
        source_id: plan.source_id.as_deref(),
        definition: plan.definition.as_ref(),
        // 手动轮次以本机提交时刻为相对时间基准。
        reference_ms: now,
    };
    let result = submit_plan_run(&env, &request, &mut cached_proof).await;
    // 手动提交没有调度循环手里的检查点，单独落盘一次候选结果供界面展示。
    record_candidate_status(state, &result.candidate);
    match result.outcome {
        SubmitOutcome::Submitted(receipt) => Ok(json!({
            "plan_id": plan_id,
            "run_id": receipt.run_id,
            "root_task_id": receipt.root_task_id,
            "created": receipt.created,
            "next_due_ms": receipt.next_due_ms,
            "trigger_key": trigger_key,
            "candidate": serde_json::to_value(&result.candidate).unwrap_or(Value::Null),
        })),
        SubmitOutcome::Fatal { code, message }
        | SubmitOutcome::Retryable { code, message }
        | SubmitOutcome::ProofUnavailable { code, message } => {
            Err(format!("{message}（{code}）"))
        }
    }
}

/* ------------------------------ 本机定时调度 ------------------------------ */

/// 调度上下文：登录态、本机设备标识、本机密钥与 HTTP 客户端。
struct SchedulerContext {
    api: RecurrenceApi,
    access_token: String,
    device_id: String,
    key: DeviceKey,
}

/// 一次设备提交的结果分类。
enum SubmitOutcome {
    /// 服务端受理（含同一触发键的幂等重放）。
    Submitted(scheduler::SubmitReceipt),
    /// 服务端明确拒绝：记日志并跳过本轮，不重试。
    Fatal { code: String, message: String },
    /// 网络或临时故障：交给循环做指数退避。
    Retryable { code: String, message: String },
    /// 持有证明拿不到（密钥缺失、签名被拒、挑战失败）：本轮其余计划也不会成功，
    /// 记一条原因后整轮停下，由循环退避，避免每 45 秒静默重试。
    ProofUnavailable { code: String, message: String },
}

fn scheduler_context(state: &AppState) -> Result<SchedulerContext, (String, String)> {
    let Some((server_url, _user_id, access_token)) = session_identity(state) else {
        return Err((
            "auth_required".to_string(),
            "未登录云端账户，本机调度暂停".to_string(),
        ));
    };
    let device_id = read_device_meta(state)
        .map(|meta| meta.device_id)
        .or_else(|| {
            state
                .db
                .lock()
                .ok()
                .and_then(|conn| storage::device_id(&conn).ok())
        })
        .filter(|id| !id.is_empty())
        .ok_or_else(|| {
            (
                "device_missing".to_string(),
                "本机还没有设备标识，请先在重演面板登记设备公钥".to_string(),
            )
        })?;
    let api = RecurrenceApi::new(&server_url)
        .map_err(|error| ("network_error".to_string(), fail(error)))?;
    let loaded = device_key::load(&state.data_dir)
        .map_err(|error| (error.code().to_string(), key_fail(error)))?;
    let Some((key, _file)) = loaded else {
        return Err((
            "device_key_missing".to_string(),
            "本机还没有设备密钥，请先在重演面板登记公钥".to_string(),
        ));
    };
    // 换账号或服务端换发设备标识后旧密钥不再代表本机，必须先在界面重新登记。
    if key.device_id() != device_id {
        return Err((
            "device_key_mismatch".to_string(),
            "本机密钥与设备标识不一致，请重新登记设备公钥".to_string(),
        ));
    }
    Ok(SchedulerContext {
        api,
        access_token,
        device_id,
        key,
    })
}

/// 当前账号的所有工作区。计划按工作区隔离，漏掉工作区会让别的空间里绑到本机的计划永远不触发。
fn scheduler_workspaces(state: &AppState) -> Vec<String> {
    let Ok(conn) = state.db.lock() else {
        return Vec::new();
    };
    let active = storage::active_workspace_id(&conn).unwrap_or_else(|| "ws-me".to_string());
    match storage::build_projection(&conn, &active) {
        Ok(projection) => {
            let mut ids: Vec<String> = projection
                .workspaces
                .into_iter()
                .map(|workspace| workspace.id)
                .collect();
            if ids.is_empty() {
                ids.push(active);
            }
            ids
        }
        Err(error) => {
            logging::warn(
                "recurrence",
                format!("读取工作区列表失败，本轮只检查当前工作区：{error}"),
            );
            vec![active]
        }
    }
}

/// 取本轮共用的持有证明：同一轮只申请一次，避免每个计划都触发 challenge。
///
/// `force` 为真时强制换新（证明在途中被判失效后重试一次）。
async fn take_proof(
    state: &AppState,
    api: &RecurrenceApi,
    access_token: &str,
    device_id: &str,
    key: &DeviceKey,
    cached: &mut Option<String>,
    force: bool,
) -> Result<String, (String, String)> {
    if !force {
        if let Some(token) = cached.as_ref() {
            return Ok(token.clone());
        }
    }
    match ensure_proof(state, api, access_token, device_id, key, force).await {
        Ok(token) => {
            *cached = Some(token.clone());
            Ok(token)
        }
        Err(error) => Err((error.code.clone(), fail(error))),
    }
}

/// 一次设备提交需要的环境：HTTP 客户端、登录态与本机设备身份。
///
/// 自动调度与手动提交共用同一套流程（候选生成 → 提交 → 证明/修订重试），
/// 差异只在 `RunRequest` 的触发键与相对时间基准上。
struct SubmitEnv<'a> {
    state: &'a AppState,
    api: &'a RecurrenceApi,
    access_token: &'a str,
    device_id: &'a str,
    key: &'a DeviceKey,
}

/// 一轮提交的输入：计划来源与触发信息。
struct RunRequest<'a> {
    workspace_id: &'a str,
    plan_id: &'a str,
    trigger_kind: &'a str,
    trigger_key: &'a str,
    source_kind: &'a str,
    source_id: Option<&'a str>,
    definition: Option<&'a Value>,
    /// 本轮触发时刻：定时轮次用服务端 `next_due_ms`，手动轮次用本机提交时刻。
    reference_ms: i64,
}

/// 本机展开好的候选与来源修订。
struct PreparedCandidate {
    tree: CandidateTree,
    revision: Option<i64>,
}

/// 一次提交的结论与候选状态（候选状态写入检查点供界面展示）。
struct SubmitResult {
    outcome: SubmitOutcome,
    candidate: scheduler::CandidateStatus,
}

/// 取本轮定义并本地展开：模板来源要先拉模板列表，内联/快照来源用计划自带定义。
fn prepare_candidate(
    request: &RunRequest<'_>,
    templates: Option<&Value>,
) -> Result<PreparedCandidate, candidates::CandidateError> {
    let source = candidates::definition_for_source(
        request.source_kind,
        request.source_id,
        request.definition,
        templates,
    )?;
    let tree = candidates::expand_definition(&source.definition, request.reference_ms)?;
    Ok(PreparedCandidate {
        tree,
        revision: source.revision,
    })
}

/// 生成候选并提交一轮。
///
/// 失败语义：
/// - 本地展开失败（结构非法、模板缺失）：不提交，返回 `Fatal` 并记录原因；
/// - `409 revision_conflict`：模板被别处改过，重新拉模板、重新展开后重试一次；
/// - `409 candidate_conflict`：保留失败草稿并停止（不自动重试，等人工处理）；
/// - `401`：换新持有证明后重试一次，幂等键保证不会重复生成整棵树。
async fn submit_plan_run(
    env: &SubmitEnv<'_>,
    request: &RunRequest<'_>,
    cached_proof: &mut Option<String>,
) -> SubmitResult {
    // 模板来源的候选必须带上当前模板修订，服务端据此判断候选是否过期。
    let mut templates: Option<Value> = None;
    if request.source_kind == "template" {
        match env
            .api
            .list_templates(env.access_token, request.workspace_id)
            .await
        {
            Ok(body) => templates = Some(body),
            Err(error) => {
                let code = error.code.clone();
                let message = fail(error);
                let candidate = scheduler::CandidateStatus::failed(
                    request.plan_id,
                    storage::now_ms(),
                    &code,
                    &message,
                );
                return SubmitResult {
                    outcome: SubmitOutcome::Fatal { code, message },
                    candidate,
                };
            }
        }
    }

    let mut prepared = match prepare_candidate(request, templates.as_ref()) {
        Ok(prepared) => prepared,
        Err(error) => {
            let code = error.code().to_string();
            let message = error.to_string();
            // 只记结构错误与节点数，不把任务正文写进日志。
            logging::warn(
                "recurrence",
                format!(
                    "计划 {} 本地展开候选失败：{message}（{code}）",
                    request.plan_id
                ),
            );
            let candidate = scheduler::CandidateStatus::failed(
                request.plan_id,
                storage::now_ms(),
                &code,
                &message,
            );
            return SubmitResult {
                outcome: SubmitOutcome::Fatal { code, message },
                candidate,
            };
        }
    };
    let mut candidate = scheduler::CandidateStatus::generated(
        request.plan_id,
        storage::now_ms(),
        prepared.tree.node_count,
        prepared.revision,
    );

    let mut proof_retried = false;
    let mut revision_retried = false;
    loop {
        let token = match take_proof(
            env.state,
            env.api,
            env.access_token,
            env.device_id,
            env.key,
            cached_proof,
            false,
        )
        .await
        {
            Ok(token) => token,
            Err((code, message)) => {
                candidate.code = Some(code.clone());
                candidate.message = message.clone();
                return SubmitResult {
                    outcome: SubmitOutcome::ProofUnavailable { code, message },
                    candidate,
                };
            }
        };
        let payload = DeviceRunCandidate::new(&prepared.tree, prepared.revision);
        let submitted = env
            .api
            .submit_device_run(
                env.access_token,
                &token,
                request.workspace_id,
                request.plan_id,
                request.trigger_kind,
                request.trigger_key,
                Some(&payload),
            )
            .await;
        match submitted {
            Ok(value) => {
                let receipt = scheduler::parse_submit_receipt(&value);
                candidate.outcome = scheduler::CANDIDATE_OUTCOME_ACCEPTED.to_string();
                candidate.code = None;
                candidate.message = if receipt.created {
                    format!("服务端已受理候选（{} 个节点）", prepared.tree.node_count)
                } else {
                    format!(
                        "服务端返回原轮次（同一触发点幂等重放，{} 个节点）",
                        prepared.tree.node_count
                    )
                };
                return SubmitResult {
                    outcome: SubmitOutcome::Submitted(receipt),
                    candidate,
                };
            }
            // 证明在途中过期（或服务端判失效）：换新证明后用同一触发键重试一次。
            Err(error) if error.status == 401 && !proof_retried => {
                proof_retried = true;
                env.state.recurrence.clear();
                *cached_proof = None;
                continue;
            }
            // 模板修订已变化：重新拉模板并重新展开，用同一触发键重试一次。
            Err(error)
                if error.code == "revision_conflict"
                    && !revision_retried
                    && request.source_kind == "template" =>
            {
                revision_retried = true;
                logging::info(
                    "recurrence",
                    format!(
                        "计划 {} 的模板修订已变化，重新生成候选后重试一次",
                        request.plan_id
                    ),
                );
                let refreshed = match env
                    .api
                    .list_templates(env.access_token, request.workspace_id)
                    .await
                {
                    Ok(body) => body,
                    Err(refresh_error) => {
                        let code = refresh_error.code.clone();
                        let message = fail(refresh_error);
                        candidate.code = Some(code.clone());
                        candidate.message = message.clone();
                        return SubmitResult {
                            outcome: SubmitOutcome::Fatal { code, message },
                            candidate,
                        };
                    }
                };
                prepared = match prepare_candidate(request, Some(&refreshed)) {
                    Ok(prepared) => prepared,
                    Err(expand_error) => {
                        let code = expand_error.code().to_string();
                        let message = expand_error.to_string();
                        candidate.code = Some(code.clone());
                        candidate.message = message.clone();
                        return SubmitResult {
                            outcome: SubmitOutcome::Fatal { code, message },
                            candidate,
                        };
                    }
                };
                candidate = scheduler::CandidateStatus::generated(
                    request.plan_id,
                    storage::now_ms(),
                    prepared.tree.node_count,
                    prepared.revision,
                );
                continue;
            }
            // 候选 ID 已被占用：留存失败草稿，不自动重试，避免反复消耗额度。
            Err(error) if error.code == "candidate_conflict" => {
                let code = error.code.clone();
                let message = fail(error);
                candidate.outcome = scheduler::CANDIDATE_OUTCOME_DRAFT.to_string();
                candidate.code = Some(code.clone());
                candidate.message = message.clone();
                candidate.draft = Some(scheduler::CandidateDraft {
                    trigger_key: request.trigger_key.to_string(),
                    candidate_revision: prepared.revision,
                    candidates: prepared.tree.candidates.clone(),
                    id_map: prepared.tree.id_map.clone(),
                    created_at_ms: storage::now_ms(),
                });
                return SubmitResult {
                    outcome: SubmitOutcome::Fatal { code, message },
                    candidate,
                };
            }
            Err(error) => {
                let retryable =
                    scheduler::classify_failure(error.status, &error.code, error.network)
                        == scheduler::FailureClass::Retryable;
                let code = error.code.clone();
                let message = fail(error);
                candidate.code = Some(code.clone());
                candidate.message = message.clone();
                let outcome = if retryable {
                    SubmitOutcome::Retryable { code, message }
                } else {
                    SubmitOutcome::Fatal { code, message }
                };
                return SubmitResult { outcome, candidate };
            }
        }
    }
}

/// 把手动提交的候选结果写入检查点；界面通过 `candidate_status_list` 读取展示。
fn record_candidate_status(state: &AppState, status: &scheduler::CandidateStatus) {
    let mut checkpoint =
        scheduler::SchedulerCheckpoint::load(&state.data_dir).unwrap_or_else(|error| {
            logging::warn(
                "recurrence",
                format!(
                    "读取本机调度检查点失败，按空检查点记录候选：{}（{}）",
                    error,
                    error.code()
                ),
            );
            scheduler::SchedulerCheckpoint::new()
        });
    checkpoint.record_candidate(status.clone());
    save_checkpoint(state, &checkpoint);
}

/// 各计划最近一次候选结果：界面「候选状态」直接展示。
///
/// 检查点损坏或不可读时返回空列表而不是报错——候选状态只是展示信息，
/// 调度循环会在下一轮重新写入。
pub fn candidate_status_list(state: &AppState) -> Result<Value, String> {
    let checkpoint = match scheduler::SchedulerCheckpoint::load(&state.data_dir) {
        Ok(checkpoint) => checkpoint,
        Err(error) => {
            logging::warn(
                "recurrence",
                format!(
                    "读取候选状态失败，按空列表返回：{}（{}）",
                    error,
                    error.code()
                ),
            );
            scheduler::SchedulerCheckpoint::new()
        }
    };
    let plans: Vec<&scheduler::CandidateStatus> = checkpoint.candidates.values().collect();
    serde_json::to_value(json!({ "plans": plans }))
        .map_err(|error| format!("候选状态序列化失败：{error}"))
}

/// 用 `trigger_kind = "cron"` 提交一个到期触发点。
async fn submit_scheduled(
    state: &AppState,
    ctx: &SchedulerContext,
    plan: &scheduler::PlanSnapshot,
    trigger_key: &str,
    cached_proof: &mut Option<String>,
) -> SubmitResult {
    let env = SubmitEnv {
        state,
        api: &ctx.api,
        access_token: &ctx.access_token,
        device_id: &ctx.device_id,
        key: &ctx.key,
    };
    let request = RunRequest {
        workspace_id: &plan.workspace_id,
        plan_id: &plan.plan_id,
        trigger_kind: "cron",
        trigger_key,
        source_kind: &plan.source_kind,
        source_id: plan.source_id.as_deref(),
        definition: plan.definition.as_ref(),
        // 定时轮次以服务端算好的触发点为相对时间基准，和服务端水位保持一致。
        reference_ms: plan.next_due_ms.unwrap_or_else(storage::now_ms),
    };
    submit_plan_run(&env, &request, cached_proof).await
}

fn save_checkpoint(state: &AppState, checkpoint: &scheduler::SchedulerCheckpoint) {
    if let Err(error) = checkpoint.save(&state.data_dir) {
        logging::warn(
            "recurrence",
            format!(
                "写入本机调度检查点失败：{}（{}）",
                error,
                error.code()
            ),
        );
    }
}

/// 本轮结果的一句话摘要，界面「上次结果」直接展示。
fn summarize(report: &scheduler::PassReport) -> (&'static str, String) {
    if report.submitted > 0 {
        return (
            "submitted",
            format!(
                "已提交 {} 个触发点（跳过 {}，失败 {}）",
                report.submitted, report.skipped, report.failed
            ),
        );
    }
    if report.retryable {
        return ("network_error", "拉取或提交失败，等待退避后重试".to_string());
    }
    if report.failed > 0 {
        return (
            "rejected",
            format!("有 {} 个计划被服务端拒绝或无法解析", report.failed),
        );
    }
    ("idle", format!("没有到期计划（跳过 {} 个）", report.skipped))
}

/// 执行一轮本机调度。
///
/// 只处理「执行方为本机设备、状态 active、`next_due_ms` 已到」的计划，
/// 触发键固定为 `sched:{next_due_ms}`（与服务端校验一致）。
/// 失败按错误码分类：业务拒绝记日志并跳过本轮，网络/5xx/证明过期交给循环退避。
pub async fn scheduler_pass(state: &AppState) -> scheduler::PassReport {
    let now = storage::now_ms();
    let mut checkpoint = match scheduler::SchedulerCheckpoint::load(&state.data_dir) {
        Ok(checkpoint) => checkpoint,
        Err(error) => {
            logging::warn(
                "recurrence",
                format!(
                    "读取本机调度检查点失败，按空检查点继续：{}（{}）",
                    error,
                    error.code()
                ),
            );
            scheduler::SchedulerCheckpoint::new()
        }
    };

    let clock = scheduler::check_clock(now, checkpoint.last_check_ms);
    if clock.rolled_back {
        let message = format!(
            "本机时钟比上次检查早 {} 秒（疑似回拨），本轮不提交",
            clock.drift_ms / 1000
        );
        logging::warn("recurrence", format!("调度跳过本轮：{message}"));
        checkpoint.note_check(now);
        save_checkpoint(state, &checkpoint);
        return scheduler::PassReport::new("clock_rollback", message);
    }

    let ctx = match scheduler_context(state) {
        Ok(ctx) => ctx,
        Err((code, message)) => {
            logging::warn(
                "recurrence",
                format!("调度跳过本轮：{message}（{code}）"),
            );
            checkpoint.note_check(now);
            save_checkpoint(state, &checkpoint);
            return scheduler::PassReport::new(&code, message);
        }
    };

    let workspaces = scheduler_workspaces(state);
    let mut report = scheduler::PassReport::default();
    let mut cached_proof: Option<String> = None;
    let mut retryable = false;
    let mut stop = false;

    for workspace in workspaces {
        if stop {
            break;
        }
        let body = match ctx.api.list_plans(&ctx.access_token, &workspace).await {
            Ok(body) => body,
            Err(error) => {
                report.failed += 1;
                let fatal = scheduler::classify_failure(error.status, &error.code, error.network)
                    == scheduler::FailureClass::Fatal;
                let message = fail(error);
                logging::warn(
                    "recurrence",
                    format!("拉取工作区 {workspace} 的计划失败：{message}"),
                );
                if !fatal {
                    // 同一网络/服务端故障：本轮不再拉其它工作区，直接进入退避。
                    retryable = true;
                    stop = true;
                }
                continue;
            }
        };
        let plans = match scheduler::parse_plans(&workspace, &body) {
            Ok(plans) => plans,
            Err(error) => {
                report.failed += 1;
                logging::warn(
                    "recurrence",
                    format!(
                        "工作区 {workspace} 的计划列表无法解析：{}（{}）",
                        error,
                        error.code()
                    ),
                );
                continue;
            }
        };
        for plan in &plans {
            report.plans_seen += 1;
            match scheduler::decide_submit(plan, &ctx.device_id, now, clock, &checkpoint) {
                scheduler::Decision::Skip { reason, detail } => {
                    report.skipped += 1;
                    // 未到点是常态，不写日志刷屏；其余跳过原因都要能定位到计划。
                    if reason != scheduler::SkipReason::NotDue {
                        // 同时记进状态：界面要展示「为什么这一轮没提交」。
                        report.note =
                            Some(format!("计划 {} 跳过：{detail}", plan.plan_id));
                        logging::info(
                            "recurrence",
                            format!("计划 {} 跳过：{detail}（{}）", plan.plan_id, reason.code()),
                        );
                    }
                }
                scheduler::Decision::Submit { trigger_key } => {
                    report.pending_due += 1;
                    let Some(_lease) = state.recurrence.lease_plan(&plan.plan_id) else {
                        report.skipped += 1;
                        logging::warn(
                            "recurrence",
                            format!("计划 {} 正在提交中，本次跳过", plan.plan_id),
                        );
                        continue;
                    };
                    let submitted =
                        submit_scheduled(state, &ctx, plan, &trigger_key, &mut cached_proof).await;
                    // 候选结果先记进检查点：无论受理还是拒绝，界面都要看得到最新一次生成结果。
                    checkpoint.record_candidate(submitted.candidate.clone());
                    match submitted.outcome {
                        SubmitOutcome::Submitted(receipt) => {
                            let submitted_at_ms = storage::now_ms();
                            checkpoint.record_submit(
                                plan,
                                &trigger_key,
                                &receipt,
                                submitted_at_ms,
                            );
                            report.submitted += 1;
                            report.last_plan_id = Some(plan.plan_id.clone());
                            report.last_trigger_key = Some(trigger_key.clone());
                            report.last_submit_ms = Some(submitted_at_ms);
                            logging::info(
                                "recurrence",
                                format!(
                                    "计划 {} 触发键 {trigger_key} 已提交（run={} created={} next_due={:?}）",
                                    plan.plan_id,
                                    receipt.run_id.as_deref().unwrap_or("-"),
                                    receipt.created,
                                    receipt.next_due_ms
                                ),
                            );
                        }
                        SubmitOutcome::Fatal { code, message } => {
                            report.failed += 1;
                            // 证明失效、执行权不在本机等拒绝必须在界面如实可见，而不是静默重试。
                            report.note = Some(format!(
                                "计划 {} 提交被拒绝：{message}（{code}）",
                                plan.plan_id
                            ));
                            logging::warn(
                                "recurrence",
                                format!(
                                    "计划 {} 触发键 {trigger_key} 被拒绝：{message}（{code}）",
                                    plan.plan_id
                                ),
                            );
                        }
                        SubmitOutcome::ProofUnavailable { code, message } => {
                            report.failed += 1;
                            retryable = true;
                            stop = true;
                            report.note = Some(format!(
                                "本机持有证明不可用，本轮停止提交：{message}（{code}）"
                            ));
                            logging::warn(
                                "recurrence",
                                format!(
                                    "计划 {} 触发键 {trigger_key} 无法取得持有证明：{message}（{code}）",
                                    plan.plan_id
                                ),
                            );
                            break;
                        }
                        SubmitOutcome::Retryable { code, message } => {
                            report.failed += 1;
                            retryable = true;
                            report.note = Some(format!(
                                "计划 {} 提交失败，将退避重试：{message}（{code}）",
                                plan.plan_id
                            ));
                            logging::warn(
                                "recurrence",
                                format!(
                                    "计划 {} 触发键 {trigger_key} 提交失败：{message}（{code}）",
                                    plan.plan_id
                                ),
                            );
                        }
                    }
                }
            }
        }
    }

    checkpoint.note_check(now);
    save_checkpoint(state, &checkpoint);

    report.retryable = retryable;
    let (code, message) = summarize(&report);
    report.code = code.to_string();
    report.message = message;
    report
}
