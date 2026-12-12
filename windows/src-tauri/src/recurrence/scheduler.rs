//! 设备执行的本地定时调度：什么时候该提交（纯函数）、检查点落盘、后台循环。
//!
//! 执行权与额度仍由服务端裁决，这里只做两件事：
//! 1. 按服务端算好的 `next_due_ms` 判断是否到期，用 `sched:{next_due_ms}` 作为幂等键提交；
//! 2. 把「已提交的触发点」持久化，进程重启后不会为同一个触发点再提交一轮。
//!
//! 决策与错误分类都写成纯函数，便于在无网络、无 Tauri 的情况下覆盖：
//! 非本机设备、非 active、未到点、重复触发键、时钟回跳、可重试与不可重试错误。

use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

/// 检查点文件名：与 `device_key.json` 同级，只存触发点与提交回执，不存任务内容。
pub const CHECKPOINT_FILE_NAME: &str = "recurrence_scheduler.json";
/// 检查点格式版本；字段变化时递增并拒绝未知版本，避免用错语义去跳过触发点。
pub const CHECKPOINT_VERSION: u32 = 1;
/// 定时轮次的触发键前缀。服务端要求它严格等于 `sched:{next_due_ms}`。
pub const TRIGGER_PREFIX: &str = "sched:";
/// 时钟回跳容忍窗口：NTP 校时常见秒级抖动，超过它才认为时钟被回拨。
pub const CLOCK_ROLLBACK_TOLERANCE_MS: i64 = 60_000;
/// 检查点最多保留的已提交触发键数量，防止文件无限增长。
pub const MAX_TRACKED_TRIGGERS: usize = 200;
/// 检查点最多保留的候选结果条数：只用于界面展示，超出按生成时刻淘汰最旧的。
pub const MAX_TRACKED_CANDIDATES: usize = 20;
/// 调度器基础检查间隔（秒）。需求要求 30–60 秒。
pub const BASE_INTERVAL_SECS: u64 = 45;
/// 网络失败退避的上限（秒）。
pub const MAX_INTERVAL_SECS: u64 = 600;

/// 调度相关的本地错误。code 为英文（可跨 IPC），message 为中文。
#[derive(Debug, thiserror::Error)]
pub enum SchedulerError {
    #[error("本机调度检查点读写失败：{0}")]
    Io(String),
    #[error("本机调度检查点格式不正确，已忽略其内容")]
    Malformed,
    #[error("本机调度检查点版本 {0} 不受支持，已忽略其内容")]
    Version(u32),
    #[error("计划列表格式不正确：{0}")]
    InvalidResponse(String),
}

impl SchedulerError {
    pub fn code(&self) -> &'static str {
        match self {
            Self::Io(_) => "scheduler_checkpoint_io",
            Self::Malformed => "scheduler_checkpoint_malformed",
            Self::Version(_) => "scheduler_checkpoint_version",
            Self::InvalidResponse(_) => "scheduler_invalid_response",
        }
    }
}

/// 检查点文件路径：固定放在应用数据目录，不随工作区或账号变化。
pub fn checkpoint_path(data_dir: &Path) -> PathBuf {
    data_dir.join(CHECKPOINT_FILE_NAME)
}

/// 服务端计划列表中的一条计划，只保留调度判断需要的字段。
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct PlanSnapshot {
    pub plan_id: String,
    pub workspace_id: String,
    pub status: String,
    pub executor_kind: String,
    pub executor_id: Option<String>,
    pub next_due_ms: Option<i64>,
    pub count_used: i64,
    /// 计划来源：`template` / `snapshot` / `inline`。决定本轮候选从哪里取定义。
    pub source_kind: String,
    /// 模板来源绑定的模板 ID；内联与快照来源为 None。
    pub source_id: Option<String>,
    /// 内联与快照来源自带的定义；模板来源为 None（定义在模板上，需要单独拉取）。
    pub definition: Option<Value>,
}

/// 一次成功提交的回执（服务端 `POST /plans/{id}/runs` 的响应子集）。
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct SubmitReceipt {
    pub run_id: Option<String>,
    pub root_task_id: Option<String>,
    /// `false` 表示同一 `trigger_key` 的重复提交，服务端返回的是原轮次。
    pub created: bool,
    pub count_used: Option<i64>,
    pub next_due_ms: Option<i64>,
}

/// 最近一次成功提交。
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct LastSubmit {
    pub plan_id: String,
    pub workspace_id: String,
    pub trigger_key: String,
    pub next_due_ms: Option<i64>,
    pub run_id: Option<String>,
    pub submitted_at_ms: i64,
}

/// 本地计划缓存：写入服务端返回的 `next_due_ms`，避免同一触发点被反复尝试。
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct CachedPlan {
    pub workspace_id: String,
    pub next_due_ms: Option<i64>,
    pub count_used: i64,
    pub updated_at_ms: i64,
}

/// 一次本地候选的最终去向。
pub const CANDIDATE_OUTCOME_ACCEPTED: &str = "accepted";
/// 候选被服务端拒绝（含修订冲突与结构被拒）。
pub const CANDIDATE_OUTCOME_REJECTED: &str = "rejected";
/// 候选 ID 与服务端已有实体冲突：结果留作失败草稿，等人工处理，不自动重试。
pub const CANDIDATE_OUTCOME_DRAFT: &str = "draft";

/// `candidate_conflict` 时留存的失败草稿：本轮候选树与 ID 映射原样保留。
///
/// 草稿只写本地检查点（不写日志、不回传服务端），界面据此显示「有草稿待处理」。
/// 服务端拒绝的原因几乎都是候选 ID 被占用，重新生成一轮即可，所以不自动重试。
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CandidateDraft {
    /// 本轮触发键：同一触发点的草稿覆盖更早的草稿。
    pub trigger_key: String,
    /// 模板来源的来源修订；内联与快照来源为 None。
    pub candidate_revision: Option<i64>,
    pub candidates: Value,
    pub id_map: BTreeMap<String, String>,
    pub created_at_ms: i64,
}

