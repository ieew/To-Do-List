import { listen, type UnlistenFn } from '@tauri-apps/api/event';
import { commands } from './ipc-bindings.generated';
import type { CreateTaskInput_Deserialize, Value } from './ipc-bindings.generated';
import type {
  AiApplyResult,
  AiIntentResponse,
  AiOperation,
  AiPlanResponse,
  AuthRegisterInput,
  AuthResult,
  BootstrapResponse,
  ClipboardStashOutcome,
  DeviceKeyInfo,
  DeviceProofResult,
  DeviceRegisterResult,
  DshStatus,
  ExecutorKind,
  OpenTaskPayload,
  RecurrenceCandidateStatusList,
  RecurrencePlanList,
  RecurrenceRequestList,
  RecurrenceRunList,
  RecurrenceRunResult,
  Settings,
  SyncNoticeDto,
  SyncPreflight,
  SyncStateDto,
  TemplateCopyResult,
  TemplateInstantiateResult,
  TemplateListResult
} from './types';

export const isTauri = typeof window !== 'undefined' && '__TAURI_INTERNALS__' in window;

/**
 * 命令调用统一走 `ipc-bindings.generated.ts`（tauri-specta 生成，`npm run gen:bindings`）。
 *
 * 生成类型把枚举值序列化成 `string`，前端组件仍使用 `types.ts` 的窄联合类型；
 * 转换集中在这一层，避免把生成类型扩散到组件。
 */
function narrow<T>(value: unknown): T {
  return value as T;
}

export type CreateTaskPayload = CreateTaskInput_Deserialize;

export interface StickyContext {
  mode: 'main' | 'floating';
  focusTaskId: string | null;
}

/**
 * Tauri 命令薄封装：组件只通过这里访问 Rust，便于集中处理错误与浏览器降级。
 * 命令列表以生成文件为准，新增 Rust 命令后先 `npm run gen:bindings`。
 */
