import { isBranchEnabled } from './task-tree';
import { taskCategoryOptions, taskTagOptions } from './task-options';
import type { MainView, StatsRange, Tag, Task, TaskGroup, TodoList } from './types';
import { hasStarted, isTodayIso, isWithinLocalDays } from './utils';

/**
 * 派生视图计算：把「任务 + 视图状态 → 可见任务/分组/计数」这层逻辑从 TodoStore 里剥出来。
 *
 * 它们原本是 store 上的 getter，与状态混在同一个 2000 行的类里：读一个过滤规则要翻过
 * 上百个成员，也无法脱离 Svelte 运行时单独验证。现在全部是纯函数——同样的输入必得同样的
 * 输出，`now` 也由调用方显式传入，不在函数内部读时钟。
 *
 * TodoStore 仍保留同名 getter 转发（组件调用方式不变），所以这次拆分对上层零影响。
 */
export interface SelectorContext {
  tasks: Task[];
  lists: TodoList[];
  tags: Tag[];
  activeListId: string;
  activeTagId: string | null;
  search: string;
  doneLimit: number;
  statsRange: StatsRange;
  view: MainView;
  /** 视图判定用的「现在」。由调用方给出（store 用 max(定时器, 实时)），保证可测。 */
  now: Date;
  /**
   * 是否显示被关闭分支限制的任务。缺省为假：关闭的分支仍可查看，
   * 但默认退出活动列表、计数与统计，需要显式「显示已关闭」。
   */
  showDisabledBranches?: boolean;
}

/** 「全部」是虚拟清单，不在 lists 里。 */
export const ALL_LIST_ID = 'all';

export function listNameOf(lists: TodoList[], id: string): string {
  return lists.find((list) => list.id === id)?.name ?? '未分类';
}

export function todayListIdOf(lists: TodoList[]): string {
  return lists.find((list) => list.smart)?.id ?? lists[0]?.id ?? 'today';
}

/** 与 store.tagName 同语义：找不到时退回 id 本身（它要拼进 `#xxx`，给「未分类」更误导）。 */
function tagNameOf(tags: Tag[], id: string): string {
  return tags.find((tag) => tag.id === id)?.name ?? id;
}

function sortedByStatus(tasks: Task[]): Task[] {
  return [...tasks].sort((a, b) => {
    if (a.status !== b.status) return a.status === 'done' ? 1 : -1;
    return a.order - b.order;
  });
}

/** 已完成分组的时间窗：今天=3 天、全部=不限、普通清单与标签=7 天；标签优先于清单。 */
export function doneWindowDays(ctx: SelectorContext): number | null {
  if (ctx.activeTagId) return 7;
  if (ctx.activeListId === ALL_LIST_ID) return null;
  if (ctx.activeListId === todayListIdOf(ctx.lists)) return 3;
  return 7;
}

export function scopedTasks(ctx: SelectorContext): Task[] {
  let base = ctx.tasks;
  const todayListId = todayListIdOf(ctx.lists);
  if (ctx.activeListId !== todayListId && ctx.activeListId !== ALL_LIST_ID) {
    base = base.filter(
      (task) => task.listId === ctx.activeListId || task.categoryIds.includes(ctx.activeListId)
    );
  }
  if (ctx.activeTagId) {
    const tagId = ctx.activeTagId;
    base = base.filter(
      (task) => task.tagIds.includes(tagId) || task.categoryIds.includes(tagId)
    );
  }
  // 关闭分支内的任务默认不进入任何活动视图（列表、日历、统计、计数共用这里）。
  if (!ctx.showDisabledBranches) {
    base = base.filter((task) => isBranchEnabled(task));
  }
  return [...base].sort((a, b) => a.order - b.order);
}

/** 日历、统计与进度共用的可见任务；只有「今天」按开始时间过滤。 */
export function viewTasks(ctx: SelectorContext): Task[] {
  const base = scopedTasks(ctx);
  if (ctx.activeListId === todayListIdOf(ctx.lists) && !ctx.activeTagId) {
    return base.filter((task) => hasStarted(task, ctx.now));
  }
  return base;
}

