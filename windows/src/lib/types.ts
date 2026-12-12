export type Priority = 'high' | 'mid' | 'low';
export type TaskStatus = 'todo' | 'done';
export type Source = 'human' | 'ai' | 'import';
export type DrawerTab = 'detail' | 'history';
export type MainView = 'today' | 'calendar' | 'stats' | 'recurrence';
export type SyncStatus =
  | 'signed_out'
  | 'syncing'
  | 'synced'
  | 'offline'
  | 'retrying'
  | 'auth_required';
export type Theme = 'light' | 'dark';
export type Density = 'comfortable' | 'compact';
/** 统计视图的时间范围：本周 / 本月 / 近 30 天 / 全部。 */
export type StatsRange = 'week' | 'month' | '30d' | 'all';

export type TaskField =
  | 'title'
  | 'notes'
  | 'startAt'
  | 'dueAt'
  | 'remindAt'
  | 'priority'
  | 'status'
  | 'listId'
  | 'categoryIds'
  | 'tagIds';

export interface Subtask {
  id: string;
  text: string;
  done: boolean;
  /** 父任务内的位置；缺省时按数组下标排序（旧数据兜底）。 */
  order?: number;
}

export interface Task {
  id: string;
  title: string;
  notes: string;
  /** 开始时间；创建任务时默认为创建当天的时间。 */
  startAt: string | null;
  dueAt: string | null;
  remindAt: string | null;
  priority: Priority;
  status: TaskStatus;
  listId: string;
  /** 系统级分类（标签体系里的 kind=category 项）；至少一个。 */
  categoryIds: string[];
  tagIds: string[];
  subtasks: Subtask[];
  source: Source;
  createdAt: string;
  completedAt: string | null;
  order: number;
  model?: string;
  // 复杂任务树字段：与 Rust `Task` 的 serde 输出同名（snake_case），
  // 全部可选——旧数据、浏览器演示数据缺这些字段时按「根任务 + 分支启用」处理。
  /** 原始父引用（LWW 胜出值）。 */
  parent_task_id?: string | null;
  /** 树投影后的有效父任务 ID；根任务为 null。 */
  parent_id?: string | null;
  /** 父边裁决：ok / self / missing / tombstoned / cross_workspace / cycle。 */
  parent_status?: string | null;
  /** 节点自身分支开关。 */
  branch_enabled?: boolean;
  /** 自身与祖先开关的组合结果；列表与提醒按它过滤。 */
  effective_enabled?: boolean;
  /** 同级位置，缺省回退 `order`。 */
  branch_order?: number;
  /** 任务级默认视图：list / graph / null。 */
  branch_view_default?: 'list' | 'graph' | null;
  /** 负责人（工作区成员 ID）。 */
  assignee_id?: string | null;
  /** 来源轮次 ID（重演执行命令写入）。 */
  recurrence_run_id?: string | null;
  /** 启用的直接子项中已完成的数量。 */
  progress_done?: number;
  /** 启用的直接子项总数（关闭的子分支不计入分母）。 */
  progress_total?: number;
}

export interface Workspace {
  id: string;
  name: string;
}

export interface TodoList {
  id: string;
  name: string;
  color: string;
  smart?: boolean;
}

export interface Tag {
  id: string;
  name: string;
  /** `category` = 由清单派生的系统级分类；`tag` = 用户附加标签。 */
  kind: 'category' | 'tag';
  color?: string | null;
  bg: string;
  fg: string;
  order: number;
  showInSidebar?: boolean;
}

export type Role = 'owner' | 'editor' | 'viewer';

export interface Member {
  id: string;
  name: string;
  initial: string;
  color: string;
  role: Role;
  email: string;
  workspaceId?: string;
}

export type DiffKind = 'change' | 'add' | 'remove' | 'set' | 'snapshot';

export interface HistoryDiff {
  kind: DiffKind;
  field: string;
  oldText?: string;
  newText?: string;
  /** 前缀文本，例如 `__tag += `、`priority: ` */
  text?: string;
}

export interface HistoryOp {
  id: string;
  taskId: string;
  taskTitle: string;
  at: number;
  timeLabel: string;
  actor: string;
  source: Source;
  action: string;
  field?: TaskField | 'create' | 'subtask';
  oldValue?: unknown;
  newValue?: unknown;
  diff?: HistoryDiff;
  model?: string;
  undoable?: boolean;
  undone?: boolean;
  system?: boolean;
}

export interface TaskGroup {
  key: 'today' | 'upcoming' | 'done' | 'search';
  title: string;
  tasks: Task[];
}