/// 最近一次候选生成/提交的结果：界面在计划卡上展示「候选状态」。
///
/// 只记录生成结果与错误码/中文原因，不记录任务正文的日志副本。
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CandidateStatus {
    pub plan_id: String,
    pub generated_at_ms: i64,
    /// 本地结构校验是否通过（即候选树是否生成成功）。
    pub generated: bool,
    /// 候选节点数；生成失败时为 0。
    pub node_count: usize,
    /// 模板来源的来源修订；内联与快照来源为 None。
    pub revision: Option<i64>,
    /// `accepted` / `rejected` / `draft`。
    pub outcome: String,
    /// 可识别错误码（生成失败或服务端拒绝）。
    pub code: Option<String>,
    pub message: String,
    /// `candidate_conflict` 时留存的失败草稿。
    pub draft: Option<CandidateDraft>,
}

impl CandidateStatus {
    /// 候选生成成功但尚未提交时的初始记录。
    pub fn generated(plan_id: &str, at_ms: i64, node_count: usize, revision: Option<i64>) -> Self {
        Self {
            plan_id: plan_id.to_string(),
            generated_at_ms: at_ms,
            generated: true,
            node_count,
            revision,
            outcome: CANDIDATE_OUTCOME_REJECTED.to_string(),
            code: None,
            message: "候选已生成，等待提交".to_string(),
            draft: None,
        }
    }

    /// 本地生成失败：不提交，原因直接展示。
    pub fn failed(plan_id: &str, at_ms: i64, code: &str, message: &str) -> Self {
        Self {
            plan_id: plan_id.to_string(),
            generated_at_ms: at_ms,
            generated: false,
            node_count: 0,
            revision: None,
            outcome: CANDIDATE_OUTCOME_REJECTED.to_string(),
            code: Some(code.to_string()),
            message: message.to_string(),
            draft: None,
        }
    }

    /// 候选是否因 ID 冲突而留作草稿（调用方据此避免自动重试）。
    pub fn is_draft(&self) -> bool {
        self.outcome == CANDIDATE_OUTCOME_DRAFT
    }
}

/// 检查点：进程重启后据此跳过已完成的触发点。
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct SchedulerCheckpoint {
    pub version: u32,
    /// 上次检查时刻，用于识别时钟回跳。
    pub last_check_ms: i64,
    pub last_submit: Option<LastSubmit>,
    /// `trigger_key` → 提交时刻（毫秒）。
    pub submitted: BTreeMap<String, i64>,
    /// `plan_id` → 本地计划缓存。
    pub plans: BTreeMap<String, CachedPlan>,
    /// `plan_id` → 最近一次候选生成/提交结果（界面展示，不参与调度裁决）。
    pub candidates: BTreeMap<String, CandidateStatus>,
}

impl SchedulerCheckpoint {
    pub fn new() -> Self {
        Self {
            version: CHECKPOINT_VERSION,
            ..Default::default()
        }
    }

    /// 读取检查点；文件不存在视为空检查点。
    pub fn load(data_dir: &Path) -> Result<Self, SchedulerError> {
        let path = checkpoint_path(data_dir);
        let text = match std::fs::read_to_string(&path) {
            Ok(text) => text,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(Self::new()),
            Err(error) => return Err(SchedulerError::Io(error.to_string())),
        };
        let parsed: Self = serde_json::from_str(&text).map_err(|_| SchedulerError::Malformed)?;
        if parsed.version != CHECKPOINT_VERSION {
            return Err(SchedulerError::Version(parsed.version));
        }
        Ok(parsed)
    }

    /// 原子写入：先写临时文件再改名，避免进程中断留下半个 JSON。
    pub fn save(&self, data_dir: &Path) -> Result<(), SchedulerError> {
        std::fs::create_dir_all(data_dir).map_err(|error| SchedulerError::Io(error.to_string()))?;
        let path = checkpoint_path(data_dir);
        let temp = path.with_extension("json.tmp");
        let text = serde_json::to_string_pretty(self)
            .map_err(|error| SchedulerError::Io(error.to_string()))?;
        std::fs::write(&temp, text).map_err(|error| SchedulerError::Io(error.to_string()))?;
        std::fs::rename(&temp, &path).map_err(|error| SchedulerError::Io(error.to_string()))
    }

    /// 记录一次检查时刻；始终保留较大值，时钟回跳时不把水位改小。
    pub fn note_check(&mut self, now_ms: i64) {
        if now_ms > self.last_check_ms {
            self.last_check_ms = now_ms;
        }
    }

    pub fn submitted_trigger(&self, trigger_key: &str) -> bool {
        self.submitted.contains_key(trigger_key)
    }

    /// 记录一次成功提交：触发键、最近提交、本地计划缓存里的新 `next_due_ms`。
    pub fn record_submit(
        &mut self,
        plan: &PlanSnapshot,
        trigger_key: &str,
        receipt: &SubmitReceipt,
        now_ms: i64,
    ) {
        self.submitted.insert(trigger_key.to_string(), now_ms);
        self.trim_submitted();
        self.last_submit = Some(LastSubmit {
            plan_id: plan.plan_id.clone(),
            workspace_id: plan.workspace_id.clone(),
            trigger_key: trigger_key.to_string(),
            next_due_ms: receipt.next_due_ms,
            run_id: receipt.run_id.clone(),
            submitted_at_ms: now_ms,
        });
        self.plans.insert(
            plan.plan_id.clone(),
            CachedPlan {
                workspace_id: plan.workspace_id.clone(),
                next_due_ms: receipt.next_due_ms,
                count_used: receipt.count_used.unwrap_or(plan.count_used),
                updated_at_ms: now_ms,
            },
        );
    }

    /// 只保留最近的 `MAX_TRACKED_TRIGGERS` 条触发键。
    fn trim_submitted(&mut self) {
        while self.submitted.len() > MAX_TRACKED_TRIGGERS {
            let oldest = self
                .submitted
                .iter()
                .min_by_key(|(_, submitted_at)| **submitted_at)
                .map(|(key, _)| key.clone());
            match oldest {
                Some(key) => {
                    self.submitted.remove(&key);
                }
                None => break,
            }
        }
    }

    /// 记录一条候选结果；同一计划只保留最新一条。
    pub fn record_candidate(&mut self, status: CandidateStatus) {
        self.candidates.insert(status.plan_id.clone(), status);
        self.trim_candidates();
    }

    /// 取某计划最近一次候选结果（界面展示用）。
    pub fn candidate_status(&self, plan_id: &str) -> Option<&CandidateStatus> {
        self.candidates.get(plan_id)
    }