/** 统计范围过滤：按截止时间落在窗口内；没有截止时间的任务不参与统计。 */
export function rangeTasks(ctx: SelectorContext): Task[] {
  const scope = viewTasks(ctx);
  if (ctx.statsRange === 'all') return scope;

  const base = ctx.now;
  const start = new Date(base);
  let end: Date;

  if (ctx.statsRange === 'week') {
    const offset = (start.getDay() + 6) % 7;
    start.setDate(start.getDate() - offset);
    start.setHours(0, 0, 0, 0);
    end = new Date(start);
    end.setDate(end.getDate() + 7);
  } else if (ctx.statsRange === 'month') {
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

export function searchResults(ctx: SelectorContext): Task[] | null {
  const query = ctx.search.trim().toLowerCase();
  if (!query) return null;
  return ctx.tasks
    .filter((task) => {
      const tagHit = task.tagIds.some((id) => tagNameOf(ctx.tags, id).toLowerCase().includes(query));
      return (
        task.title.toLowerCase().includes(query) ||
        task.notes.toLowerCase().includes(query) ||
        tagHit
      );
    })
    .sort((a, b) => a.order - b.order);
}

export function groups(ctx: SelectorContext): TaskGroup[] {
  const found = searchResults(ctx);
  if (found) return [{ key: 'search', title: '搜索结果', tasks: found }];

  const base = viewTasks(ctx);
  const baseTime = ctx.now;
  // 分组只看开始时间：已开始 →「今天」，未开始 →「即将到来」。
  // 截止时间只用于行内文案与逾期高亮，不参与分组。
  const today = base.filter((task) => task.status === 'todo' && hasStarted(task, baseTime));
  const upcoming = base.filter((task) => task.status === 'todo' && !hasStarted(task, baseTime));
  // 已完成按窗口收敛：今天=最近 3 天、普通清单/标签=最近 7 天、全部=全部历史；
  // 组内按完成时间倒序，最新完成的排最前。
  const windowDays = doneWindowDays(ctx);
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

  const out: TaskGroup[] = [];
  if (today.length) out.push({ key: 'today', title: '今天', tasks: today });
  if (upcoming.length) out.push({ key: 'upcoming', title: '即将到来', tasks: upcoming });
  if (done.length) out.push({ key: 'done', title: '已完成', tasks: done });
  return out;
}

export function hasScopedTasks(ctx: SelectorContext): boolean {
  return viewTasks(ctx).length > 0;
}

export function progress(ctx: SelectorContext): { done: number; total: number; pct: number } {
  const baseTime = ctx.now;
  const scope = viewTasks(ctx);
  // 「今日进度」只统计今天：今天未完成 + 今天完成。
  const open = scope.filter((task) => task.status === 'todo' && hasStarted(task, baseTime));
  const done = scope.filter(
    (task) => task.status === 'done' && isTodayIso(task.completedAt, baseTime)
  );
  const total = open.length + done.length;
  const pct = total === 0 ? 0 : Math.round((done.length / total) * 100);
  return { done: done.length, total, pct };
}

/** 被关闭分支限制的任务（不显示时用于提示数量与入口）。 */
export function hiddenBranchTasks(ctx: SelectorContext): Task[] {
  return viewTasks({ ...ctx, showDisabledBranches: true }).filter((task) => !isBranchEnabled(task));
}

/**
 * 统计范围内被关闭分支限制的任务。
 *
 * 与 `hiddenBranchTasks` 的差别是它同时套了统计时间窗（`statsRange`），
 * 所以数量正好等于统计视图打开「显示已关闭」后新增的条目。
 */
export function hiddenBranchRangeTasks(ctx: SelectorContext): Task[] {
  return rangeTasks({ ...ctx, showDisabledBranches: true }).filter((task) => !isBranchEnabled(task));
}

/** 智能清单「今天」的任务：已到开始时间的未完成 + 今天完成（便利贴也用它）。 */
export function todayTasks(ctx: SelectorContext): Task[] {
  const baseTime = ctx.now;
  return sortedByStatus(
    ctx.tasks.filter(
      (task) =>
        (task.status === 'todo' && hasStarted(task, baseTime)) ||
        (task.status === 'done' && isTodayIso(task.completedAt, baseTime))
    )
  );
}

/** 便利贴范围：「今天」→ 已开始；「全部」→ 全部；普通清单按 listId 过滤。 */
export function stickyTasks(ctx: SelectorContext): Task[] {
  if (ctx.activeListId === todayListIdOf(ctx.lists)) return todayTasks(ctx);
  if (ctx.activeListId === ALL_LIST_ID) return sortedByStatus(ctx.tasks);
  return sortedByStatus(ctx.tasks.filter((task) => task.listId === ctx.activeListId));
}

export function todayRemaining(ctx: SelectorContext): Task[] {
  return todayTasks(ctx).filter((task) => task.status === 'todo');
}

export function countForList(ctx: SelectorContext, id: string): number {
  const todayListId = todayListIdOf(ctx.lists);
  if (id === todayListId) {
    return todayTasks(ctx).filter((task) => task.status === 'todo').length;
  }
  if (id === ALL_LIST_ID) {
    return ctx.tasks.filter((task) => task.status === 'todo').length;
  }
  return ctx.tasks.filter(
    (task) => task.status === 'todo' && (task.listId === id || task.categoryIds.includes(id))
  ).length;
}

export function countForTag(ctx: SelectorContext, id: string): number {
  return ctx.tasks.filter(
    (task) => task.status === 'todo' && (task.tagIds.includes(id) || task.categoryIds.includes(id))
  ).length;
}

/** 系统级分类（由清单派生），任务详情与快速新建的分类多选用它。 */
export function categoryTags(ctx: SelectorContext): Tag[] {
  return taskCategoryOptions(ctx.lists, ctx.tags);
}

/** 用户附加标签，标签管理界面只允许操作这一组。 */
export function userTags(ctx: SelectorContext): Tag[] {
  return taskTagOptions(ctx.tags);
}

export function sidebarTags(ctx: SelectorContext): Tag[] {
  return userTags(ctx).filter((tag) => tag.showInSidebar);
}