export interface FloatingStickyState {
  id: string;
  focusTaskId?: string;
}

export interface ToastMessage {
  id: number;
  message: string;
  tone: 'ok' | 'error' | 'info';
  actionLabel?: string;
  onAction?: () => void;
}

export interface ContextMenuState {
  x: number;
  y: number;
  taskId: string;
}

export interface Settings {
  theme: Theme;
  density: Density;
  /** 便利贴底色透明度，整数百分比 0–100。 */
  stickyOpacity: number;
  notifications: boolean;
  reminderLead: number;
  dndEnabled: boolean;
  /** 免打扰开始时间，`HH:mm`。 */
  dndStart: string;
  /** 免打扰结束时间，`HH:mm`。 */
  dndEnd: string;
  /** 关闭主窗口时隐藏到托盘。 */
  closeToTray: boolean;
  /** 开机自启。 */
  autoStart: boolean;
  defaultPriority: Priority;
  confirmDelete: boolean;
  autoArchive: boolean;
  syncInterval: number;
  serverUrl: string;
  aiEnabled: boolean;
  aiEndpoint: string;
  aiModel: string;
  aiConfirmThreshold: number;
  /** AI 召回条数：按说法筛出的相关任务最多带多少条进上下文。 */
  aiRecallLimit: number;
  /** 允许 AI 修改完成状态与删除任务。 */
  aiAllowDestructive: boolean;
  /** 允许在 AI 助手中附加图片。 */
  aiImageInput: boolean;
  /** 接收 dsh 通道的服务端通知与提醒（需登录）。 */
  pushEnabled: boolean;
  /** 剪贴板双向同步，默认关闭。 */
  clipEnabled: boolean;
}

export interface AiPlanItem {
  title: string;
  notes: string;
  priority: Priority;
  listId: string;
  dueAt: string | null;
  subtasks: string[];
  tagIds: string[];
}

export interface AiPlanResponse {
  tasks: AiPlanItem[];
  warnings: string[];
}

/** AI 意图操作：创建、修改字段、子任务、标签、状态、删除。 */
export type AiOperation =
  | {
      op: 'create_task';
      tempId: string;
      title: string;
      notes: string;
      priority: Priority;
      listId: string;
      dueAt: string | null;
      tagIds: string[];
      subtasks: string[];
    }
  | {
      op: 'update_fields';
      taskId: string;
      patch: Record<string, unknown>;
      clearFields: string[];
    }
  | { op: 'add_subtasks'; taskId: string; subtasks: string[] }
  | { op: 'set_subtask_done'; taskId: string; subtaskId: string; done: boolean }
  | { op: 'add_tags' | 'remove_tags'; taskId: string; tagIds: string[] }
  | { op: 'set_status'; taskId: string; status: TaskStatus }
  | { op: 'delete_task'; taskId: string };

export interface AiIntentResponse {
  intentVersion: number;
  reply: string;
  operations: AiOperation[];
  warnings: string[];
}

export interface AiApplyResult {
  opIds: string[];
  affectedTaskIds: string[];
}

export interface Projection {
  activeWorkspaceId: string;
  currentUserId: string;
  workspaces: Workspace[];
  members: Member[];
  lists: TodoList[];
  tags: Tag[];
  tasks: Task[];
  history: HistoryOp[];
}

export interface BootstrapResponse {
  projection: Projection;
  settings: Settings;
  aiKeyConfigured: boolean;
  deviceId: string;
  sync: SyncStateDto;
}

export interface SyncAccount {
  serverUrl: string;
  userId: string;
  username: string;
  displayName: string;
}

export interface SyncStateDto {
  status: SyncStatus;
  account: SyncAccount | null;
  pendingCount: number;
  rejectedCount: number;
  lastSyncedAt: number | null;
  lastError: string | null;
  cursor: number;
}

export interface SyncNoticeDto {
  kind: 'clock_skew' | 'permission' | 'auth' | 'error';
  code: string;
  message: string;
  retryable: boolean;
  at: number;
}

/** dsh 推送/剪贴板通道状态。 */
export interface DshStatus {
  enabled: boolean;
  signedIn: boolean;
  mqttEnabled: boolean;
  mqttConnected: boolean;
  /** MQTT 不可用，已降级为定时 HTTP 轮询。 */
  degraded: boolean;
  deviceId: string | null;
  lastPullAt: number | null;
  lastClipSentAt: number | null;
  lastClipReceivedAt: number | null;
  lastError: string | null;
}