    /// 只保留最近的 `MAX_TRACKED_CANDIDATES` 条候选结果。
    fn trim_candidates(&mut self) {
        while self.candidates.len() > MAX_TRACKED_CANDIDATES {
            let oldest = self
                .candidates
                .iter()
                .min_by_key(|(_, status)| status.generated_at_ms)
                .map(|(plan_id, _)| plan_id.clone());
            match oldest {
                Some(plan_id) => {
                    self.candidates.remove(&plan_id);
                }
                None => break,
            }
        }
    }
}

/// 数值字段兼容整数与浮点：服务端部分时间戳以 float 写进 op，反序列化成 i64 会失败。
fn value_to_i64(value: Option<&Value>) -> Option<i64> {
    match value? {
        Value::Number(number) => number
            .as_i64()
            .or_else(|| number.as_f64().map(|value| value.round() as i64)),
        Value::String(text) => text
            .parse::<i64>()
            .ok()
            .or_else(|| text.parse::<f64>().ok().map(|value| value.round() as i64)),
        _ => None,
    }
}

fn value_to_string(value: Option<&Value>) -> Option<String> {
    match value? {
        Value::String(text) if !text.is_empty() => Some(text.clone()),
        _ => None,
    }
}

/// 解析 `GET /v1/recurrence/plans` 的响应。
///
/// 服务端的 `plan` 是定义，`status` / `executor_*` / `next_due_ms` 来自控制记录，
/// 因此执行方与触发时刻要读外层字段，不能读定义里的默认值。
pub fn parse_plans(workspace_id: &str, body: &Value) -> Result<Vec<PlanSnapshot>, SchedulerError> {
    let entries = body
        .get("plans")
        .and_then(Value::as_array)
        .ok_or_else(|| SchedulerError::InvalidResponse("缺少 plans 数组".to_string()))?;
    let mut plans = Vec::with_capacity(entries.len());
    for entry in entries {
        let plan = entry.get("plan").ok_or_else(|| {
            SchedulerError::InvalidResponse("计划条目缺少 plan 字段".to_string())
        })?;
        let plan_id = value_to_string(plan.get("plan_id")).ok_or_else(|| {
            SchedulerError::InvalidResponse("计划条目缺少 plan_id".to_string())
        })?;
        plans.push(PlanSnapshot {
            plan_id,
            workspace_id: workspace_id.to_string(),
            status: value_to_string(entry.get("status")).unwrap_or_else(|| "active".to_string()),
            executor_kind: value_to_string(entry.get("executor_kind"))
                .unwrap_or_else(|| "server".to_string()),
            executor_id: value_to_string(entry.get("executor_id")),
            next_due_ms: value_to_i64(entry.get("next_due_ms")),
            count_used: value_to_i64(entry.get("count_used")).unwrap_or(0),
            // 来源与定义用于本地展开候选：模板来源的定义在模板上，另外拉取。
            source_kind: value_to_string(plan.get("source_kind"))
                .unwrap_or_else(|| "inline".to_string()),
            source_id: value_to_string(plan.get("source_id")),
            definition: plan.get("definition").filter(|value| value.is_object()).cloned(),
        });
    }
    Ok(plans)
}

/// 解析设备提交轮次的响应；幂等重试时服务端只回 `run_id` / `created: false`。
pub fn parse_submit_receipt(body: &Value) -> SubmitReceipt {
    SubmitReceipt {
        run_id: value_to_string(body.get("run_id")),
        root_task_id: value_to_string(body.get("root_task_id")),
        created: body
            .get("created")
            .and_then(Value::as_bool)
            .unwrap_or(false),
        count_used: value_to_i64(body.get("count_used")),
        next_due_ms: value_to_i64(body.get("next_due_ms")),
    }
}

/// 定时轮次的触发键。服务端只接受与服务端 `next_due_ms` 完全一致的键。
pub fn scheduled_trigger_key(next_due_ms: i64) -> String {
    format!("{TRIGGER_PREFIX}{next_due_ms}")
}

/// 时钟校验结果。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ClockGuard {
    /// 本机时钟明显早于上次检查（疑似被回拨或换机恢复快照）。
    pub rolled_back: bool,
    pub drift_ms: i64,
}

/// 时钟回跳判定：只拦「明显早于上次检查」的情况，正常校时抖动不拦。
pub fn check_clock(now_ms: i64, last_check_ms: i64) -> ClockGuard {
    if last_check_ms > 0 && now_ms.saturating_add(CLOCK_ROLLBACK_TOLERANCE_MS) < last_check_ms {
        return ClockGuard {
            rolled_back: true,
            drift_ms: last_check_ms.saturating_sub(now_ms),
        };
    }
    ClockGuard {
        rolled_back: false,
        drift_ms: 0,
    }
}

/// 本轮不提交的原因。code 用于日志关联，message 用于界面。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SkipReason {
    ClockRollback,
    NotDeviceExecutor,
    NoExecutor,
    OtherDevice,
    NotActive,
    NotDue,
    AlreadySubmitted,
    /// 同一触发点上一次候选 ID 冲突，草稿还在等人工处理。
    DraftPending,
}

impl SkipReason {
    pub fn code(self) -> &'static str {
        match self {
            Self::ClockRollback => "scheduler_clock_rollback",
            Self::NotDeviceExecutor => "scheduler_not_device_executor",
            Self::NoExecutor => "scheduler_no_executor",
            Self::OtherDevice => "scheduler_other_device",
            Self::NotActive => "scheduler_not_active",
            Self::NotDue => "scheduler_not_due",
            Self::AlreadySubmitted => "scheduler_already_submitted",
            Self::DraftPending => "scheduler_candidate_draft_pending",
        }
    }

    pub fn label(self) -> &'static str {
        match self {
            Self::ClockRollback => "本机时钟回跳",
            Self::NotDeviceExecutor => "执行方是服务器",
            Self::NoExecutor => "没有绑定执行设备",
            Self::OtherDevice => "执行方不是本机",
            Self::NotActive => "计划未激活",
            Self::NotDue => "尚未到触发时间",
            Self::AlreadySubmitted => "该触发点已提交",
            Self::DraftPending => "该触发点的候选草稿待处理",
        }
    }
}

/// 调度决策：提交（带触发键）或跳过（带原因与中文细节）。
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Decision {
    Submit { trigger_key: String },
    Skip { reason: SkipReason, detail: String },
}

fn skip(reason: SkipReason, detail: impl Into<String>) -> Decision {
    Decision::Skip {
        reason,
        detail: detail.into(),
    }
}

