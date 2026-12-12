import {
  defaultSettings,
  presetCategoryTags,
  presetLists,
  presetTags,
  seedHistory,
  seedLists,
  seedMembers,
  seedTags,
  seedTasks,
  seedWorkspaces
} from './demo-data';
import { errorMessage, ipc, isTauri } from './ipc';
import { taskCategoryOptions, taskCategorySelection, taskTagOptions } from './task-options';
import {
  ALL_LIST_ID,
  categoryTags,
  countForList,
  countForTag,
  doneWindowDays,
  groups,
  hasScopedTasks,
  hiddenBranchRangeTasks,
  hiddenBranchTasks,
  listNameOf,
  progress,
  rangeTasks,
  scopedTasks,
  searchResults,
  sidebarTags,
  stickyTasks,
  todayListIdOf,
  todayRemaining,
  todayTasks,
  userTags,
  viewTasks,
  type SelectorContext
} from './selectors';
import {
  branchChildren,
  descendantTaskIds,
  isBranchEnabled,
  normalizeViewMode,
  reorderBranchChildren,
  resolveViewMode,
  DEFAULT_BRANCH_VIEW,
  LAST_VIEW_STORAGE_KEY,
  type BranchViewMode
} from './task-tree';

/** 每任务「上次使用视图」的本机偏好键（与全局上次使用分开存）。 */
const TASK_VIEW_STORAGE_KEY = 'todo.branchView.scoped';

export { ALL_LIST_ID };
import type {
  AiOperation,
  AiPlanItem,
  AuthRegisterInput,
  BootstrapResponse,
  ContextMenuState,
  Density,
  DrawerTab,
  DshStatus,
  FloatingStickyState,
  HistoryOp,
  MainView,
  Member,
  OpenTaskPayload,
  Priority,
  Role,
  Settings,
  Source,
  StatsRange,
  Subtask,
  SyncNoticeDto,
  SyncStateDto,
  SyncStatus,
  Tag,
  Task,
  TaskField,
  TaskGroup,
  Theme,
  TodoList,
  ToastMessage,
  Workspace
} from './types';
import {
  cloneTask,
  formatDueLong,
  hasStarted,
  isTodayIso,
  isWithinLocalDays,
  priorityLabel,
  statusLabel,
  timeLabelNow,
  truncate,
  uid
} from './utils';

/** 虚拟清单「全部」的 id：仅存在于前端，不写入 Rust 投影与 op_log。 */
function emptySyncState(): SyncStateDto {
  return {
    status: 'signed_out',
    account: null,
    pendingCount: 0,
    rejectedCount: 0,
    lastSyncedAt: null,
    lastError: null,
    cursor: 0
  };
}

export interface NewTaskInput {
  title: string;
  notes?: string;
  startAt?: string | null;
  dueAt?: string | null;
  remindAt?: string | null;
  priority?: Priority;
  listId?: string;
  categoryIds?: string[];
  tagIds?: string[];
  source?: Source;
  subtasks?: string[];
  model?: string;
  /** 新建复杂任务入口：创建即挂到这个父任务下；不给表示顶层任务。 */
  parentTaskId?: string | null;
  /** 在父任务里的位置；与 Rust 一致，缺省时界面不传，由后端排在末尾。 */
  branchOrder?: number | null;
}

/**
 * 浏览器预览下的「排在末尾」：位置取该父下直接子项（清单步骤 + 完整子任务）的最大值 + 1。
 * 桌面端由 Rust 的 `next_branch_order` 计算，两边语义一致。
 */
function nextBranchOrder(tasks: Task[], parentId: string): number {
  const children = tasks.filter((task) => task.parent_id === parentId);
  const steps = tasks.find((task) => task.id === parentId)?.subtasks ?? [];
  const max = Math.max(
    -1,
    ...children.map((task) => task.branch_order ?? task.order ?? 0),
    ...steps.map((step, index) => step.order ?? index)
  );
  return max + 1;
}

function fieldValue(task: Task, field: TaskField): unknown {
  switch (field) {
    case 'title':
      return task.title;
    case 'notes':
      return task.notes;
    case 'startAt':
      return task.startAt;
    case 'dueAt':
      return task.dueAt;
    case 'remindAt':
      return task.remindAt;
    case 'priority':
      return task.priority;
    case 'status':
      return task.status;
    case 'listId':
      return task.listId;
    case 'categoryIds':
      return [...task.categoryIds];
    case 'tagIds':
      return [...task.tagIds];
  }
}

function assignField(task: Task, field: TaskField, value: unknown): void {
  switch (field) {
    case 'title':
      task.title = String(value ?? '未命名任务');
      break;
    case 'notes':
      task.notes = String(value ?? '');
      break;
    case 'startAt':
      task.startAt = (value as string | null) ?? null;
      break;
    case 'dueAt':
      task.dueAt = (value as string | null) ?? null;
      break;
    case 'remindAt':
      task.remindAt = (value as string | null) ?? null;
      break;
    case 'priority':
      task.priority = value as Priority;
      break;
    case 'status': {
      task.status = value as Task['status'];
      task.completedAt = task.status === 'done' ? new Date().toISOString() : null;
      break;
    }
    case 'listId':
      task.listId = String(value);
      break;
    case 'categoryIds':
      task.categoryIds = [...((value as string[]) ?? [])];
      break;
    case 'tagIds':
      task.tagIds = [...((value as string[]) ?? [])];
      break;
  }
}

/* --------------------- 分支视图的本机偏好 --------------------- */

function readStoredBranchView(): BranchViewMode {
  try {
    return normalizeViewMode(localStorage.getItem(LAST_VIEW_STORAGE_KEY)) ?? DEFAULT_BRANCH_VIEW;
  } catch {
    // 隐私模式或存储被禁用：退回全局默认，不影响其它功能。
    return DEFAULT_BRANCH_VIEW;
  }
}

/** 每任务「上次使用视图」，形如 `{ "task-abc": "graph" }`。 */
function readStoredTaskViews(): Record<string, BranchViewMode> {
  try {
    const raw = localStorage.getItem(TASK_VIEW_STORAGE_KEY);
    if (!raw) return {};
    const parsed: unknown = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object') return {};
    const out: Record<string, BranchViewMode> = {};
    for (const [taskId, value] of Object.entries(parsed as Record<string, unknown>)) {
      const mode = normalizeViewMode(value);
      if (mode) out[taskId] = mode;
    }
    return out;
  } catch {
    return {};
  }
}

function persistBranchViewPreference(views: Record<string, BranchViewMode>): void {
  try {
    localStorage.setItem(TASK_VIEW_STORAGE_KEY, JSON.stringify(views));
  } catch {
    /* 本机存储不可用时仍可在本次会话中切换。 */
  }
}

class TodoStore {
  /* 浏览器预览使用内存投影；Tauri 模式启动后由 bootstrap 覆盖。 */
  tasks = $state<Task[]>(seedTasks());
  lists = $state<TodoList[]>(seedLists);
  tags = $state<Tag[]>(seedTags);
  allMembers = $state<Member[]>(seedMembers());
  history = $state<HistoryOp[]>(seedHistory());

  workspaces = $state<Workspace[]>(seedWorkspaces);
  activeWorkspaceId = $state('ws-me');
  currentUserId = $state('u-me');

  activeListId = $state(seedLists[0]?.id ?? 'today');
  activeTagId = $state<string | null>(null);
  view = $state<MainView>('today');
  recurrenceMountId = $state<string | null>(null);
  search = $state('');
  /** 「全部」清单的已完成分页：默认 5 条，每次「加载更多」追加 7 条。 */
  doneLimit = $state(5);
  /** 统计视图的时间范围。只影响统计，不影响任务列表与日历。 */
  statsRange = $state<StatsRange>('month');
  // Tauri 模式首帧就是加载态，避免先渲染种子数据再被真实投影覆盖。
  loading = $state(isTauri);
  loadError = $state<string | null>(null);

  selectedTaskId = $state<string | null>(null);
  drawerOpen = $state(false);
  drawerTab = $state<DrawerTab>('detail');
  globalHistory = $state(false);

  /** 视图时钟：定时刷新，使任务开始时间到点后自动进入「今天」。 */
  nowMs = $state(Date.now());

  /**
   * 视图判定用的当前时间：取定时器时间与实时时间的较大值。
   * 若只使用 nowMs，刚创建的任务（startAt = 创建时刻）会因 nowMs 滞后而短暂被判为未开始。
   */
  get currentTime(): Date {
    return new Date(Math.max(this.nowMs, Date.now()));
  }