/**
 * AI 页面剪贴板暂存的进入结果（Rust `StashOutcome`）。
 *
 * - `isolated`：原内容已暂存、剪贴板已清空
 * - `empty`：本来就没内容，记下状态但不需要还原
 * - `unavailable`：读不到或清不掉，已放弃隔离，原内容未被动过
 */
export type ClipboardStashOutcome =
  | { status: 'isolated' }
  | { status: 'empty' }
  | { status: 'unavailable' };

/** 点击通知后要求前端定位任务。 */export interface OpenTaskPayload {
  taskId: string | null;
  workspaceId: string | null;
}

export interface AuthResult {
  account: SyncAccount;
  backupPath: string | null;
  sync: SyncStateDto;
}

export interface SyncPreflight {
  localOpCount: number;
  backupDir: string;
}

export interface AuthRegisterInput {
  serverUrl: string;
  username: string;
  password: string;
  email?: string;
  displayName?: string;
  workspaceName?: string;
  inviteCode?: string;
}

/* ---------- 重演计划（设备执行） ---------- */

/** 计划状态，与服务端 `recurrence_control.status` 一一对应。 */
export type RecurrencePlanStatus =
  | 'active'
  | 'pause_requested'
  | 'paused'
  | 'exhausted'
  | 'blocked'
  | 'transferring';

/** 唯一执行方：服务器或某台指定客户端设备。 */
export type ExecutorKind = 'server' | 'device';

/**
 * `GET /v1/recurrence/plans` 的单条计划。
 *
 * 字段是服务端原样的 snake_case：这是 HTTP 返回值，不是 op 投影，
 * 前端不改写也不缓存为权威状态。
 */
export interface RecurrencePlan {
  plan: {
    plan_id: string;
    workspace_id: string;
    name: string;
    source_kind: string;
    source_id: string | null;
    list_id: string;
    mount_task_id: string | null;
    trigger: 'manual' | 'cron';
    cron: string | null;
    timezone: string | null;
    /** `-1` 表示不限额。 */
    count_limit: number;
    until_at: string | null;
    skip_if_running: boolean;
    executor_kind: ExecutorKind;
    executor_id: string | null;
    revision: number;
  };
  status: RecurrencePlanStatus;
  status_reason: string | null;
  executor_kind: ExecutorKind;
  executor_id: string | null;
  executor_epoch: number;
  next_due_ms: number | null;
  count_used: number;
  runs: number;
  paused_at_ms: number | null;
  resumed_at_ms: number | null;
  pending_executor_kind: ExecutorKind | null;
  pending_executor_id: string | null;
}

export interface RecurrencePlanList {
  workspace_id: string;
  plans: RecurrencePlan[];
}

/** `GET /v1/recurrence/plans/{id}/runs` 的单轮（新的在前）。 */
export interface RecurrenceRun {
  run_id: string;
  plan_id: string;
  trigger_kind: string;
  trigger_key: string;
  scheduled_at_ms: number;
  source_revision: number;
  root_task_id: string | null;
  status: string | null;
  submitted_at: string | null;
}

export interface RecurrenceRunList {
  plan_id: string;
  runs: RecurrenceRun[];
}

/**
 * 候选 ID 冲突时留存的失败草稿（存在本地检查点，不自动重试）。
 *
 * 草稿保留候选树与 ID 映射以便人工排查；界面只展示摘要，不把整棵树铺开。
 */
export interface RecurrenceCandidateDraft {
  triggerKey: string;
  candidateRevision: number | null;
  candidates: unknown;
  idMap: Record<string, string>;
  createdAtMs: number;
}

/** 某计划最近一次本地候选结果（设备执行前在本地展开的任务树）。 */
export interface RecurrenceCandidateStatus {
  planId: string;
  generatedAtMs: number;
  /** 本地结构校验是否通过（候选树是否生成成功）。 */
  generated: boolean;
  /** 候选节点数；生成失败时为 0。 */
  nodeCount: number;
  /** 模板来源的模板修订；内联与快照来源为 null。 */
  revision: number | null;
  /** accepted（已受理）/ rejected（被拒）/ draft（ID 冲突，留作草稿）。 */
  outcome: 'accepted' | 'rejected' | 'draft' | string;
  /** 可识别错误码，例如 candidate_invalid / revision_conflict。 */
  code: string | null;
  message: string;
  draft: RecurrenceCandidateDraft | null;
}

export interface RecurrenceCandidateStatusList {
  plans: RecurrenceCandidateStatus[];
}