/// 判断一条计划本轮该不该提交。
///
/// 顺序即优先级：先确认时钟可用，再确认执行权归属，最后才看状态与触发点。
/// 先判执行权可以避免「服务器执行的计划」在本地被误当成到期任务。
pub fn decide_submit(
    plan: &PlanSnapshot,
    local_device_id: &str,
    now_ms: i64,
    clock: ClockGuard,
    checkpoint: &SchedulerCheckpoint,
) -> Decision {
    if clock.rolled_back {
        return skip(
            SkipReason::ClockRollback,
            format!(
                "本机时钟比上次检查早 {} 秒，本轮不提交任何计划",
                clock.drift_ms / 1000
            ),
        );
    }
    if plan.executor_kind != "device" {
        return skip(
            SkipReason::NotDeviceExecutor,
            format!("执行方是 {}，由服务端生成轮次", plan.executor_kind),
        );
    }
    let Some(executor_id) = plan.executor_id.as_deref() else {
        return skip(SkipReason::NoExecutor, "计划没有绑定执行设备".to_string());
    };
    if executor_id != local_device_id {
        return skip(
            SkipReason::OtherDevice,
            format!("执行方是设备 {executor_id}，不是本机"),
        );
    }
    if plan.status != "active" {
        return skip(
            SkipReason::NotActive,
            format!("计划状态是 {}，不自动提交", plan.status),
        );
    }
    let Some(next_due_ms) = plan.next_due_ms else {
        return skip(SkipReason::NotDue, "服务端没有给出下次触发时间".to_string());
    };
    if next_due_ms > now_ms {
        return skip(
            SkipReason::NotDue,
            format!("下次触发时间 {next_due_ms} 还没到"),
        );
    }
    let trigger_key = scheduled_trigger_key(next_due_ms);
    if checkpoint.submitted_trigger(&trigger_key) {
        return skip(
            SkipReason::AlreadySubmitted,
            format!("触发键 {trigger_key} 已提交过"),
        );
    }
    // 同一触发点上一次因候选 ID 冲突失败：草稿在等人工处理，不再自动重试。
    if let Some(draft) = checkpoint
        .candidate_status(&plan.plan_id)
        .filter(|status| status.is_draft())
        .and_then(|status| status.draft.as_ref())
    {
        if draft.trigger_key == trigger_key {
            return skip(
                SkipReason::DraftPending,
                format!("触发键 {trigger_key} 的候选草稿待处理，本轮不自动重试"),
            );
        }
    }
    Decision::Submit { trigger_key }
}

/// 错误分类：可重试（网络、429、5xx、证明过期）与不可重试（业务拒绝）。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FailureClass {
    Retryable,
    Fatal,
}

/// 服务端会明确拒绝、重试也不会变好的错误码。
pub const FATAL_CODES: &[&str] = &[
    "plan_not_found",
    "plan_paused",
    "plan_pause_pending",
    "plan_exhausted",
    "plan_blocked",
    "plan_expired",
    "plan_source_missing",
    "plan_executor_unavailable",
    "plan_not_runnable",
    "plan_invalid_request",
    "transfer_in_progress",
    "transfer_not_pending",
    "forbidden",
    "workspace_not_found",
    "device_not_found",
    "device_key_missing",
    "device_key_mismatch",
    "invalid_public_key",
    "invalid_signature",
    "invalid_cron",
    "revision_conflict",
    "invalid_request",
];

/// 把一次失败分成「等退避后再试」与「记下来并跳过本轮」。
pub fn classify_failure(status: u16, code: &str, network: bool) -> FailureClass {
    if network || status == 0 {
        return FailureClass::Retryable;
    }
    if FATAL_CODES.contains(&code) {
        return FailureClass::Fatal;
    }
    // 持有证明过期/失效：清缓存后换新证明可以用同一触发键再试一次。
    if status == 401 {
        return FailureClass::Retryable;
    }
    if status == 429 || status >= 500 {
        return FailureClass::Retryable;
    }
    FailureClass::Fatal
}

/// 连续失败时的退避间隔：45 → 90 → 180 → 360 → 600 秒封顶。
pub fn retry_delay_secs(consecutive_failures: u32) -> u64 {
    if consecutive_failures <= 1 {
        return BASE_INTERVAL_SECS;
    }
    let shift = (consecutive_failures - 1).min(4);
    (BASE_INTERVAL_SECS << shift).min(MAX_INTERVAL_SECS)
}

/// 一轮调度的结果，供日志与界面观测（不含任务正文与私钥）。
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PassReport {
    pub code: String,
    pub message: String,
    pub plans_seen: usize,
    pub pending_due: usize,
    pub submitted: usize,
    pub skipped: usize,
    pub failed: usize,
    pub retryable: bool,
    pub last_plan_id: Option<String>,
    pub last_trigger_key: Option<String>,
    pub last_submit_ms: Option<i64>,
    /// 本轮最需要解释的一条备注：跳过原因或提交失败原因（不含任务正文与私钥）。
    pub note: Option<String>,
}

impl PassReport {
    pub fn new(code: &str, message: impl Into<String>) -> Self {
        Self {
            code: code.to_string(),
            message: message.into(),
            ..Default::default()
        }
    }
}

/// 调度器运行状态：界面「本机调度」卡片直接读它。
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SchedulerStatus {
    pub running: bool,
    pub last_check_ms: Option<i64>,
    pub last_result_code: Option<String>,
    pub last_result_message: Option<String>,
    pub last_plan_id: Option<String>,
    pub last_trigger_key: Option<String>,
    pub last_submit_ms: Option<i64>,
    pub next_check_ms: Option<i64>,
    pub pending_due: usize,
    pub consecutive_failures: u32,
    pub last_note: Option<String>,
}

/* --------------------------- 后台循环（桌面端） --------------------------- */

