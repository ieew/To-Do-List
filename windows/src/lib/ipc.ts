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
  DshStatus,
  OpenTaskPayload,
  Settings,
  SyncNoticeDto,
  SyncPreflight,
  SyncStateDto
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