/** 本机设备身份与密钥状态。 */
export interface DeviceKeyInfo {
  signedIn: boolean;
  /** 本机在服务端注册的 device_id（与推送通道共用同一身份）。 */
  deviceId: string | null;
  /** 本地密钥文件里记录的 device_id；与 deviceId 不同说明需要重新登记。 */
  keyDeviceId: string | null;
  publicKey: string | null;
  /** 公钥是否已在当前账号下登记。 */
  registered: boolean;
  proofExpiresAtMs: number | null;
  /** 本机定时调度的运行状态；更早版本的 Rust 端不返回该字段。 */
  scheduler?: SchedulerStatusView | null;
}

/** 本机调度器状态（由 Rust 后台循环写入，进程重启后从空开始）。 */
export interface SchedulerStatusView {
  /** 调度循环是否在运行。 */
  running: boolean;
  /** 上次检查时刻（UTC 毫秒）。 */
  lastCheckMs: number | null;
  /** 上次结果码：submitted / idle / rejected / network_error / auth_required 等。 */
  lastResultCode: string | null;
  /** 上次结果的中文说明。 */
  lastResultMessage: string | null;
  /** 最近一次成功提交的计划与触发键。 */
  lastPlanId: string | null;
  lastTriggerKey: string | null;
  lastSubmitMs: number | null;
  /** 下一次检查时刻。 */
  nextCheckMs: number | null;
  /** 本轮判定为到期的计划数。 */
  pendingDue: number;
  /** 连续失败次数（网络失败时用于退避）。 */
  consecutiveFailures: number;
  /** 本轮备注：跳过原因或提交失败原因（执行方不是本机、计划暂停、证明失效等）。 */
  lastNote: string | null;
}

export interface DeviceRegisterResult {
  deviceId: string;
  publicKey: string;
  serverUrl: string;
  registered: boolean;
}

export interface DeviceProofResult {
  deviceId: string;
  expiresAtMs: number | null;
  /** 是否直接复用了内存里的持有证明。 */
  cached: boolean;
}

/**
 * "手动请求等待态"：设备执行的计划由非执行方设备发起时只会排队，
 * 执行设备上线后才会真正生成一轮。
 */
export interface RecurrenceRequest {
  request_id: string;
  plan_id: string;
  workspace_id: string;
  requested_by: string;
  trigger_key: string;
  /** pending（等待中）/ cancelled（已取消）/ handled（执行设备已处理）。 */
  status: string;
  created_at_ms: number;
  handled_at_ms: number | null;
}

export interface RecurrenceRequestList {
  plan_id: string;
  requests: RecurrenceRequest[];
}

/**
 * 手动运行的返回值。
 *
 * 服务器执行的计划直接生成一轮（`queued` 缺省），设备执行的计划返回排队结果。
 * 其余字段原样透传自服务端，只在自己要用的地方取值。
 */
export interface RecurrenceRunResult {
  plan_id?: string;
  request_id?: string;
  queued?: boolean;
  status?: string;
  message?: string;
  cancelled?: boolean;
  [key: string]: unknown;
}

/* ---------- 任务模板 ---------- */

/** `GET /v1/templates` 的单条模板：`definition` 保留原始 JSON 供界面展开节点。 */
export interface TemplateSummary {
  id: string;
  name: string;
  revision: number;
  /** 定义里的节点数（由 Rust 侧统计，界面用来提示生成规模）。 */
  nodeCount: number;
  definition: unknown;
}

export interface TemplateListResult {
  workspaceId: string;
  templates: TemplateSummary[];
}

/** 模板实例化结果：服务端原子写入后本地已拉取到位。 */
export interface TemplateInstantiateResult {
  rootTaskId: string | null;
  /** false 表示同一 command_id 的重复实例化，服务端返回了已有的树。 */
  created: boolean;
  taskCount: number;
  templateRevision: number | null;
  commandId: string;
  /** 本地本次拉取的 op 数。 */
  pulled: number;
  /** 本地投影是否发生了变化（真时界面必须刷新）。 */
  changed: boolean;
}

/**
 * 模板复制结果。
 *
 * 只复制定义与名称：副本名下没有任何重演计划（计划各自绑定 source_id）。
 */
export interface TemplateCopyResult {
  /** 新副本的模板 ID。 */
  templateId: string;
  /** 被复制的源模板 ID。 */
  sourceTemplateId: string | null;
  /** false 表示同一 command_id 的重复复制，服务端返回了已存在的副本。 */
  created: boolean;
  revision: number;
  commandId: string;
}