/// 启动调度循环：随应用启动，退出时（`AppState.quitting` 置位）自行结束。
///
/// 只做节拍与退避，判断与提交都在 `flow::scheduler_pass` 里，便于单独测试纯逻辑。
#[cfg(feature = "desktop")]
pub fn start(app: tauri::AppHandle) {
    use crate::logging;
    use crate::AppState;
    use tauri::Manager;

    tauri::async_runtime::spawn(async move {
        let state = app.state::<AppState>();
        state.recurrence.mark_scheduler_running(true);
        logging::info(
            "recurrence",
            format!("本机调度器已启动，每 {BASE_INTERVAL_SECS} 秒检查一次到期计划"),
        );
        loop {
            if state.quitting.load(std::sync::atomic::Ordering::SeqCst) {
                break;
            }
            let report = crate::recurrence::flow::scheduler_pass(&state).await;
            let checked_at_ms = crate::storage::now_ms();
            let failures = state.recurrence.record_pass(&report, checked_at_ms);
            let delay = if report.retryable {
                retry_delay_secs(failures)
            } else {
                BASE_INTERVAL_SECS
            };
            state
                .recurrence
                .set_next_check(checked_at_ms.saturating_add(delay as i64 * 1000));
            tokio::time::sleep(std::time::Duration::from_secs(delay)).await;
        }
        state.recurrence.mark_scheduler_running(false);
        logging::info("recurrence", "本机调度器已停止");
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn temp_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("todo-sched-{tag}-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).expect("创建临时目录");
        dir
    }

    fn plan(
        executor_kind: &str,
        executor_id: Option<&str>,
        status: &str,
        next_due_ms: Option<i64>,
    ) -> PlanSnapshot {
        PlanSnapshot {
            plan_id: "plan-1".to_string(),
            workspace_id: "ws-1".to_string(),
            status: status.to_string(),
            executor_kind: executor_kind.to_string(),
            executor_id: executor_id.map(str::to_string),
            next_due_ms,
            count_used: 0,
            source_kind: "inline".to_string(),
            source_id: None,
            definition: None,
        }
    }

    fn clock_ok() -> ClockGuard {
        ClockGuard {
            rolled_back: false,
            drift_ms: 0,
        }
    }

    #[test]
    fn trigger_key_uses_scheduled_prefix() {
        assert_eq!(scheduled_trigger_key(1_700_000_000_000), "sched:1700000000000");
        // 与手动轮次的 manual: / req: 键互不冲突。
        assert!(!scheduled_trigger_key(1).starts_with("manual:"));
    }

    #[test]
    fn parse_plans_reads_control_fields() {
        let body = json!({
            "workspace_id": "ws-1",
            "plans": [
                {
                    "plan": { "plan_id": "plan-a", "name": "早报", "cron": "0 9 * * *" },
                    "status": "active",
                    "executor_kind": "device",
                    "executor_id": "win-1",
                    "next_due_ms": 1_700_000_000_000_i64,
                    "count_used": 3
                },
                { "plan": { "plan_id": "plan-b" } }
            ]
        });
        let plans = parse_plans("ws-1", &body).expect("应能解析");
        assert_eq!(plans.len(), 2);
        assert_eq!(plans[0].plan_id, "plan-a");
        assert_eq!(plans[0].workspace_id, "ws-1");
        assert_eq!(plans[0].executor_kind, "device");
        assert_eq!(plans[0].executor_id.as_deref(), Some("win-1"));
        assert_eq!(plans[0].next_due_ms, Some(1_700_000_000_000));
        assert_eq!(plans[0].count_used, 3);
        // 缺字段时回落默认值：状态按 active、执行方按 server，不会被误当成到期任务。
        assert_eq!(plans[1].status, "active");
        assert_eq!(plans[1].executor_kind, "server");
        assert_eq!(plans[1].next_due_ms, None);
    }

    #[test]
    fn parse_plans_tolerates_float_timestamps() {
        // 服务端把时间写进 op 时是 float，直接按 i64 反序列化会失败。
        let body = json!({
            "plans": [{
                "plan": { "plan_id": "plan-a" },
                "executor_kind": "device",
                "executor_id": "win-1",
                "next_due_ms": 1_700_000_000_000.0_f64,
                "count_used": 2.0_f64
            }]
        });
        let plans = parse_plans("ws-1", &body).expect("浮点时间戳也应能解析");
        assert_eq!(plans[0].next_due_ms, Some(1_700_000_000_000));
        assert_eq!(plans[0].count_used, 2);
    }

    #[test]
    fn parse_plans_rejects_missing_plans_array() {
        let error = parse_plans("ws-1", &json!({ "workspace_id": "ws-1" })).expect_err("应拒绝");
        assert_eq!(error.code(), "scheduler_invalid_response");
        let error = parse_plans("ws-1", &json!({ "plans": [{}] })).expect_err("应拒绝");
        assert_eq!(error.code(), "scheduler_invalid_response");
    }

    #[test]
    fn parse_submit_receipt_reads_created_run() {
        let receipt = parse_submit_receipt(&json!({
            "plan_id": "plan-1",
            "run_id": "run-1",
            "root_task_id": "task-1",
            "created": true,
            "status": "submitted",
            "count_used": 4,
            "next_due_ms": 1_700_000_060_000_i64
        }));
        assert_eq!(receipt.run_id.as_deref(), Some("run-1"));
        assert_eq!(receipt.root_task_id.as_deref(), Some("task-1"));
        assert!(receipt.created);
        assert_eq!(receipt.count_used, Some(4));
        assert_eq!(receipt.next_due_ms, Some(1_700_000_060_000));
    }

    #[test]
    fn parse_submit_receipt_handles_idempotent_replay() {
        // 同一 trigger_key 重试：服务端只回原轮次，没有 next_due_ms。
        let receipt = parse_submit_receipt(&json!({
            "plan_id": "plan-1",
            "run_id": "run-1",
            "root_task_id": "task-1",
            "created": false
        }));
        assert!(!receipt.created);
        assert_eq!(receipt.next_due_ms, None);
    }

    #[test]
    fn skips_plan_executed_by_server() {
        let target = plan("server", None, "active", Some(1_000));
        let decision = decide_submit(
            &target,
            "win-1",
            2_000,
            clock_ok(),
            &SchedulerCheckpoint::new(),
        );
        match decision {
            Decision::Skip { reason, detail } => {
                assert_eq!(reason, SkipReason::NotDeviceExecutor);
                assert_eq!(reason.code(), "scheduler_not_device_executor");
                assert!(detail.contains("server"));
            }
            other => panic!("应跳过服务器执行的计划，实际 {other:?}"),
        }
    }

    #[test]
    fn skips_plan_executed_by_other_device() {
        let target = plan("device", Some("win-2"), "active", Some(1_000));
        let decision = decide_submit(
            &target,
            "win-1",
            2_000,
            clock_ok(),
            &SchedulerCheckpoint::new(),
        );
        match decision {
            Decision::Skip { reason, detail } => {
                assert_eq!(reason, SkipReason::OtherDevice);
                assert_eq!(reason.code(), "scheduler_other_device");
                assert!(detail.contains("win-2"));
            }
            other => panic!("应跳过其它设备的计划，实际 {other:?}"),
        }
    }

    #[test]
    fn skips_device_plan_without_executor_id() {
        let target = plan("device", None, "active", Some(1_000));
        let decision = decide_submit(
            &target,
            "win-1",
            2_000,
            clock_ok(),
            &SchedulerCheckpoint::new(),
        );
        assert_eq!(
            decision,
            Decision::Skip {
                reason: SkipReason::NoExecutor,
                detail: "计划没有绑定执行设备".to_string()
            }
        );
    }

    #[test]
    fn skips_inactive_plan() {
        for status in ["paused", "pause_requested", "exhausted", "blocked", "transferring"] {
            let target = plan("device", Some("win-1"), status, Some(1_000));
            let decision = decide_submit(
                &target,
                "win-1",
                2_000,
                clock_ok(),
                &SchedulerCheckpoint::new(),
            );
            match decision {
                Decision::Skip { reason, detail } => {
                    assert_eq!(reason, SkipReason::NotActive, "{status} 应判为非激活");
                    assert_eq!(reason.code(), "scheduler_not_active");
                    assert!(detail.contains(status), "细节应带上真实状态：{detail}");
                }
                other => panic!("{status} 计划不该提交，实际 {other:?}"),
            }
        }
    }

    #[test]
    fn skips_plan_before_due_time() {
        let target = plan("device", Some("win-1"), "active", Some(5_000));
        let decision = decide_submit(
            &target,
            "win-1",
            1_000,
            clock_ok(),
            &SchedulerCheckpoint::new(),
        );
        match decision {
            Decision::Skip { reason, detail } => {
                assert_eq!(reason, SkipReason::NotDue);
                assert_eq!(reason.code(), "scheduler_not_due");
                assert!(detail.contains("5000"));
            }
            other => panic!("未到点不该提交，实际 {other:?}"),
        }
    }

    #[test]
    fn skips_plan_without_next_due() {
        let target = plan("device", Some("win-1"), "active", None);
        let decision = decide_submit(
            &target,
            "win-1",
            1_000,
            clock_ok(),
            &SchedulerCheckpoint::new(),
        );
        match decision {
            Decision::Skip { reason, .. } => assert_eq!(reason, SkipReason::NotDue),
            other => panic!("没有触发时刻不该提交，实际 {other:?}"),
        }
    }

    #[test]
    fn submits_due_plan_with_server_due_key() {
        let target = plan("device", Some("win-1"), "active", Some(1_000));
        let decision = decide_submit(
            &target,
            "win-1",
            1_000,
            clock_ok(),
            &SchedulerCheckpoint::new(),
        );
        assert_eq!(
            decision,
            Decision::Submit {
                trigger_key: "sched:1000".to_string()
            }
        );
    }

    #[test]
    fn skips_already_submitted_trigger() {
        let target = plan("device", Some("win-1"), "active", Some(1_000));
        let mut checkpoint = SchedulerCheckpoint::new();
        checkpoint
            .submitted
            .insert("sched:1000".to_string(), 1_000);
        let decision = decide_submit(&target, "win-1", 2_000, clock_ok(), &checkpoint);
        match decision {
            Decision::Skip { reason, detail } => {
                assert_eq!(reason, SkipReason::AlreadySubmitted);
                assert_eq!(reason.code(), "scheduler_already_submitted");
                assert!(detail.contains("sched:1000"));
            }
            other => panic!("重复触发点不该提交，实际 {other:?}"),
        }
    }

    #[test]
    fn skips_trigger_point_with_candidate_draft() {
        let target = plan("device", Some("win-1"), "active", Some(1_000));
        let mut checkpoint = SchedulerCheckpoint::new();
        let mut status = CandidateStatus::generated("plan-1", 1_000, 2, None);
        status.outcome = CANDIDATE_OUTCOME_DRAFT.to_string();
        status.code = Some("candidate_conflict".to_string());
        status.draft = Some(CandidateDraft {
            trigger_key: "sched:1000".to_string(),
            candidate_revision: None,
            candidates: serde_json::json!({ "schema_version": 1, "root_id": "n0", "nodes": [] }),
            id_map: BTreeMap::from([("n0".to_string(), "cand-a".to_string())]),
            created_at_ms: 1_000,
        });
        checkpoint.record_candidate(status);

        let decision = decide_submit(&target, "win-1", 2_000, clock_ok(), &checkpoint);
        match decision {
            Decision::Skip { reason, detail } => {
                assert_eq!(reason, SkipReason::DraftPending);
                assert_eq!(reason.code(), "scheduler_candidate_draft_pending");
                assert!(detail.contains("sched:1000"));
            }
            other => panic!("草稿未处理时不该自动重试，实际 {other:?}"),
        }

        // 草稿对应的是旧触发点：下一个触发点仍然正常提交。
        let later = plan("device", Some("win-1"), "active", Some(9_000));
        assert_eq!(
            decide_submit(&later, "win-1", 10_000, clock_ok(), &checkpoint),
            Decision::Submit {
                trigger_key: "sched:9000".to_string()
            }
        );
    }

    #[test]
    fn clock_rollback_blocks_submission() {
        let target = plan("device", Some("win-1"), "active", Some(1_000));
        // 上次检查在 10 分钟后，说明本机时钟被回拨。
        let clock = check_clock(1_000, 601_000);
        assert!(clock.rolled_back);
        assert_eq!(clock.drift_ms, 600_000);
        let decision = decide_submit(&target, "win-1", 1_000, clock, &SchedulerCheckpoint::new());
        match decision {
            Decision::Skip { reason, detail } => {
                assert_eq!(reason, SkipReason::ClockRollback);
                assert_eq!(reason.code(), "scheduler_clock_rollback");
                assert!(detail.contains("秒"));
            }
            other => panic!("时钟回跳时不该提交，实际 {other:?}"),
        }
    }

    #[test]
    fn clock_small_skew_is_tolerated() {
        // 比上次检查早 30 秒属于正常校时抖动，不拦。
        let clock = check_clock(970_000, 1_000_000);
        assert!(!clock.rolled_back);
        // 没有历史检查时刻时不做回跳判断。
        let clock = check_clock(1_000, 0);
        assert!(!clock.rolled_back);
    }

    #[test]
    fn record_submit_updates_cache_and_trigger() {
        let target = plan("device", Some("win-1"), "active", Some(1_000));
        let mut checkpoint = SchedulerCheckpoint::new();
        checkpoint.note_check(1_500);
        let receipt = SubmitReceipt {
            run_id: Some("run-1".to_string()),
            root_task_id: Some("task-1".to_string()),
            created: true,
            count_used: Some(7),
            next_due_ms: Some(2_000),
        };
        checkpoint.record_submit(&target, "sched:1000", &receipt, 1_600);

        assert!(checkpoint.submitted_trigger("sched:1000"));
        assert!(!checkpoint.submitted_trigger("sched:2000"));
        assert_eq!(checkpoint.last_check_ms, 1_500);
        let last = checkpoint.last_submit.as_ref().expect("应记录最近提交");
        assert_eq!(last.plan_id, "plan-1");
        assert_eq!(last.trigger_key, "sched:1000");
        assert_eq!(last.next_due_ms, Some(2_000));
        assert_eq!(last.run_id.as_deref(), Some("run-1"));
        let cached = checkpoint.plans.get("plan-1").expect("应写回计划缓存");
        assert_eq!(cached.next_due_ms, Some(2_000));
        assert_eq!(cached.count_used, 7);
        assert_eq!(cached.workspace_id, "ws-1");

        // 服务端给出新触发点后，同一计划应再次可提交。
        let next = plan("device", Some("win-1"), "active", Some(2_000));
        assert_eq!(
            decide_submit(&next, "win-1", 2_000, clock_ok(), &checkpoint),
            Decision::Submit {
                trigger_key: "sched:2000".to_string()
            }
        );
    }

    #[test]
    fn record_submit_keeps_plan_count_when_receipt_omits_it() {
        let mut target = plan("device", Some("win-1"), "active", Some(1_000));
        target.count_used = 5;
        let receipt = SubmitReceipt {
            created: false,
            ..Default::default()
        };
        let mut checkpoint = SchedulerCheckpoint::new();
        checkpoint.record_submit(&target, "sched:1000", &receipt, 1_600);
        let cached = checkpoint.plans.get("plan-1").expect("应写回计划缓存");
        assert_eq!(cached.count_used, 5);
        assert_eq!(cached.next_due_ms, None);
    }

    #[test]
    fn checkpoint_trims_old_triggers() {
        let mut checkpoint = SchedulerCheckpoint::new();
        for index in 0..(MAX_TRACKED_TRIGGERS + 10) {
            checkpoint
                .submitted
                .insert(format!("sched:{index}"), index as i64);
        }
        let target = plan("device", Some("win-1"), "active", Some(1_000));
        checkpoint.record_submit(&target, "sched:latest", &SubmitReceipt::default(), 9_999);
        assert_eq!(checkpoint.submitted.len(), MAX_TRACKED_TRIGGERS);
        // 最旧的被裁掉，最新的保留。
        assert!(!checkpoint.submitted.contains_key("sched:0"));
        assert!(checkpoint.submitted.contains_key("sched:latest"));
    }

    #[test]
    fn checkpoint_roundtrips_through_disk() {
        let dir = temp_dir("roundtrip");
        let mut checkpoint = SchedulerCheckpoint::new();
        let target = plan("device", Some("win-1"), "active", Some(1_000));
        let receipt = SubmitReceipt {
            run_id: Some("run-1".to_string()),
            created: true,
            count_used: Some(1),
            next_due_ms: Some(2_000),
            ..Default::default()
        };
        checkpoint.note_check(1_500);
        checkpoint.record_submit(&target, "sched:1000", &receipt, 1_600);
        checkpoint.save(&dir).expect("应能写入");

        let loaded = SchedulerCheckpoint::load(&dir).expect("应能读回");
        assert_eq!(loaded, checkpoint);
        assert_eq!(loaded.version, CHECKPOINT_VERSION);
        assert!(loaded.submitted_trigger("sched:1000"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn checkpoint_missing_file_is_empty() {
        let dir = temp_dir("missing");
        let loaded = SchedulerCheckpoint::load(&dir).expect("缺文件应返回空检查点");
        assert!(loaded.submitted.is_empty());
        assert!(loaded.last_submit.is_none());
        assert_eq!(loaded.last_check_ms, 0);
        // 空检查点也按当前版本构造，首次保存后不会因版本不符被自己拒绝。
        assert_eq!(loaded.version, CHECKPOINT_VERSION);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn checkpoint_rejects_unknown_version() {
        let dir = temp_dir("version");
        std::fs::write(
            checkpoint_path(&dir),
            json!({ "version": 99, "last_check_ms": 1 }).to_string(),
        )
        .expect("写入测试文件");
        let error = SchedulerCheckpoint::load(&dir).expect_err("应拒绝未知版本");
        assert_eq!(error.code(), "scheduler_checkpoint_version");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn checkpoint_rejects_malformed_file() {
        let dir = temp_dir("malformed");
        std::fs::write(checkpoint_path(&dir), "{ not json").expect("写入测试文件");
        let error = SchedulerCheckpoint::load(&dir).expect_err("应拒绝损坏文件");
        assert_eq!(error.code(), "scheduler_checkpoint_malformed");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn note_check_never_moves_watermark_backwards() {
        let mut checkpoint = SchedulerCheckpoint::new();
        checkpoint.note_check(5_000);
        checkpoint.note_check(1_000);
        assert_eq!(checkpoint.last_check_ms, 5_000);
    }

    #[test]
    fn retry_delay_grows_and_caps() {
        assert_eq!(retry_delay_secs(0), BASE_INTERVAL_SECS);
        assert_eq!(retry_delay_secs(1), 45);
        assert_eq!(retry_delay_secs(2), 90);
        assert_eq!(retry_delay_secs(3), 180);
        assert_eq!(retry_delay_secs(4), 360);
        assert_eq!(retry_delay_secs(5), MAX_INTERVAL_SECS);
        assert_eq!(retry_delay_secs(50), MAX_INTERVAL_SECS);
    }

    #[test]
    fn fatal_codes_are_not_retryable() {
        for code in [
            "plan_executor_unavailable",
            "transfer_in_progress",
            "plan_paused",
            "plan_exhausted",
            "plan_not_runnable",
            "device_key_missing",
            "invalid_signature",
        ] {
            assert_eq!(
                classify_failure(409, code, false),
                FailureClass::Fatal,
                "{code} 不应重试"
            );
        }
    }

    #[test]
    fn network_and_server_errors_are_retryable() {
        assert_eq!(
            classify_failure(0, "network_error", true),
            FailureClass::Retryable
        );
        assert_eq!(
            classify_failure(503, "internal_error", false),
            FailureClass::Retryable
        );
        assert_eq!(classify_failure(429, "rate_limited", false), FailureClass::Retryable);
        // 证明过期：换新证明可用同一触发键重试一次。
        assert_eq!(
            classify_failure(401, "invalid_proof", false),
            FailureClass::Retryable
        );
        // 未知 4xx 视为业务拒绝，记下来并跳过本轮。
        assert_eq!(
            classify_failure(400, "unknown_code", false),
            FailureClass::Fatal
        );
    }

    #[test]
    fn skip_reasons_have_distinct_codes_and_chinese_labels() {
        let reasons = [
            SkipReason::ClockRollback,
            SkipReason::NotDeviceExecutor,
            SkipReason::NoExecutor,
            SkipReason::OtherDevice,
            SkipReason::NotActive,
            SkipReason::NotDue,
            SkipReason::AlreadySubmitted,
        ];
        let mut codes = std::collections::HashSet::new();
        for reason in reasons {
            assert!(codes.insert(reason.code()), "错误码不能重复：{}", reason.code());
            assert!(
                reason.label().chars().any(|ch| ch as u32 > 0x2e80),
                "{} 应有中文说明",
                reason.code()
            );
        }
    }

    #[test]
    fn pass_report_serializes_in_camel_case() {
        let mut report = PassReport::new("submitted", "已提交 1 个触发点");
        report.submitted = 1;
        report.last_plan_id = Some("plan-1".to_string());
        report.last_trigger_key = Some("sched:1000".to_string());
        let text = serde_json::to_string(&report).expect("应能序列化");
        assert!(text.contains("\"lastPlanId\":\"plan-1\""));
        assert!(text.contains("\"lastTriggerKey\":\"sched:1000\""));
    }

    #[test]
    fn checkpoint_records_candidate_status_round_trip() {
        let dir = temp_dir("candidate-roundtrip");
        let mut checkpoint = SchedulerCheckpoint::new();
        let mut status = CandidateStatus::generated("plan-1", 1_000, 3, Some(2));
        status.outcome = CANDIDATE_OUTCOME_ACCEPTED.to_string();
        status.message = "服务端已受理候选（3 个节点）".to_string();
        checkpoint.record_candidate(status);
        checkpoint.save(&dir).expect("应能写入检查点");

        let loaded = SchedulerCheckpoint::load(&dir).expect("应能读回检查点");
        let status = loaded.candidate_status("plan-1").expect("应有候选记录");
        assert!(status.generated);
        assert_eq!(status.outcome, CANDIDATE_OUTCOME_ACCEPTED);
        assert_eq!(status.node_count, 3);
        assert_eq!(status.revision, Some(2));
        assert_eq!(status.code, None);
        // 界面按 camelCase 读字段。
        let text = serde_json::to_string(status).expect("应能序列化");
        assert!(text.contains("\"nodeCount\":3"));
        assert!(text.contains("\"generatedAtMs\":1000"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn checkpoint_keeps_only_latest_candidate_per_plan() {
        let mut checkpoint = SchedulerCheckpoint::new();
        checkpoint.record_candidate(CandidateStatus::failed(
            "plan-1",
            1,
            "candidate_invalid",
            "第一次失败",
        ));
        checkpoint.record_candidate(CandidateStatus::generated("plan-1", 2, 4, None));
        let status = checkpoint.candidate_status("plan-1").expect("应有候选记录");
        assert!(status.generated);
        assert_eq!(status.node_count, 4);
        assert_eq!(checkpoint.candidates.len(), 1);
    }

    #[test]
    fn checkpoint_trims_candidate_history() {
        let mut checkpoint = SchedulerCheckpoint::new();
        for index in 0..=MAX_TRACKED_CANDIDATES {
            let mut status = CandidateStatus::generated(
                &format!("plan-{index}"),
                index as i64,
                1,
                None,
            );
            status.outcome = CANDIDATE_OUTCOME_ACCEPTED.to_string();
            checkpoint.record_candidate(status);
        }
        assert_eq!(checkpoint.candidates.len(), MAX_TRACKED_CANDIDATES);
        assert!(checkpoint.candidate_status("plan-0").is_none(), "最旧的记录先被淘汰");
        assert!(
            checkpoint
                .candidate_status(&format!("plan-{MAX_TRACKED_CANDIDATES}"))
                .is_some(),
            "最新记录必须保留"
        );
    }

    #[test]
    fn candidate_draft_keeps_tree_and_marks_conflict() {
        let mut checkpoint = SchedulerCheckpoint::new();
        let mut status = CandidateStatus::generated("plan-1", 2_000, 2, None);
        status.outcome = CANDIDATE_OUTCOME_DRAFT.to_string();
        status.code = Some("candidate_conflict".to_string());
        status.message = "离线候选 ID 冲突或已被占用（candidate_conflict）".to_string();
        status.draft = Some(CandidateDraft {
            trigger_key: "manual:req-1".to_string(),
            candidate_revision: None,
            candidates: serde_json::json!({
                "schema_version": 1,
                "root_id": "n0",
                "nodes": [
                    { "node_id": "n0", "parent_node_id": null, "kind": "task", "title": "根" }
                ]
            }),
            id_map: BTreeMap::from([("n0".to_string(), "cand-a".to_string())]),
            created_at_ms: 2_100,
        });
        checkpoint.record_candidate(status);
        let status = checkpoint.candidate_status("plan-1").expect("应有草稿记录");
        assert!(status.is_draft());
        let draft = status.draft.as_ref().expect("草稿必须保留");
        assert_eq!(draft.id_map.len(), 1);
        assert_eq!(draft.trigger_key, "manual:req-1");
        assert_eq!(draft.candidates["root_id"], "n0");
    }

    #[test]
    fn candidate_failure_keeps_code_and_has_no_draft() {
        let status = CandidateStatus::failed(
            "plan-1",
            5_000,
            "candidate_invalid",
            "节点 n1 引用了不存在的父节点",
        );
        assert!(!status.generated);
        assert_eq!(status.code.as_deref(), Some("candidate_invalid"));
        assert_eq!(status.node_count, 0);
        assert!(status.draft.is_none());
        assert!(!status.is_draft());
    }
}
