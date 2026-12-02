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
export const ALL_LIST_ID = 'all';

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

  stickyMode = $state(false);
  floatingStickies = $state<FloatingStickyState[]>([]);

  settingsOpen = $state(false);
  settingsSection = $state('appearance');
  quickAddOpen = $state(false);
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
    return this.lists.find((list) => list.smart)?.id ?? this.lists[0]?.id ?? 'today';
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
    return this.listById(id)?.name ?? '未分类';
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

  /**
   * 已完成分组的可见时间窗口（本地自然日）：
   * 今天清单=3 天、全部清单=不限（null）、普通清单与标签=7 天。
   */
  get doneWindowDays(): number | null {
    if (this.activeTagId) return 7;
    if (this.activeListId === this.allListId) return null;
    if (this.activeListId === this.todayListId) return 3;
    return 7;
  }

  countForList(id: string): number {
    if (id === this.todayListId) {
      return this.todayTasks.filter((task) => task.status === 'todo').length;
    }
    if (id === this.allListId) {
      return this.tasks.filter((task) => task.status === 'todo').length;
    }
    return this.tasks.filter(
      (task) =>
        task.status === 'todo' &&
        (task.listId === id || task.categoryIds.includes(id))
    ).length;
  }

  countForTag(id: string): number {
    return this.tasks.filter(
      (task) =>
        task.status === 'todo' &&
        (task.tagIds.includes(id) || task.categoryIds.includes(id))
    ).length;
  }

  /** 系统级分类（由清单派生），用于任务详情与快速新建的分类多选。 */
  get categoryTags(): Tag[] {
    return taskCategoryOptions(this.lists, this.tags);
  }

  /** 用户附加标签，标签管理界面只允许操作这一组。 */
  get userTags(): Tag[] {
    return taskTagOptions(this.tags);
  }

  get sidebarTags(): Tag[] {
    return this.userTags.filter((tag) => tag.showInSidebar);
  }

  get scopedTasks(): Task[] {
    let base = this.tasks;
    if (this.activeListId !== this.todayListId && this.activeListId !== this.allListId) {
      base = base.filter(
        (task) => task.listId === this.activeListId || task.categoryIds.includes(this.activeListId)
      );
    }
    if (this.activeTagId) {
      base = base.filter(
        (task) =>
          task.tagIds.includes(this.activeTagId as string) ||
          task.categoryIds.includes(this.activeTagId as string)
      );
    }
    return [...base].sort((a, b) => a.order - b.order);
  }

  /**
   * 当前选择范围下的可见任务：日历、统计与进度共用。
   * 选中「今天」时只保留已到开始时间的任务；普通清单、标签与「全部」不做开始时间过滤。
   */
  get viewTasks(): Task[] {
    const base = this.scopedTasks;
    if (this.activeListId === this.todayListId && !this.activeTagId) {
      const baseTime = this.currentTime;
      return base.filter((task) => hasStarted(task, baseTime));
    }
    return base;
  }

  /**
   * 统计视图的时间范围过滤：按截止时间落在窗口内。
   * 没有截止时间的任务只在「全部」范围出现；过期任务看 dueAt 是否在窗口内。
   */
  get rangeTasks(): Task[] {
    const scope = this.viewTasks;
    if (this.statsRange === 'all') return scope;

    const base = this.currentTime;
    const start = new Date(base);
    let end: Date;

    if (this.statsRange === 'week') {
      const offset = (start.getDay() + 6) % 7;
      start.setDate(start.getDate() - offset);
      start.setHours(0, 0, 0, 0);
      end = new Date(start);
      end.setDate(end.getDate() + 7);
    } else if (this.statsRange === 'month') {
      start.setDate(1);
      start.setHours(0, 0, 0, 0);
      end = new Date(start.getFullYear(), start.getMonth() + 1, 1);
    } else {
      start.setHours(0, 0, 0, 0);
      start.setDate(start.getDate() - 29);
      end = new Date(start);
      end.setDate(end.getDate() + 30);
    }

    const from = start.getTime();
    const to = end.getTime();
    return scope.filter((task) => {
      if (!task.dueAt) return false;
      const due = new Date(task.dueAt).getTime();
      return !Number.isNaN(due) && due >= from && due < to;
    });
  }

  get searchResults(): Task[] | null {
    const query = this.search.trim().toLowerCase();
    if (!query) return null;
    return this.tasks
      .filter((task) => {
        const tagHit = task.tagIds.some((id) => this.tagName(id).toLowerCase().includes(query));
        return (
          task.title.toLowerCase().includes(query) ||
          task.notes.toLowerCase().includes(query) ||
          tagHit
        );
      })
      .sort((a, b) => a.order - b.order);
  }

  get groups(): TaskGroup[] {
    const searchResults = this.searchResults;
    if (searchResults) {
      return [{ key: 'search', title: '搜索结果', tasks: searchResults }];
    }

    const base = this.viewTasks;
    const baseTime = this.currentTime;
    // 分组只看开始时间：已开始 →「今天」，未开始 →「即将到来」。
    // 截止时间只用于行内文案与逾期高亮，不参与分组。
    const today = base.filter((task) => task.status === 'todo' && hasStarted(task, baseTime));
    const upcoming = base.filter(
      (task) => task.status === 'todo' && !hasStarted(task, baseTime)
    );
    // 已完成按窗口收敛：今天=最近 3 天、普通清单/标签=最近 7 天、全部=全部历史；
    // 组内按完成时间倒序，最新完成的排最前。
    const windowDays = this.doneWindowDays;
    const completedMs = (task: Task): number => {
      if (!task.completedAt) return 0;
      const ms = new Date(task.completedAt).getTime();
      return Number.isNaN(ms) ? 0 : ms;
    };
    const done = base
      .filter(
        (task) =>
          task.status === 'done' &&
          (windowDays === null || isWithinLocalDays(task.completedAt, windowDays, baseTime))
      )
      .sort((a, b) => completedMs(b) - completedMs(a));

    const groups: TaskGroup[] = [];
    if (today.length) groups.push({ key: 'today', title: '今天', tasks: today });
    if (upcoming.length) groups.push({ key: 'upcoming', title: '即将到来', tasks: upcoming });
    if (done.length) groups.push({ key: 'done', title: '已完成', tasks: done });
    return groups;
  }

  get hasScopedTasks(): boolean {
    return this.viewTasks.length > 0;
  }

  get progress(): { done: number; total: number; pct: number } {
    const baseTime = this.currentTime;
    const scope = this.viewTasks;
    // 「今日进度」只统计今天：今天未完成 + 今天完成。
    const open = scope.filter((task) => task.status === 'todo' && hasStarted(task, baseTime));
    const done = scope.filter(
      (task) => task.status === 'done' && isTodayIso(task.completedAt, baseTime)
    );
    const total = open.length + done.length;
    const pct = total === 0 ? 0 : Math.round((done.length / total) * 100);
    return { done: done.length, total, pct };
  }

  /** 智能清单「今天」的任务：已到开始时间的未完成任务 + 今天完成的任务（便利贴使用）。 */
  get todayTasks(): Task[] {
    const baseTime = this.currentTime;
    return [
      ...this.tasks.filter(
        (task) =>
          (task.status === 'todo' && hasStarted(task, baseTime)) ||
          (task.status === 'done' && isTodayIso(task.completedAt, baseTime))
      )
    ].sort((a, b) => {
      if (a.status !== b.status) return a.status === 'done' ? 1 : -1;
      return a.order - b.order;
    });
  }

  /**
   * 便利贴显示的任务范围：
   * 「今天」→ 已开始任务；「全部」→ 全部任务；普通清单按 listId 过滤。
   */
  get stickyTasks(): Task[] {
    if (this.activeListId === this.todayListId) return this.todayTasks;
    if (this.activeListId === this.allListId) return this.sortedByStatus(this.tasks);
    return this.sortedByStatus(
      this.tasks.filter((task) => task.listId === this.activeListId)
    );
  }

  private sortedByStatus(tasks: Task[]): Task[] {
    return [...tasks].sort((a, b) => {
      if (a.status !== b.status) return a.status === 'done' ? 1 : -1;
      return a.order - b.order;
    });
  }

  get todayRemaining(): Task[] {
    return this.todayTasks.filter((task) => task.status === 'todo');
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
          model: input.model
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
      model: input.model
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
    try {
      await ipc.authLogout();
      await this.refresh();
      this.showToast('已退出登录，本地数据保留');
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

  copyDraft(task: Task): Task {
    return cloneTask(task);
  }
}

export const store = new TodoStore();