export const ipc = {
  bootstrap: async (workspaceId?: string): Promise<BootstrapResponse> =>
    narrow(await commands.bootstrap(workspaceId ?? null)),

  setActiveWorkspace: async (workspaceId: string): Promise<void> => {
    await commands.setActiveWorkspace(workspaceId);
  },

  createWorkspace: async (name: string): Promise<{ id: string; name: string }> =>
    narrow(await commands.createWorkspace(name)),

  renameWorkspace: async (workspaceId: string, name: string): Promise<void> => {
    await commands.renameWorkspace(workspaceId, name);
  },

  deleteWorkspace: async (workspaceId: string): Promise<string> =>
    commands.deleteWorkspace(workspaceId),

  createTask: async (input: CreateTaskPayload): Promise<string> =>
    commands.createTask(input),
  /** 列出当前工作区模板；未登录或浏览器预览时会抛错，由调用方处理。 */
  templateList: async (): Promise<TemplateListResult> =>
    narrow<TemplateListResult>(await commands.templateList()),

  templateSave: async (body: Record<string, unknown>): Promise<{ template_id: string; revision: number }> =>
    narrow(await commands.templateSave(body as Value)),

  /**
   * 复制一份模板（定义 + 名称，**不含**引用它的重演计划）。
   *
   * `name` 省略时由服务端生成「原名（副本）」；返回新副本的模板 ID，
   * 调用方应重新读一次模板列表并选中它。
   */
  templateCopy: async (templateId: string, name?: string | null): Promise<TemplateCopyResult> =>
    narrow<TemplateCopyResult>(await commands.templateCopy(templateId, name ?? null)),

  /**
   * 从模板新建一棵任务树。
   *
   * `overrides` 只作用于这一次实例化，不写回模板；未给的覆盖项不参与请求。
   */
  templateInstantiate: async (input: {
    templateId: string;
    listId: string;
    title?: string | null;
    notes?: string | null;
    priority?: string | null;
    skipNodeIds?: string[];
    deactivateNodeIds?: string[];
    activateNodeIds?: string[];
    activate?: boolean;
  }): Promise<TemplateInstantiateResult> =>
    narrow<TemplateInstantiateResult>(
      await commands.templateInstantiate(
        input.templateId,
        input.listId,
        input.title ?? null,
        input.notes ?? null,
        input.priority ?? null,
        input.skipNodeIds ?? [],
        input.deactivateNodeIds ?? [],
        input.activateNodeIds ?? [],
        input.activate ?? true
      )
    ),
  updateTaskField: async (taskId: string, field: string, value: unknown): Promise<void> => {
    await commands.updateTaskField(taskId, field, value as Value);
  },

  deleteTask: async (taskId: string): Promise<void> => {
    await commands.deleteTask(taskId);
  },

  reorderTask: async (taskId: string, targetId: string): Promise<void> => {
    await commands.reorderTask(taskId, targetId);
  },

  addSubtask: async (taskId: string, text: string): Promise<string> =>
    commands.addSubtask(taskId, text),

  toggleSubtask: async (taskId: string, subtaskId: string): Promise<void> => {
    await commands.toggleSubtask(taskId, subtaskId);
  },

  removeSubtask: async (taskId: string, subtaskId: string): Promise<void> => {
    await commands.removeSubtask(taskId, subtaskId);
  },

  /** 设置或解除父归属：只写 parent_task_id，任务 ID、清单、日期与历史都保留。 */
  setTaskParent: async (taskId: string, parentTaskId: string | null): Promise<void> => {
    await commands.setTaskParent(taskId, parentTaskId);
  },

  /** 切换分支开关；有效启用状态（含祖先）由 Rust 树投影算好带回。 */
  setBranchEnabled: async (taskId: string, enabled: boolean): Promise<void> => {
    await commands.setBranchEnabled(taskId, enabled);
  },

  /**
   * 调整同一父任务下直接子项的顺序（完整子任务与清单步骤混排）。
   *
   * `targetIndex` 是调整后的最终下标；Rust 取相邻两项中间值，
   * 精度不足时对该父节点的直接子项批量等距重写，返回新位置值。
   */
  moveBranchChild: async (
    parentTaskId: string,
    childId: string,
    targetIndex: number
  ): Promise<number> => commands.moveBranchChild(parentTaskId, childId, targetIndex),

  /** 把清单步骤提升为完整子任务，返回新任务 ID。 */
  promoteChecklistStep: async (
    taskId: string,
    subtaskId: string,
    expectedText?: string | null
  ): Promise<string> => commands.promoteChecklistStep(taskId, subtaskId, expectedText ?? null),

  /** 删除分支：promote 只删当前任务并提升直属子任务，cascade 删整棵子树。 */
  deleteTaskBranch: async (
    taskId: string,
    mode: 'promote' | 'cascade',
    expectedChildIds: string[]
  ): Promise<number> => commands.deleteTaskBranch(taskId, mode, expectedChildIds),

  /** 任务级默认视图；传 null 清除默认，退回个人上次选择。 */
  setTaskViewDefault: async (taskId: string, view: 'list' | 'graph' | null): Promise<void> => {
    await commands.setTaskViewDefault(taskId, view);
  },

  getHistory: async (
    workspaceId?: string | null,
    taskId?: string | null
  ): Promise<BootstrapResponse['projection']['history']> =>
    narrow(await commands.getHistory(workspaceId ?? null, taskId ?? null)),

  undoOp: async (opId: string): Promise<void> => {
    await commands.undoOp(opId);
  },

  undoOps: async (opIds: string[]): Promise<number> => commands.undoOps(opIds),

  updateMemberRole: async (workspaceId: string, userId: string, role: string): Promise<void> => {
    await commands.updateMemberRole(workspaceId, userId, role);
  },

  removeMember: async (workspaceId: string, userId: string): Promise<void> => {
    await commands.removeMember(workspaceId, userId);
  },

  inviteMember: async (
    workspaceId: string,
    name: string,
    email: string,
    role: string
  ): Promise<string> => commands.inviteMember(workspaceId, name, email, role),

  saveSettings: async (settings: Settings): Promise<void> => {
    await commands.saveSettings(settings);
  },

  setAutostart: async (enabled: boolean): Promise<void> => {
    await commands.setAutostart(enabled);
  },

  snoozeReminder: async (taskId: string, minutes: number): Promise<void> => {
    await commands.snoozeReminder(taskId, minutes);
  },

  dshStatus: async (): Promise<DshStatus> => narrow(await commands.dshStatus()),

  dshSyncNow: async (): Promise<void> => {
    await commands.dshSyncNow();
  },

  dshReconnect: async (): Promise<void> => {
    await commands.dshReconnect();
  },

  dshSendClipboard: async (): Promise<string> => commands.dshSendClipboard(),

  dshTestNotification: async (): Promise<void> => {
    await commands.dshTestNotification();
  },

  /** AI 页面剪贴板暂存：进入网页通道时暂存并清空，离开时还原。 */
  clipboardStashBegin: async (): Promise<ClipboardStashOutcome> =>
    narrow(await commands.clipboardStashBegin()),

  clipboardStashEnd: async (): Promise<boolean> => commands.clipboardStashEnd(),

  clipboardStashActive: async (): Promise<boolean> => commands.clipboardStashActive(),

  /** 上次使用的 AI 通道，存在 Rust 侧 preferences 表。 */
  aiChannelGet: async (): Promise<string> => commands.aiChannelGet(),

  aiChannelSet: async (channel: 'api' | 'web'): Promise<void> => {
    await commands.aiChannelSet(channel);
  },

  openLogsFolder: async (): Promise<void> => {
    await commands.openLogsFolder();
  },

  authRegister: async (input: AuthRegisterInput): Promise<AuthResult> =>
    narrow(
      await commands.authRegister(
        input.serverUrl,
        input.username,
        input.password,
        input.email ?? null,
        input.displayName ?? null,
        input.workspaceName ?? null,
        input.inviteCode ?? null
      )
    ),

  authLogin: async (serverUrl: string, username: string, password: string): Promise<AuthResult> =>
    narrow(await commands.authLogin(serverUrl, username, password)),

  authLogout: async (): Promise<void> => {
    await commands.authLogout();
  },

  syncNow: async (): Promise<SyncStateDto> => narrow(await commands.syncNow()),

  syncPreflight: async (): Promise<SyncPreflight> => narrow(await commands.syncPreflight()),

  retryRejected: async (): Promise<number> => commands.retryRejected(),

  createList: async (name: string, color?: string | null): Promise<string> =>
    commands.createList(name, color ?? null),

  updateListField: async (listId: string, field: string, value: unknown): Promise<void> => {
    await commands.updateListField(listId, field, value as Value);
  },

  deleteList: async (listId: string): Promise<void> => {
    await commands.deleteList(listId);
  },

  createTag: async (name: string, bg?: string | null, fg?: string | null): Promise<string> =>
    commands.createTag(name, bg ?? null, fg ?? null),

  updateTagField: async (tagId: string, field: string, value: unknown): Promise<void> => {
    await commands.updateTagField(tagId, field, value as Value);
  },

  deleteTag: async (tagId: string): Promise<void> => {
    await commands.deleteTag(tagId);
  },

  aiKeyStatus: async (): Promise<boolean> => commands.aiKeyStatus(),

  setAiKey: async (apiKey: string): Promise<boolean> => commands.setAiKey(apiKey),

  clearAiKey: async (): Promise<boolean> => commands.clearAiKey(),

  /* ---------- 重演计划（设备执行） ---------- */

  /** 本机设备身份与密钥状态；不联网，未登录也能读。 */
  recurrenceDeviceInfo: async (): Promise<DeviceKeyInfo> =>
    narrow<DeviceKeyInfo>(await commands.recurrenceDeviceInfo()),

  /** 生成（或复用）本机密钥并登记公钥；forceRegister 用于服务端记录丢失后的重新登记。 */
  ensureDeviceKey: async (forceRegister = false): Promise<DeviceRegisterResult> =>
    narrow<DeviceRegisterResult>(await commands.ensureDeviceKey(forceRegister)),

  /** 取设备持有证明（内存缓存到过期）；force 强制重新签名。 */
  proveDevice: async (force = false): Promise<DeviceProofResult> =>
    narrow<DeviceProofResult>(await commands.proveDevice(force)),

  recurrencePlanList: async (workspaceId: string): Promise<RecurrencePlanList> =>
    narrow<RecurrencePlanList>(await commands.recurrencePlanList(workspaceId)),

  recurrencePlanSave: async (planId: string | null, body: Record<string, unknown>): Promise<void> => {
    await commands.recurrencePlanSave(planId, body as Value);
  },

  recurrenceSchedulePreview: async (body: {
    workspace_id: string;
    cron: string;
    timezone: string;
    until_at: string | null;
    count_limit: number | null;
  }): Promise<{ timezone: string; occurrences: string[] }> =>
    narrow(await commands.recurrenceSchedulePreview(body)),

  recurrencePlanRuns: async (workspaceId: string, planId: string): Promise<RecurrenceRunList> =>
    narrow<RecurrenceRunList>(await commands.recurrencePlanRuns(workspaceId, planId)),

  recurrencePlanStatus: async (
    workspaceId: string,
    planId: string,
    action: 'pause' | 'resume' | 'ack_pause'
  ): Promise<void> => {
    await commands.recurrencePlanStatus(workspaceId, planId, action);
  },

  recurrencePlanQuota: async (
    workspaceId: string,
    planId: string,
    extra: number,
    resume: boolean
  ): Promise<void> => {
    await commands.recurrencePlanQuota(workspaceId, planId, extra, resume);
  },

  recurrencePlanExecutor: async (
    workspaceId: string,
    planId: string,
    action: 'request' | 'confirm' | 'abort',
    executorKind: ExecutorKind,
    executorId: string | null
  ): Promise<void> => {
    await commands.recurrencePlanExecutor(workspaceId, planId, action, executorKind, executorId);
  },

  recurrencePlanRun: async (
    workspaceId: string,
    planId: string
  ): Promise<RecurrenceRunResult> =>
    narrow<RecurrenceRunResult>(await commands.recurrencePlanRun(workspaceId, planId)),

  /** 计划待处理的手动请求；执行设备离线时的等待态就以它为准。 */
  recurrencePlanRequests: async (
    workspaceId: string,
    planId: string
  ): Promise<RecurrenceRequestList> =>
    narrow<RecurrenceRequestList>(await commands.recurrencePlanRequests(workspaceId, planId)),

  /** 取消仍在等待的手动请求；已被处理时返回 `cancelled: false`。 */
  recurrencePlanRequestCancel: async (
    workspaceId: string,
    planId: string,
    requestId: string
  ): Promise<RecurrenceRunResult> =>
    narrow<RecurrenceRunResult>(
      await commands.recurrencePlanRequestCancel(workspaceId, planId, requestId)
    ),

  recurrencePlanDelete: async (workspaceId: string, planId: string): Promise<void> => {
    await commands.recurrencePlanDelete(workspaceId, planId);
  },

  recurrenceDeviceRun: async (
    workspaceId: string,
    planId: string,
    triggerKind: 'manual' | 'cron'
  ): Promise<void> => {
    await commands.recurrenceDeviceRun(workspaceId, planId, triggerKind);
  },

  /** 各计划最近一次本地候选结果（生成成功/失败原因/失败草稿）；只读本地检查点。 */
  recurrenceCandidateStatus: async (): Promise<RecurrenceCandidateStatusList> =>
    narrow<RecurrenceCandidateStatusList>(await commands.recurrenceCandidateStatus()),

  buildAiPrompt: async (prompt: string, workspaceId?: string | null): Promise<string> =>
    commands.aiBuildPrompt(prompt, workspaceId ?? null),

  generateAiTasks: async (
    prompt: string,
    workspaceId?: string | null
  ): Promise<AiPlanResponse> =>
    narrow(await commands.aiGenerateTasks(prompt, workspaceId ?? null)),

  aiPlan: async (
    prompt: string,
    workspaceId?: string | null,
    images: string[] = []
  ): Promise<AiIntentResponse> =>
    narrow(await commands.aiPlan(prompt, workspaceId ?? null, images)),

  aiBuildIntentPrompt: async (prompt: string, workspaceId?: string | null): Promise<string> =>
    commands.aiBuildIntentPrompt(prompt, workspaceId ?? null),

  aiParseIntent: async (
    text: string,
    workspaceId?: string | null
  ): Promise<AiIntentResponse> =>
    narrow(await commands.aiParseIntent(text, workspaceId ?? null)),

  aiApplyPlan: async (operations: AiOperation[]): Promise<AiApplyResult> =>
    narrow(
      await commands.aiApplyPlan(operations as unknown as Parameters<typeof commands.aiApplyPlan>[0])
    ),

  parseAiPlan: async (text: string, workspaceId?: string | null): Promise<AiPlanResponse> =>
    narrow(await commands.aiParsePlan(text, workspaceId ?? null)),

  openStickyWindow: async (mode: 'main' | 'floating', taskId?: string | null): Promise<string> =>
    commands.openStickyWindow(mode, taskId ?? null),

  openQuickAddWindow: async (): Promise<void> => {
    await commands.openQuickAddWindow();
  },

  closeStickyWindow: async (label: string): Promise<void> => {
    await commands.closeStickyWindow(label);
  },

  showMainWindow: async (): Promise<void> => {
    await commands.showMainWindow();
  },

  hideMainWindow: async (): Promise<void> => {
    await commands.hideMainWindow();
  },

  getStickyContext: async (label: string): Promise<StickyContext | null> =>
    narrow(await commands.getStickyContext(label)),

  listStickyWindows: async (): Promise<string[]> => commands.listStickyWindows(),

  onProjectionUpdated: (handler: (workspaceId: string | null) => void): Promise<UnlistenFn> =>
    listen<{ workspaceId: string | null }>('projection-updated', (event) => {
      handler(event.payload.workspaceId);
    }),

  onSettingsUpdated: (handler: (settings: Settings) => void): Promise<UnlistenFn> =>
    listen<Settings>('settings-updated', (event) => {
      handler(event.payload);
    }),

  onSyncStatus: (handler: (state: SyncStateDto) => void): Promise<UnlistenFn> =>
    listen<SyncStateDto>('sync-status-changed', (event) => {
      handler(event.payload);
    }),

  onSyncNotice: (handler: (notice: SyncNoticeDto) => void): Promise<UnlistenFn> =>
    listen<SyncNoticeDto>('sync-notice', (event) => {
      handler(event.payload);
    }),

  onTrayCommand: (handler: (command: string) => void): Promise<UnlistenFn> =>
    listen<{ command: string }>('tray-command', (event) => {
      handler(event.payload.command);
    }),

  onDshStatus: (handler: (status: DshStatus) => void): Promise<UnlistenFn> =>
    listen<DshStatus>('dsh-status-changed', (event) => {
      handler(event.payload);
    }),

  onOpenTask: (handler: (payload: OpenTaskPayload) => void): Promise<UnlistenFn> =>
    listen<OpenTaskPayload>('open-task', (event) => {
      handler(event.payload);
    })
};

export function errorMessage(error: unknown): string {
  if (typeof error === 'string') return error;
  if (error instanceof Error) return error.message;
  return '操作失败，请重试';
}