  collapsedGroups = $state<Record<string, boolean>>({ done: false });

  /**
   * 分支视图：列表与图形共用同一份投影与命令。
   * 切换只更新个人偏好（本机 localStorage），任务级默认视图另走 `branch_view_default`。
   */
  private legacyBranchView = readStoredBranchView();
  /** 是否显示被关闭分支限制的任务。 */
  showDisabledBranches = $state(false);
  private branchViews = $state<Record<string, BranchViewMode>>(readStoredTaskViews());

  private branchViewKey(taskId: string | null): string {
    return JSON.stringify(taskId
      ? [this.currentUserId, this.activeWorkspaceId, taskId]
      : [this.currentUserId]);
  }

  get branchView(): BranchViewMode {
    return this.branchViews[this.branchViewKey(null)] ?? this.legacyBranchView;
  }

  /** 指定任务的视图：上次使用 > 任务默认 > 个人全局默认。 */
  branchViewFor(taskId: string | null): BranchViewMode {
    const task = this.taskById(taskId);
    return resolveViewMode(
      taskId ? this.branchViews[this.branchViewKey(taskId)] : null,
      task?.branch_view_default,
      this.branchView
    );
  }

  rememberBranchView(taskId: string | null, mode: BranchViewMode): void {
    this.branchViews = { ...this.branchViews, [this.branchViewKey(taskId)]: mode };
    persistBranchViewPreference(this.branchViews);
  }

  stickyMode = $state(false);
  floatingStickies = $state<FloatingStickyState[]>([]);

  settingsOpen = $state(false);
  settingsSection = $state('appearance');
  quickAddOpen = $state(false);
  /** 「从模板新建」对话框；模板读取与实例化都在模态框里完成。 */
  templateModalOpen = $state(false);
  /** 「重新验证原账号」对话框：登录过期后的恢复入口，独立于设置面板。 */
  reauthOpen = $state(false);
  aiOpen = $state(false);
  aiKeyConfigured = $state(!isTauri);

  sidebarWidth = $state(180);
  themePreview = $state<Theme | null>(null);
  settings = $state<Settings>({ ...defaultSettings });

  syncStatus = $state<SyncStatus>('signed_out');
  sync = $state<SyncStateDto>(emptySyncState());
  syncNotice = $state<SyncNoticeDto | null>(null);
  dshStatus = $state<DshStatus | null>(null);
  contextMenu = $state<ContextMenuState | null>(null);
  toast = $state<ToastMessage | null>(null);
  private toastTimer: ReturnType<typeof setTimeout> | null = null;
  private projectionUnlisten: (() => void) | null = null;
  private settingsUnlisten: (() => void) | null = null;
  private syncStatusUnlisten: (() => void) | null = null;
  private syncNoticeUnlisten: (() => void) | null = null;
  private dshStatusUnlisten: (() => void) | null = null;
  private openTaskUnlisten: (() => void) | null = null;

  constructor() {
    // 开始时间是动态边界：每分钟重新计算一次，避免视图停留在旧时间点。
    if (typeof window !== 'undefined') {
      setInterval(() => {
        this.nowMs = Date.now();
      }, 60_000);
    }
    // 原型数据同步生成，默认直接出内容；仅 ?skeleton=1 时演示骨架屏。
    if (
      !isTauri &&
      typeof location !== 'undefined' &&
      new URLSearchParams(location.search).has('skeleton')
    ) {
      this.loading = true;
      setTimeout(() => {
        this.loading = false;
      }, 1200);
    }
  }

  /* ------------------------------- 初始化 ------------------------------- */

  async init(): Promise<void> {
    if (!isTauri) return;
    this.loading = true;
    this.loadError = null;
    try {
      const response = await ipc.bootstrap();
      this.applyProjection(response, true);
      if (!this.projectionUnlisten) {
        this.projectionUnlisten = await ipc.onProjectionUpdated((workspaceId) => {
          if (!workspaceId || workspaceId === this.activeWorkspaceId) {
            void this.refresh();
          }
        });
      }
      if (!this.settingsUnlisten) {
        // 主窗口保存外观设置后，已打开的便利贴窗口立即同步。
        this.settingsUnlisten = await ipc.onSettingsUpdated((settings) => {
          this.settings = { ...settings };
        });
      }
      if (!this.syncStatusUnlisten) {
        this.syncStatusUnlisten = await ipc.onSyncStatus((state) => {
          this.applySyncState(state);
        });
      }
      if (!this.syncNoticeUnlisten) {
        this.syncNoticeUnlisten = await ipc.onSyncNotice((notice) => {
          this.syncNotice = notice;
        });
      }
      try {
        this.dshStatus = await ipc.dshStatus();
      } catch {
        // 通道未初始化时忽略，后续事件会补上。
      }
      if (!this.dshStatusUnlisten) {
        this.dshStatusUnlisten = await ipc.onDshStatus((status) => {
          this.dshStatus = status;
        });
      }
      if (!this.openTaskUnlisten) {
        this.openTaskUnlisten = await ipc.onOpenTask((payload) => {
          void this.handleOpenTask(payload);
        });
      }
    } catch (error) {
      this.loadError = errorMessage(error);
    } finally {
      this.loading = false;
    }
  }

  private applyProjection(response: BootstrapResponse, resetSelection: boolean): void {
    const projection = response.projection;
    const previousWorkspace = this.activeWorkspaceId;

    this.workspaces = projection.workspaces;
    this.activeWorkspaceId = projection.activeWorkspaceId;
    this.currentUserId = projection.currentUserId;
    this.lists = projection.lists;
    this.tags = projection.tags;
    this.tasks = projection.tasks;
    this.history = projection.history;
    this.allMembers = projection.members;
    this.settings = { ...response.settings };
    this.aiKeyConfigured = response.aiKeyConfigured;
    this.applySyncState(response.sync);

    if (
      this.activeListId !== this.allListId &&
      !this.lists.some((list) => list.id === this.activeListId)
    ) {
      this.activeListId = this.todayListId;
    }
    if (this.activeTagId && !this.tags.some((tag) => tag.id === this.activeTagId)) {
      this.activeTagId = null;
    }
    if (resetSelection || previousWorkspace !== this.activeWorkspaceId) {
      this.selectedTaskId = null;
      this.drawerOpen = false;
      this.activeTagId = null;
      this.search = '';
      this.globalHistory = false;
    }
  }

  async refresh(): Promise<void> {
    if (!isTauri) return;
    try {
      const response = await ipc.bootstrap(this.activeWorkspaceId);
      this.applyProjection(response, false);
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  private applySyncState(state: SyncStateDto): void {
    this.sync = state;
    this.syncStatus = state.status;
  }

  /** 点击系统通知：跨工作区时先切换，再打开任务详情。 */
  private async handleOpenTask(payload: OpenTaskPayload): Promise<void> {
    if (!payload.taskId) return;
    this.settingsOpen = false;
    if (payload.workspaceId && payload.workspaceId !== this.activeWorkspaceId) {
      try {
        await this.setActiveWorkspace(payload.workspaceId);
      } catch {
        // 工作区可能已被删除；继续尝试在当前投影里查找。
      }
    }
    this.openTask(payload.taskId);
  }

  async refreshDshStatus(): Promise<void> {
    if (!isTauri) return;
    try {
      this.dshStatus = await ipc.dshStatus();
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  async dshSyncNow(): Promise<void> {
    if (!isTauri) return;
    try {
      await ipc.dshSyncNow();
      this.showToast('已请求拉取推送消息');
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  async dshReconnect(): Promise<void> {
    if (!isTauri) return;
    try {
      await ipc.dshReconnect();
      this.showToast('正在重新连接推送通道');
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  async sendClipboardNow(): Promise<void> {
    if (!isTauri) {
      this.showToast('浏览器预览不支持剪贴板同步', 'info');
      return;
    }
    try {
      const result = await ipc.dshSendClipboard();
      this.showToast(result);
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  async sendTestNotification(): Promise<void> {
    if (!isTauri) return;
    try {
      await ipc.dshTestNotification();
      this.showToast('测试通知已发送，稍等片刻');
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  async openLogsFolder(): Promise<void> {
    if (!isTauri) return;
    try {
      await ipc.openLogsFolder();
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  get isSignedIn(): boolean {
    return this.sync.account !== null && this.sync.status !== 'signed_out';
  }

  get pendingCount(): number {
    return this.sync.pendingCount;
  }

  dismissSyncNotice(): void {
    this.syncNotice = null;
  }

  /* ------------------------------- 读取 ------------------------------- */

  get theme(): Theme {
    return this.themePreview ?? this.settings.theme;
  }

  get density(): Density {
    return this.settings.density;
  }

  /** 便利贴底色透明度（0–1），对异常值做兜底与钳制。 */
  get stickyAlpha(): number {
    const value = this.settings.stickyOpacity;
    if (!Number.isFinite(value)) return 0.94;
    return Math.min(1, Math.max(0, value / 100));
  }

  get members(): Member[] {
    return this.allMembers.filter(
      (member) => !member.workspaceId || member.workspaceId === this.activeWorkspaceId
    );
  }

  get activeWorkspace(): Workspace | undefined {
    return this.workspaces.find((workspace) => workspace.id === this.activeWorkspaceId);
  }

  get todayListId(): string {
    return todayListIdOf(this.lists);
  }

  taskById(id: string | null): Task | undefined {
    if (!id) return undefined;
    return this.tasks.find((task) => task.id === id);
  }

  get selectedTask(): Task | undefined {
    return this.taskById(this.selectedTaskId);
  }

  listById(id: string): TodoList | undefined {
    return this.lists.find((list) => list.id === id);
  }

  listName(id: string): string {
    return listNameOf(this.lists, id);
  }

  tagById(id: string): Tag | undefined {
    return this.tags.find((tag) => tag.id === id);
  }

  tagName(id: string): string {
    return this.tagById(id)?.name ?? id;
  }

  tagText(id: string): string {
    return `#${this.tagName(id)}`;
  }

  /** 派生视图计算都在 lib/selectors.ts；这里只做转发，组件调用方式不变。 */
  private get selectorContext(): SelectorContext {
    return {
      tasks: this.tasks,
      lists: this.lists,
      tags: this.tags,
      activeListId: this.activeListId,
      activeTagId: this.activeTagId,
      search: this.search,
      doneLimit: this.doneLimit,
      statsRange: this.statsRange,
      view: this.view,
      now: this.currentTime,
      showDisabledBranches: this.showDisabledBranches
    };
  }

  get doneWindowDays(): number | null {
    return doneWindowDays(this.selectorContext);
  }

  countForList(id: string): number {
    return countForList(this.selectorContext, id);
  }

  countForTag(id: string): number {
    return countForTag(this.selectorContext, id);
  }

  /** 系统级分类（由清单派生）。 */
  get categoryTags(): Tag[] {
    return categoryTags(this.selectorContext);
  }

  /** 用户附加标签（标签管理界面只操作这一组）。 */
  get userTags(): Tag[] {
    return userTags(this.selectorContext);
  }

  get sidebarTags(): Tag[] {
    return sidebarTags(this.selectorContext);
  }

  get scopedTasks(): Task[] {
    return scopedTasks(this.selectorContext);
  }

  get viewTasks(): Task[] {
    return viewTasks(this.selectorContext);
  }

  get rangeTasks(): Task[] {
    return rangeTasks(this.selectorContext);
  }

  get searchResults(): Task[] | null {
    return searchResults(this.selectorContext);
  }

  get groups(): TaskGroup[] {
    return groups(this.selectorContext);
  }

  get hasScopedTasks(): boolean {
    return hasScopedTasks(this.selectorContext);
  }

  get progress(): { done: number; total: number; pct: number } {
    return progress(this.selectorContext);
  }

  get todayTasks(): Task[] {
    return todayTasks(this.selectorContext);
  }

  get stickyTasks(): Task[] {
    return stickyTasks(this.selectorContext);
  }

  get todayRemaining(): Task[] {
    return todayRemaining(this.selectorContext);
  }
  get allListId(): string {
    return ALL_LIST_ID;
  }

  get activeListName(): string {
    if (this.activeListId === this.allListId) return '全部';
    return this.listName(this.activeListId);
  }

  get headerTitle(): string {
    if (this.search.trim()) return '搜索结果';
    if (this.activeTagId) return `#${this.tagName(this.activeTagId)}`;
    return this.activeListName;
  }

  /* ------------------------------- 视图状态 ------------------------------- */

  setActiveList(id: string): void {
    this.activeListId = id;
    this.activeTagId = null;
    this.globalHistory = false;
    this.doneLimit = 5;
    this.view = 'today';
    this.search = '';
  }

  setTagFilter(id: string): void {
    this.activeTagId = this.activeTagId === id ? null : id;
    this.activeListId = this.todayListId;
    this.globalHistory = false;
    this.doneLimit = 5;
    this.view = 'today';
  }

  /** 全部清单里展开更多已完成任务（每次追加 7 条）。 */
  loadMoreDone(): void {
    this.doneLimit += 7;
  }

  openTask(id: string, tab: DrawerTab = 'detail'): void {
    this.selectedTaskId = id;
    this.drawerOpen = true;
    this.drawerTab = tab;
    this.globalHistory = false;
  }

  closeDrawer(): void {
    this.drawerOpen = false;
    this.selectedTaskId = null;
  }

  toggleGroup(key: string): void {
    this.collapsedGroups[key] = !this.collapsedGroups[key];
  }

  toggleStickyMode(): void {
    this.stickyMode = !this.stickyMode;
    if (this.stickyMode) {
      this.contextMenu = null;
      this.drawerOpen = false;
    }
  }

  showGlobalHistory(): void {
    this.globalHistory = true;
    this.drawerOpen = false;
    this.activeTagId = null;
    this.search = '';
  }

  /* ----------------------------- 工作区 ----------------------------- */

  /** 切换或删除工作区后统一重置作用域内的筛选与浮层状态。 */
  private resetWorkspaceScopedState(): void {
    this.activeTagId = null;
    this.search = '';
    this.globalHistory = false;
    this.drawerOpen = false;
    this.selectedTaskId = null;
    this.view = 'today';
  }

  async setActiveWorkspace(id: string): Promise<void> {
    if (id === this.activeWorkspaceId) return;
    this.activeWorkspaceId = id;
    this.resetWorkspaceScopedState();

    if (isTauri) {
      try {
        await ipc.setActiveWorkspace(id);
        await this.refresh();
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }

    this.applyBrowserWorkspace(id);
  }

  private applyBrowserWorkspace(id: string): void {
    // 浏览器预览与 Tauri 保持一致：预设清单与标签，但不注入任何演示任务。
    this.tasks = [];
    this.history = [];
    const prefix = id === 'ws-me' ? 'me' : id;
    this.lists = presetLists(prefix);
    this.tags = [...presetCategoryTags(prefix), ...presetTags(prefix)];
    this.activeListId = this.todayListId;
  }

  get canDeleteWorkspace(): boolean {
    return this.workspaces.length > 1;
  }

  async createWorkspace(name: string): Promise<Workspace | null> {
    const clean = name.trim();
    if (!clean) {
      this.showToast('工作区名称不能为空', 'error');
      return null;
    }
    if (Array.from(clean).length > 24) {
      this.showToast('工作区名称需为 1–24 个字符', 'error');
      return null;
    }
    if (isTauri) {
      try {
        const created = await ipc.createWorkspace(clean);
        this.activeWorkspaceId = created.id;
        this.resetWorkspaceScopedState();
        await this.refresh();
        this.showToast(`已创建并切换到「${created.name}」`);
        return created;
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
        return null;
      }
    }
    const created: Workspace = { id: uid('ws'), name: clean };
    this.workspaces = [...this.workspaces, created];
    await this.setActiveWorkspace(created.id);
    this.showToast(`已创建并切换到「${clean}」`);
    return created;
  }

  async renameWorkspace(id: string, name: string): Promise<void> {
    const clean = name.trim();
    if (!clean) {
      this.showToast('工作区名称不能为空', 'error');
      return;
    }
    if (Array.from(clean).length > 24) {
      this.showToast('工作区名称需为 1–24 个字符', 'error');
      return;
    }
    if (isTauri) {
      try {
        await ipc.renameWorkspace(id, clean);
        await this.refresh();
        this.showToast('已重命名工作区');
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }
    this.workspaces = this.workspaces.map((workspace) =>
      workspace.id === id ? { ...workspace, name: clean } : workspace
    );
    this.showToast('已重命名工作区');
  }

  async deleteWorkspace(id: string): Promise<boolean> {
    if (this.workspaces.length <= 1) {
      this.showToast('至少需要保留一个工作区', 'error');
      return false;
    }
    const target = this.workspaces.find((workspace) => workspace.id === id);
    if (!target) return false;

    if (isTauri) {
      try {
        const nextActive = await ipc.deleteWorkspace(id);
        if (nextActive !== this.activeWorkspaceId) {
          this.activeWorkspaceId = nextActive;
          this.resetWorkspaceScopedState();
        }
        await this.refresh();
        this.showToast(`已删除工作区「${target.name}」`);
        return true;
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
        return false;
      }
    }

    const remaining = this.workspaces.filter((workspace) => workspace.id !== id);
    this.workspaces = remaining;
    if (this.activeWorkspaceId === id) {
      const next = remaining[0];
      this.activeWorkspaceId = next?.id ?? '';
      this.resetWorkspaceScopedState();
      if (next) this.applyBrowserWorkspace(next.id);
    }
    this.showToast(`已删除工作区「${target.name}」`);
    return true;
  }

  /* ------------------------------- 写入 ------------------------------- */

  private pushOp(input: {
    task: Task;
    action: string;
    source?: Source;
    actor?: string;
    field?: TaskField | 'create' | 'subtask';
    oldValue?: unknown;
    newValue?: unknown;
    diff?: HistoryOp['diff'];
    undoable?: boolean;
    model?: string;
    timeLabel?: string;
  }): void {
    const source = input.source ?? 'human';
    this.history.unshift({
      id: uid('op'),
      taskId: input.task.id,
      taskTitle: input.task.title,
      at: Date.now(),
      timeLabel: input.timeLabel ?? timeLabelNow(),
      actor: input.actor ?? (source === 'ai' ? 'AI 助手' : '我'),
      source,
      action: input.action,
      field: input.field,
      oldValue: input.oldValue,
      newValue: input.newValue,
      diff: input.diff,
      undoable: input.undoable ?? false,
      model: input.model ?? (source === 'ai' ? this.settings.aiModel : undefined)
    });
  }

  async toggleTask(id: string): Promise<void> {
    const task = this.taskById(id);
    if (!task) return;
    const next = task.status === 'done' ? 'todo' : 'done';

    if (isTauri) {
      try {
        await ipc.updateTaskField(id, 'status', next);
        await this.refresh();
        this.showToast(next === 'done' ? '已完成，已移入「已完成」' : '已恢复为待办');
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }

    assignField(task, 'status', next);
    this.pushOp({
      task,
      action: next === 'done' ? '完成了任务' : '恢复为待办',
      field: 'status',
      oldValue: next === 'done' ? 'todo' : 'done',
      newValue: next,
      diff: {
        kind: 'change',
        field: 'status',
        text: 'status: ',
        oldText: statusLabel(next === 'done' ? 'todo' : 'done'),
        newText: statusLabel(next)
      }
    });
    this.showToast(next === 'done' ? '已完成，已移入「已完成」' : '已恢复为待办');
  }

  async createTask(input: NewTaskInput): Promise<Task | null> {
    const source = input.source ?? 'human';
    const title = input.title.trim() || '未命名任务';
    // 所有创建入口（快速新建 / 便利贴 / AI）统一在 store 层补齐开始时间，
    // Rust 侧的默认值仅作为防御性兜底。
    const startAt = input.startAt ?? new Date().toISOString();
    const categoryIds = taskCategorySelection(this.lists, input.categoryIds, input.listId ?? this.activeListId);
    const listId = categoryIds[0];
    if (!listId) {
      this.showToast('请先创建清单', 'error');
      return null;
    }
    const allowedTagIds = new Set(this.userTags.map((tag) => tag.id));
    const tagIds = [...new Set((input.tagIds ?? []).filter((id) => allowedTagIds.has(id)))];
    const parentTaskId = input.parentTaskId?.trim() || null;

    if (isTauri) {
      try {
        const createdId = await ipc.createTask({
          title,
          notes: input.notes ?? '',
          startAt,
          dueAt: input.dueAt ?? null,
          remindAt: input.remindAt ?? null,
          priority: input.priority ?? this.settings.defaultPriority,
          listId,
          categoryIds,
          tagIds,
          source,
          subtasks: input.subtasks ?? [],
          model: input.model,
          parentTaskId: input.parentTaskId ?? null,
          branchOrder: input.branchOrder ?? null
        });
        await this.refresh();
        return this.taskById(createdId) ?? null;
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
        return null;
      }
    }

    const task: Task = {
      id: uid('task'),
      title,
      notes: input.notes ?? '',
      startAt,
      dueAt: input.dueAt ?? null,
      remindAt: input.remindAt ?? null,
      priority: input.priority ?? this.settings.defaultPriority,
      status: 'todo',
      listId,
      categoryIds,
      tagIds,
      subtasks: (input.subtasks ?? []).map((text) => ({ id: uid('sub'), text, done: false })),
      source,
      createdAt: new Date().toISOString(),
      completedAt: null,
      order: this.tasks.length,
      model: input.model,
      // 浏览器预览没有树投影：按新建约定就地补父子字段与位置，界面行为与桌面端一致。
      parent_task_id: parentTaskId,
      parent_id: parentTaskId,
      branch_order: parentTaskId ? nextBranchOrder(this.tasks, parentTaskId) : undefined
    };
    this.tasks.unshift(task);
    this.tasks.forEach((item, index) => {
      item.order = index;
    });
    this.pushOp({
      task,
      action: source === 'ai' ? 'AI 创建了任务' : '创建了任务',
      source,
      field: 'create',
      newValue: task.id,
      undoable: true,
      diff: { kind: 'set', field: 'title', text: 'title = ', newText: `"${truncate(title, 26)}"` }
    });
    return task;
  }

  async saveDraft(draft: Task): Promise<void> {
    const original = this.taskById(draft.id);
    if (!original) return;

    const fields: { field: TaskField; action: string; label: string }[] = [
      { field: 'title', action: '修改了标题', label: 'title' },
      { field: 'notes', action: '修改了备注', label: 'notes' },
      { field: 'startAt', action: '修改了开始时间', label: 'start_at' },
      { field: 'dueAt', action: '修改了截止时间', label: 'due_at' },
      { field: 'remindAt', action: '修改了提醒时间', label: 'remind_at' },
      { field: 'priority', action: '修改了优先级', label: 'priority' },
      { field: 'status', action: '更新了完成状态', label: 'status' },
      { field: 'listId', action: '移动了清单', label: 'list_id' },
      { field: 'categoryIds', action: '修改了分类', label: 'category_ids' }
    ];

    const changes: {
      field: TaskField;
      action: string;
      kind: 'set' | 'change';
      oldText: string;
      newText: string;
      oldValue: unknown;
      newValue: unknown;
    }[] = [];

    for (const meta of fields) {
      const oldValue = fieldValue(original, meta.field);
      const newValue = fieldValue(draft, meta.field);
      if (JSON.stringify(oldValue) === JSON.stringify(newValue)) continue;
      changes.push({
        field: meta.field,
        action: meta.action,
        kind: oldValue === null || oldValue === '' ? 'set' : 'change',
        oldText: this.displayValue(meta.field, oldValue),
        newText: this.displayValue(meta.field, newValue),
        oldValue,
        newValue
      });
    }

    const addedTags = draft.tagIds.filter((id) => !original.tagIds.includes(id));
    const removedTags = original.tagIds.filter((id) => !draft.tagIds.includes(id));

    if (isTauri) {
      try {
        for (const change of changes) {
          await ipc.updateTaskField(original.id, change.field, change.newValue ?? null);
        }
        if (addedTags.length || removedTags.length) {
          await ipc.updateTaskField(original.id, 'tagIds', draft.tagIds);
        }
        const count = changes.length + addedTags.length + removedTags.length;
        await this.refresh();
        this.showToast(count ? `已保存 ${count} 项修改` : '没有需要保存的修改', count ? 'ok' : 'info');
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }

    for (const change of changes) {
      assignField(original, change.field, fieldValue(draft, change.field));
      this.pushOp({
        task: original,
        action: change.action,
        field: change.field,
        oldValue: change.oldValue,
        newValue: change.newValue,
        diff: {
          kind: change.kind,
          field: change.field,
          text:
            change.kind === 'set'
              ? `${this.fieldLabel(change.field)} = `
              : `${this.fieldLabel(change.field)}: `,
          oldText: change.kind === 'change' ? change.oldText : undefined,
          newText: change.newText
        }
      });
    }

    for (const tagId of addedTags) {
      this.pushOp({
        task: original,
        action: '添加了标签',
        diff: { kind: 'add', field: 'tagIds', text: '__tag += ', newText: `#${this.tagName(tagId)}` }
      });
    }
    for (const tagId of removedTags) {
      this.pushOp({
        task: original,
        action: '移除了标签',
        diff: { kind: 'remove', field: 'tagIds', text: '__tag -= ', newText: `#${this.tagName(tagId)}` }
      });
    }
    if (addedTags.length || removedTags.length) {
      original.tagIds = [...draft.tagIds];
    }

    const count = changes.length + addedTags.length + removedTags.length;
    this.showToast(count ? `已保存 ${count} 项修改` : '没有需要保存的修改', count ? 'ok' : 'info');
  }

  private fieldLabel(field: TaskField): string {
    const map: Record<TaskField, string> = {
      title: 'title',
      notes: 'notes',
      startAt: 'start_at',
      dueAt: 'due_at',
      remindAt: 'remind_at',
      priority: 'priority',
      status: 'status',
      listId: 'list_id',
      categoryIds: 'category_ids',
      tagIds: '__tag'
    };
    return map[field];
  }

  private displayValue(field: TaskField, value: unknown): string {
    switch (field) {
      case 'priority':
        return priorityLabel(value as Priority);
      case 'status':
        return statusLabel(value as Task['status']);
      case 'startAt':
      case 'dueAt':
      case 'remindAt':
        return formatDueLong((value as string | null) ?? null);
      case 'listId':
        return this.listName(String(value));
      case 'tagIds':
        return (value as string[]).map((id) => `#${this.tagName(id)}`).join(' ');
      case 'notes':
        return truncate(String(value ?? ''), 22) || '空';
      default:
        return String(value ?? '');
    }
  }

  async deleteTask(id: string): Promise<void> {
    const task = this.taskById(id);
    if (!task) return;
    if (this.childTaskCount(id) > 0) {
      this.openTask(id);
      this.showToast('请在任务详情中选择如何处理下级任务', 'info');
      return;
    }
    if (isTauri) {
      try {
        await ipc.deleteTask(id);
        await this.refresh();
        if (this.selectedTaskId === id) this.closeDrawer();
        this.showToast(`已删除「${truncate(task.title, 12)}」`, 'info');
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }
    this.tasks = this.tasks.filter((item) => item.id !== id);
    if (this.selectedTaskId === id) this.closeDrawer();
    this.showToast(`已删除「${truncate(task.title, 12)}」`, 'info');
  }

  async postponeTask(id: string): Promise<void> {
    const task = this.taskById(id);
    if (!task) return;
    const oldValue = task.dueAt;
    const next = new Date();
    next.setDate(next.getDate() + 1);
    if (task.dueAt) {
      const old = new Date(task.dueAt);
      next.setHours(old.getHours(), old.getMinutes(), 0, 0);
    } else {
      next.setHours(18, 0, 0, 0);
    }
    const nextIso = next.toISOString();

    if (isTauri) {
      try {
        await ipc.updateTaskField(id, 'dueAt', nextIso);
        await this.refresh();
        this.showToast('已延期到明天');
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }

    task.dueAt = nextIso;
    this.pushOp({
      task,
      action: '延期到明天',
      field: 'dueAt',
      oldValue,
      newValue: task.dueAt,
      diff: {
        kind: 'change',
        field: 'dueAt',
        text: 'due_at: ',
        oldText: formatDueLong(oldValue),
        newText: formatDueLong(task.dueAt)
      }
    });
    this.showToast('已延期到明天');
  }

  /**
   * 日历拖拽改期：只写 `due_at`，保留原 HH:mm；没有截止时间时落到 09:00。
   * 不联动 `remind_at`，提醒语义保持独立。
   */
  async rescheduleTask(taskId: string, dayIso: string): Promise<void> {
    const task = this.taskById(taskId);
    if (!task) return;
    const target = new Date(dayIso);
    if (Number.isNaN(target.getTime())) return;
    if (task.dueAt) {
      const old = new Date(task.dueAt);
      if (!Number.isNaN(old.getTime())) {
        target.setHours(old.getHours(), old.getMinutes(), 0, 0);
      }
    } else {
      target.setHours(9, 0, 0, 0);
    }
    const nextIso = target.toISOString();
    if (task.dueAt && new Date(task.dueAt).getTime() === target.getTime()) return;
    const label = `${target.getMonth() + 1}月${target.getDate()}日`;

    if (isTauri) {
      try {
        await ipc.updateTaskField(taskId, 'dueAt', nextIso);
        await this.refresh();
        this.showToast(`已改期到${label}`);
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }

    const oldValue = task.dueAt;
    task.dueAt = nextIso;
    this.pushOp({
      task,
      action: '修改了截止时间',
      field: 'dueAt',
      oldValue,
      newValue: nextIso,
      diff: {
        kind: oldValue ? 'change' : 'set',
        field: 'dueAt',
        text: 'due_at: ',
        oldText: oldValue ? formatDueLong(oldValue) : undefined,
        newText: formatDueLong(nextIso)
      }
    });
    this.showToast(`已改期到${label}`);
  }

  async toggleSubtask(taskId: string, subtaskId: string): Promise<void> {
    const task = this.taskById(taskId);
    const subtask = task?.subtasks.find((item) => item.id === subtaskId);
    if (!task || !subtask) return;

    if (isTauri) {
      try {
        await ipc.toggleSubtask(taskId, subtaskId);
        await this.refresh();
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }

    subtask.done = !subtask.done;
    this.pushOp({
      task,
      action: subtask.done ? '完成了子任务' : '恢复子任务',
      field: 'subtask',
      diff: {
        kind: 'change',
        field: 'subtask',
        text: '__subtask: ',
        oldText: subtask.done ? '未完成' : '已完成',
        newText: subtask.done ? '已完成' : '未完成'
      }
    });
  }

  async addSubtask(taskId: string, text: string): Promise<Subtask | null> {
    const task = this.taskById(taskId);
    const clean = text.trim();
    if (!task || !clean) return null;

    if (isTauri) {
      try {
        const createdId = await ipc.addSubtask(taskId, clean);
        await this.refresh();
        return this.taskById(taskId)?.subtasks.find((item) => item.id === createdId) ?? null;
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
        return null;
      }
    }

    const subtask: Subtask = { id: uid('sub'), text: clean, done: false };
    task.subtasks.push(subtask);
    this.pushOp({
      task,
      action: '添加了子任务',
      diff: {
        kind: 'add',
        field: 'subtask',
        text: '__subtask += ',
        newText: `"${truncate(clean, 18)}"`
      }
    });
    return subtask;
  }

  async removeSubtask(taskId: string, subtaskId: string): Promise<void> {
    const task = this.taskById(taskId);
    if (!task) return;
    const subtask = task.subtasks.find((item) => item.id === subtaskId);
    if (!subtask) return;

    if (isTauri) {
      try {
        await ipc.removeSubtask(taskId, subtaskId);
        await this.refresh();
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }

    task.subtasks = task.subtasks.filter((item) => item.id !== subtaskId);
    this.pushOp({
      task,
      action: '删除了子任务',
      diff: {
        kind: 'remove',
        field: 'subtask',
        text: '__subtask -= ',
        newText: `"${truncate(subtask.text, 18)}"`
      }
    });
  }

  /* ------------------------- 复杂任务树命令 ------------------------- */

  /** 演示模式（浏览器）下按与 Rust 投影相同的口径重算有效启用与进度。 */
  private recomputeBranchState(): void {
    const byId = new Map(this.tasks.map((task) => [task.id, task]));
    const effective = new Map<string, boolean>();
    const resolve = (task: Task, guard: number): boolean => {
      const cached = effective.get(task.id);
      if (cached !== undefined) return cached;
      const parent = task.parent_id ? byId.get(task.parent_id) : undefined;
      // 祖先链理论上无环；guard 只防脏数据把演示模式卡死。
      const inherited = parent && guard > 0 ? resolve(parent, guard - 1) : true;
      const value = task.branch_enabled !== false && inherited;
      effective.set(task.id, value);
      return value;
    };
    for (const task of this.tasks) resolve(task, this.tasks.length);
    for (const task of this.tasks) {
      task.effective_enabled = effective.get(task.id) ?? true;
      const counted = this.tasks.filter(
        (item) => item.parent_id === task.id && item.effective_enabled !== false
      );
      task.progress_total = counted.length + task.subtasks.length;
      task.progress_done =
        counted.filter((item) => item.status === 'done').length +
        task.subtasks.filter((step) => step.done).length;
    }
  }

  /** 设置或解除父归属：不拷贝业务字段，任务 ID、清单、日期、提醒与历史都保留。 */
  async setTaskParent(taskId: string, parentTaskId: string | null): Promise<void> {
    const task = this.taskById(taskId);
    if (!task) return;
    if (parentTaskId && !this.taskById(parentTaskId)) return;

    if (isTauri) {
      try {
        await ipc.setTaskParent(taskId, parentTaskId);
        await this.refresh();
        this.showToast(parentTaskId ? '已绑定到所选任务' : '已解除归属', 'ok');
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }

    task.parent_task_id = parentTaskId;
    task.parent_id = parentTaskId;
    this.recomputeBranchState();
    this.showToast(parentTaskId ? '已绑定到所选任务' : '已解除归属', 'ok');
  }

  /** 切换分支开关；关闭的分支仍可查看，但退出活动待办、进度统计与提醒。 */
  async setBranchEnabled(taskId: string, enabled: boolean): Promise<void> {
    const task = this.taskById(taskId);
    if (!task) return;

    if (isTauri) {
      try {
        await ipc.setBranchEnabled(taskId, enabled);
        await this.refresh();
        this.showToast(enabled ? '已启用该分支' : '已关闭该分支', 'ok');
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }

    task.branch_enabled = enabled;
    this.recomputeBranchState();
    this.showToast(enabled ? '已启用该分支' : '已关闭该分支', 'ok');
  }

  /**
   * 把清单步骤提升为完整子任务：新建任务 + 移除原步骤是一组不可分的写入，
   * Rust 侧在单个本地事务里完成；`expectedText` 用于检测提交前内容已变化。
   */
  async promoteChecklistStep(
    taskId: string,
    subtaskId: string,
    expectedText?: string | null
  ): Promise<string | null> {
    const task = this.taskById(taskId);
    const step = task?.subtasks.find((item) => item.id === subtaskId);
    if (!task || !step) return null;

    if (isTauri) {
      try {
        const promotedId = await ipc.promoteChecklistStep(taskId, subtaskId, expectedText ?? step.text);
        await this.refresh();
        this.showToast('已提升为完整子任务', 'ok');
        return promotedId;
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
        return null;
      }
    }

    const index = task.subtasks.findIndex((item) => item.id === subtaskId);
    const promoted: Task = {
      id: uid('task'),
      title: step.text,
      notes: '',
      startAt: new Date().toISOString(),
      dueAt: null,
      remindAt: null,
      priority: 'mid',
      status: step.done ? 'done' : 'todo',
      listId: task.listId,
      categoryIds: [...task.categoryIds],
      tagIds: [],
      subtasks: [],
      source: task.source,
      createdAt: new Date().toISOString(),
      completedAt: step.done ? new Date().toISOString() : null,
      order: this.tasks.length,
      parent_task_id: task.id,
      parent_id: task.id,
      branch_enabled: true,
      effective_enabled: true,
      branch_order: index
    };
    task.subtasks = task.subtasks.filter((item) => item.id !== subtaskId);
    this.tasks.push(promoted);
    this.recomputeBranchState();
    this.showToast('已提升为完整子任务', 'ok');
    return promoted.id;
  }

  /**
   * 删除任务分支。
   *
   * `promote` 只删当前任务并把直属完整子任务提升一级，`cascade` 删整棵子树。
   * `expectedChildIds` 是界面提交时看到的直属子任务集合，由 Rust 按提交时的
   * 投影比对，不一致返回 `tree_conflict`，避免按过期范围误删。
   */
  async deleteTaskBranch(taskId: string, mode: 'promote' | 'cascade'): Promise<boolean> {
    const task = this.taskById(taskId);
    if (!task) return false;
    const expectedChildIds = this.tasks
      .filter((item) => item.parent_id === taskId)
      .map((item) => item.id);

    if (isTauri) {
      try {
        await ipc.deleteTaskBranch(taskId, mode, expectedChildIds);
        await this.refresh();
        if (this.selectedTaskId === taskId) this.closeDrawer();
        this.showToast(mode === 'promote' ? '已删除当前任务并提升直属子任务' : '已删除整个分支', 'ok');
        return true;
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
        return false;
      }
    }

    const removed = new Set<string>(
      mode === 'cascade' ? [taskId, ...descendantTaskIds(this.tasks, taskId)] : [taskId]
    );
    for (const childId of expectedChildIds) {
      const child = this.taskById(childId);
      if (!child) continue;
      child.parent_task_id = task.parent_id ?? null;
      child.parent_id = task.parent_id ?? null;
    }
    this.tasks = this.tasks.filter((item) => !removed.has(item.id));
    this.recomputeBranchState();
    if (this.selectedTaskId && removed.has(this.selectedTaskId)) this.closeDrawer();
    this.showToast(mode === 'promote' ? '已删除当前任务并提升直属子任务' : '已删除整个分支', 'ok');
    return true;
  }

  /** 设置任务级默认视图；传 null 清除，退回个人「上次使用」。 */
  async setTaskViewDefault(taskId: string, view: BranchViewMode | null): Promise<void> {
    const task = this.taskById(taskId);
    if (!task) return;

    if (isTauri) {
      try {
        await ipc.setTaskViewDefault(taskId, view);
        await this.refresh();
        this.showToast(view ? '已设为该任务的默认视图' : '已清除任务默认视图', 'ok');
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }

    task.branch_view_default = view;
    this.showToast(view ? '已设为该任务的默认视图' : '已清除任务默认视图', 'ok');
  }

  /** 该任务的直属子项（完整子任务 + 清单步骤混排，清单步骤排在同位置前面）。 */
  branchChildrenOf(taskId: string) {
    const task = this.taskById(taskId);
    return task ? branchChildren(this.tasks, task) : [];
  }

  /**
   * 调整同一父任务下直接子项的顺序（完整子任务与清单步骤混排）。
   *
   * 桌面端由 Rust 取相邻两项中间值、精度不足时批量等距重排；浏览器演示模式
   * 按目标下标等距重写本机数据，保证演示交互一致。
   */
  async moveBranchChild(parentId: string, childId: string, targetIndex: number): Promise<void> {
    if (isTauri) {
      try {
        await ipc.moveBranchChild(parentId, childId, targetIndex);
        await this.refresh();
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }

    const parent = this.taskById(parentId);
    if (!parent) return;
    const updates = reorderBranchChildren(branchChildren(this.tasks, parent), childId, targetIndex);
    if (updates.length === 0) return;
    for (const item of updates) {
      if (item.kind === 'step') {
        const step = parent.subtasks.find((entry) => entry.id === item.id);
        if (step) step.order = item.order;
      } else {
        const task = this.taskById(item.id);
        if (task) task.branch_order = item.order;
      }
    }
    this.showToast('已调整子项顺序', 'info');
  }

  /** 直属完整子任务数量，界面上用来提示删除范围。 */
  childTaskCount(taskId: string): number {
    return this.tasks.filter((task) => task.parent_id === taskId).length;
  }

  /** 被关闭分支限制的任务数量，列表据此提示「显示已关闭」。 */
  get hiddenBranchTaskCount(): number {
    return this.tasks.filter((task) => !isBranchEnabled(task)).length;
  }

  /**
   * 当前视图范围内被隐藏的关闭分支任务（日历、统计的「显示已关闭」入口）。
   *
   * 与 `hiddenBranchTaskCount` 的区别：那个数的是整个工作区，这里遵守侧栏
   * 的清单 / 标签 / 今天范围，入口上的数字才和点开后新增的条目对得上。
   */
  get hiddenBranchTasks(): Task[] {
    return hiddenBranchTasks(this.selectorContext);
  }

  /** 统计范围内被隐藏的关闭分支任务（数字与打开开关后新增的条目一致）。 */
  get hiddenBranchRangeTasks(): Task[] {
    return hiddenBranchRangeTasks(this.selectorContext);
  }

  async reorderTask(draggedId: string, targetId: string): Promise<void> {
    if (draggedId === targetId) return;

    if (isTauri) {
      try {
        await ipc.reorderTask(draggedId, targetId);
        await this.refresh();
        this.showToast('已调整任务顺序', 'info');
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }

    const from = this.tasks.findIndex((task) => task.id === draggedId);
    const to = this.tasks.findIndex((task) => task.id === targetId);
    if (from < 0 || to < 0) return;
    const [moved] = this.tasks.splice(from, 1);
    this.tasks.splice(to, 0, moved);
    this.tasks.forEach((task, index) => {
      task.order = index;
    });
    this.showToast('已调整任务顺序', 'info');
  }

  async undoOp(op: HistoryOp): Promise<void> {
    if (!op.field || op.undone) return;

    if (isTauri) {
      try {
        await ipc.undoOp(op.id);
        await this.refresh();
        this.showToast('已生成更高 HLC 的撤销 op');
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }

    const task = this.taskById(op.taskId);
    if (!task) {
      this.showToast('任务已不存在，无法撤销', 'error');
      return;
    }

    this.history.unshift({
      id: uid('op'),
      taskId: task.id,
      taskTitle: task.title,
      at: Date.now(),
      timeLabel: timeLabelNow(),
      actor: '我',
      source: 'human',
      action: '生成了撤销 op',
      diff: { kind: 'set', field: 'undo', text: '反向 op · ', newText: `撤销 ${op.id}` }
    });

    if (op.field === 'create') {
      this.tasks = this.tasks.filter((item) => item.id !== task.id);
      if (this.selectedTaskId === task.id) this.closeDrawer();
    } else if (op.field !== 'subtask') {
      assignField(task, op.field, op.oldValue);
    }

    op.undone = true;
    this.showToast('已生成更高 HLC 的撤销 op');
  }

  /* ------------------------------ 成员 ------------------------------ */

  async updateMemberRole(userId: string, role: Role): Promise<void> {
    if (isTauri) {
      try {
        await ipc.updateMemberRole(this.activeWorkspaceId, userId, role);
        await this.refresh();
        this.showToast('成员角色已更新');
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }
    this.allMembers = this.allMembers.map((member) =>
      member.id === userId && member.workspaceId === this.activeWorkspaceId
        ? { ...member, role }
        : member
    );
    this.showToast('成员角色已更新（预览内存）', 'info');
  }

  async removeMember(userId: string): Promise<void> {
    if (isTauri) {
      try {
        await ipc.removeMember(this.activeWorkspaceId, userId);
        await this.refresh();
        this.showToast('已移除成员');
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }
    this.allMembers = this.allMembers.filter(
      (member) => !(member.id === userId && member.workspaceId === this.activeWorkspaceId)
    );
    this.showToast('已移除成员（预览内存）', 'info');
  }

  async inviteMember(name: string, email: string, role: Role): Promise<void> {
    if (isTauri) {
      try {
        await ipc.inviteMember(this.activeWorkspaceId, name, email, role);
        await this.refresh();
        this.showToast(`已添加成员「${name}」`);
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }
    this.showToast('邀请链接已复制（浏览器预览不持久化）', 'info');
  }

  /* ------------------------------- 便利贴 ------------------------------- */

  async openQuickAddWindow(): Promise<void> {
    if (!isTauri) {
      this.quickAddOpen = true;
      return;
    }
    try {
      await ipc.openQuickAddWindow();
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  async openStickyMainWindow(): Promise<void> {
    if (!isTauri) {
      this.toggleStickyMode();
      return;
    }
    try {
      await ipc.openStickyWindow('main');
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  async openFloatingStickyWindow(focusTaskId?: string): Promise<void> {
    if (!isTauri) {
      this.addFloatingSticky(focusTaskId);
      return;
    }
    try {
      await ipc.openStickyWindow('floating', focusTaskId);
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  async closeStickyWindow(label: string): Promise<void> {
    if (!isTauri) return;
    try {
      await ipc.closeStickyWindow(label);
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  async showMainWindow(): Promise<void> {
    if (!isTauri) {
      this.expandFromSticky();
      return;
    }
    try {
      await ipc.showMainWindow();
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  addFloatingSticky(focusTaskId?: string): void {
    if (this.floatingStickies.length >= 5) {
      this.showToast('同时最多 5 个便利贴，请先关闭一个', 'error');
      return;
    }
    this.floatingStickies.push({ id: uid('sticky'), focusTaskId });
    this.showToast(focusTaskId ? '已钉为便利贴' : '已打开新的便利贴', 'ok');
  }

  closeFloatingSticky(id: string): void {
    this.floatingStickies = this.floatingStickies.filter((sticky) => sticky.id !== id);
  }

  expandFromSticky(): void {
    this.stickyMode = false;
    this.floatingStickies = [];
  }

  /* ------------------------------- AI ------------------------------- */

  async aiCreateTasks(plan: AiPlanItem[], model = this.settings.aiModel || 'ai'): Promise<void> {
    if (!plan.length) return;
    for (const item of plan) {
      await this.createTask({
        title: item.title,
        notes: item.notes,
        priority: item.priority,
        listId: item.listId,
        dueAt: item.dueAt,
        tagIds: item.tagIds,
        subtasks: item.subtasks,
        source: 'ai',
        model
      });
    }
    this.showToast(`AI 已写入 ${plan.length} 条任务，可撤销`, 'ok');
  }

  /**
   * 执行 AI 意图操作。Tauri 模式下一次事务写入并返回 op_id，
   * 便于用 toast 的「撤销」批量反向；浏览器预览只演示纯前端能表达的部分。
   */
  async applyAiOperations(operations: AiOperation[]): Promise<boolean> {
    if (!operations.length) return false;

    if (!isTauri) {
      let applied = 0;
      for (const op of operations) {
        if (op.op === 'create_task') {
          await this.createTask({
            title: op.title,
            notes: op.notes,
            priority: op.priority,
            listId: op.listId,
            dueAt: op.dueAt,
            tagIds: op.tagIds,
            subtasks: op.subtasks,
            source: 'ai'
          });
          applied += 1;
        } else if (op.op === 'update_fields') {
          const task = this.taskById(op.taskId);
          if (!task) continue;
          for (const [key, value] of Object.entries(op.patch)) {
            const field = (
              {
                start_at: 'startAt',
                due_at: 'dueAt',
                remind_at: 'remindAt',
                list_id: 'listId'
              } as Record<string, string>
            )[key] ?? key;
            if (
              ['title', 'notes', 'startAt', 'dueAt', 'remindAt', 'priority', 'listId'].includes(
                field
              )
            ) {
              assignField(task, field as TaskField, value);
            }
          }
          applied += 1;
        }
      }
      this.showToast(`预览模式：已应用 ${applied} 项（不写入 op_log）`, 'info');
      return applied > 0;
    }

    try {
      const result = await ipc.aiApplyPlan(operations);
      await this.refresh();
      this.showToast(`AI 已执行 ${result.affectedTaskIds.length} 项操作`, 'ok', {
        label: '撤销',
        run: () => {
          void this.undoAiOperations(result.opIds);
        }
      });
      return true;
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
      return false;
    }
  }

  async undoAiOperations(opIds: string[]): Promise<void> {
    if (!isTauri || !opIds.length) return;
    try {
      const count = await ipc.undoOps(opIds);
      await this.refresh();
      this.showToast(`已撤销 ${count} 条 AI 操作`);
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  async setAiKey(apiKey: string): Promise<boolean> {
    if (!isTauri) {
      this.aiKeyConfigured = apiKey.trim().length > 0;
      this.showToast('预览模式：密钥仅保存在当前会话', 'info');
      return this.aiKeyConfigured;
    }
    try {
      await ipc.setAiKey(apiKey);
      this.aiKeyConfigured = true;
      this.showToast('密钥已保存到本机安全存储');
      return true;
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
      return false;
    }
  }

  async clearAiKey(): Promise<void> {
    if (!isTauri) {
      this.aiKeyConfigured = false;
      this.showToast('已清除当前会话密钥', 'info');
      return;
    }
    try {
      await ipc.clearAiKey();
      this.aiKeyConfigured = false;
      this.showToast('已清除本机密钥');
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  /* ------------------------------ 清单 / 标签 ------------------------------ */

  async createList(name: string, color = '#3B82F6'): Promise<boolean> {
    const clean = name.trim();
    if (!clean) {
      this.showToast('清单名称不能为空', 'error');
      return false;
    }
    if (isTauri) {
      try {
        const id = await ipc.createList(clean, color);
        await this.refresh();
        this.activeListId = id;
        this.showToast(`已创建清单「${clean}」`);
        return true;
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
        return false;
      }
    }
    this.lists = [...this.lists, { id: uid('list'), name: clean, color }];
    this.showToast(`已创建清单「${clean}」（预览内存）`, 'info');
    return true;
  }

  async renameList(id: string, name: string): Promise<boolean> {
    const clean = name.trim();
    if (!clean) {
      this.showToast('清单名称不能为空', 'error');
      return false;
    }
    if (isTauri) {
      try {
        await ipc.updateListField(id, 'name', clean);
        await this.refresh();
        this.showToast('已重命名清单');
        return true;
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
        return false;
      }
    }
    this.lists = this.lists.map((list) => (list.id === id ? { ...list, name: clean } : list));
    this.showToast('已重命名清单（预览内存）', 'info');
    return true;
  }

  async updateListColor(id: string, color: string): Promise<void> {
    if (isTauri) {
      try {
        await ipc.updateListField(id, 'color', color);
        await this.refresh();
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }
    this.lists = this.lists.map((list) => (list.id === id ? { ...list, color } : list));
  }

  async deleteList(id: string): Promise<boolean> {
    const target = this.listById(id);
    if (!target) return false;
    if (target.smart) {
      this.showToast('智能清单不能删除', 'error');
      return false;
    }
    if (isTauri) {
      try {
        await ipc.deleteList(id);
        await this.refresh();
        this.showToast(`已删除清单「${target.name}」，任务已移入今天`);
        return true;
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
        return false;
      }
    }
    this.lists = this.lists.filter((list) => list.id !== id);
    this.tasks = this.tasks.map((task) =>
      task.listId === id ? { ...task, listId: this.todayListId } : task
    );
    if (this.activeListId === id) this.activeListId = this.todayListId;
    this.showToast(`已删除清单「${target.name}」（预览内存）`, 'info');
    return true;
  }

  async createTag(name: string, bg = '#EFF6FF', fg = '#2563EB'): Promise<boolean> {
    const clean = name.trim();
    if (!clean) {
      this.showToast('标签名称不能为空', 'error');
      return false;
    }
    if (isTauri) {
      try {
        await ipc.createTag(clean, bg, fg);
        await this.refresh();
        this.showToast(`已创建标签「${clean}」`);
        return true;
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
        return false;
      }
    }
    this.tags = [
      ...this.tags,
      {
        id: uid('tag'),
        name: clean,
        kind: 'tag',
        color: fg,
        bg,
        fg,
        order: 1000,
        showInSidebar: true
      }
    ];
    this.showToast(`已创建标签「${clean}」（预览内存）`, 'info');
    return true;
  }

  async renameTag(id: string, name: string): Promise<boolean> {
    const clean = name.trim();
    if (!clean) {
      this.showToast('标签名称不能为空', 'error');
      return false;
    }
    if (isTauri) {
      try {
        await ipc.updateTagField(id, 'name', clean);
        await this.refresh();
        this.showToast('已重命名标签');
        return true;
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
        return false;
      }
    }
    this.tags = this.tags.map((tag) => (tag.id === id ? { ...tag, name: clean } : tag));
    this.showToast('已重命名标签（预览内存）', 'info');
    return true;
  }

  async setTagSidebar(id: string, visible: boolean): Promise<void> {
    if (isTauri) {
      try {
        await ipc.updateTagField(id, 'showInSidebar', visible);
        await this.refresh();
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
      }
      return;
    }
    this.tags = this.tags.map((tag) =>
      tag.id === id ? { ...tag, showInSidebar: visible } : tag
    );
  }

  async deleteTag(id: string): Promise<boolean> {
    const target = this.tagById(id);
    if (!target) return false;
    if (isTauri) {
      try {
        await ipc.deleteTag(id);
        await this.refresh();
        this.showToast(`已删除标签「${target.name}」`);
        return true;
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
        return false;
      }
    }
    this.tags = this.tags.filter((tag) => tag.id !== id);
    if (this.activeTagId === id) this.activeTagId = null;
    this.showToast(`已删除标签「${target.name}」（预览内存）`, 'info');
    return true;
  }

  /* ------------------------------- 设置 ------------------------------- */

  previewTheme(theme: Theme | null): void {
    this.themePreview = theme;
  }

  async saveSettings(next: Settings): Promise<void> {
    const previous = this.settings;
    this.settings = { ...next };
    this.themePreview = null;
    if (isTauri) {
      try {
        await ipc.saveSettings(next);
        // 自启是设备级副作用，只在开关变化时写注册表。
        if (next.autoStart !== previous.autoStart) {
          await ipc.setAutostart(next.autoStart);
        }
      } catch (error) {
        this.showToast(errorMessage(error), 'error');
        return;
      }
    }
    this.showToast('设置已保存');
  }

  /** 稍后提醒：由 Rust 侧清掉触发标记并在目标时刻重新提醒。 */
  async snoozeReminder(taskId: string, minutes: number): Promise<void> {
    if (!isTauri) {
      this.showToast('浏览器预览不支持系统提醒', 'info');
      return;
    }
    try {
      await ipc.snoozeReminder(taskId, minutes);
      this.showToast(minutes >= 60 ? '已稍后提醒 1 小时' : `已稍后提醒 ${minutes} 分钟`);
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  /* ------------------------------- 同步与提示 ------------------------------- */

  async login(serverUrl: string, username: string, password: string): Promise<boolean> {
    if (!isTauri) {
      this.showToast('浏览器预览不连接服务端', 'info');
      return false;
    }
    try {
      const result = await ipc.authLogin(serverUrl, username, password);
      this.settings = { ...this.settings, serverUrl };
      this.applySyncState(result.sync);
      await this.refresh();
      this.showToast(
        result.backupPath
          ? `已登录并同步；本地数据已备份到 ${result.backupPath}`
          : '已登录并同步'
      );
      return true;
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
      return false;
    }
  }

  async register(input: AuthRegisterInput): Promise<boolean> {
    if (!isTauri) {
      this.showToast('浏览器预览不连接服务端', 'info');
      return false;
    }
    try {
      const result = await ipc.authRegister(input);
      this.settings = { ...this.settings, serverUrl: input.serverUrl };
      this.applySyncState(result.sync);
      await this.refresh();
      this.showToast(
        result.backupPath
          ? `已注册并同步；本地数据已备份到 ${result.backupPath}`
          : '已注册并同步'
      );
      return true;
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
      return false;
    }
  }

  async logout(): Promise<void> {
    if (!isTauri) return;
    const wasExpired = this.sync.status === 'auth_required';
    try {
      await ipc.authLogout();
      await this.refresh();
      this.showToast(
        wasExpired ? '已退出登录，未同步的修改已放弃' : '已退出登录，本地数据保留'
      );
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
    }
  }

  /** A19：被拒的 op 只标记不删除，这里批量放回待推送队列并立刻重试。 */
  async retryRejected(): Promise<void> {
    if (!isTauri) {
      this.showToast('浏览器预览不连接服务端', 'info');
      return;
    }
    try {
      const count = await ipc.retryRejected();
      this.showToast(
        count > 0 ? `已重新排队 ${count} 条，正在重试` : '没有被拒绝的操作',
        'info'
      );
    } catch (error) {
      this.showToast(String(error), 'error');
    }
  }

  async syncNow(): Promise<void> {
    if (!isTauri) {
      this.showToast('浏览器预览不连接服务端', 'info');
      return;
    }
    if (!this.isSignedIn) {
      this.showToast('请先在设置中登录云端账户', 'info');
      return;
    }
    if (this.sync.status === 'syncing') return;
    this.applySyncState({ ...this.sync, status: 'syncing' });
    try {
      const state = await ipc.syncNow();
      this.applySyncState(state);
      await this.refresh();
      if (state.status === 'synced') this.showToast('同步完成，已拉到最新 op');
    } catch (error) {
      this.showToast(errorMessage(error), 'error');
      await this.refresh();
    }
  }

  showToast(
    message: string,
    tone: ToastMessage['tone'] = 'ok',
    action?: { label: string; run: () => void }
  ): void {
    if (this.toastTimer) clearTimeout(this.toastTimer);
    this.toast = {
      id: Date.now(),
      message,
      tone,
      actionLabel: action?.label,
      onAction: action?.run
    };
    this.toastTimer = setTimeout(() => {
      this.toast = null;
    }, action ? 6000 : 2600);
  }

  openContextMenu(x: number, y: number, taskId: string): void {
    this.contextMenu = { x, y, taskId };
  }

  closeContextMenu(): void {
    this.contextMenu = null;
  }

}

export const store = new TodoStore();
