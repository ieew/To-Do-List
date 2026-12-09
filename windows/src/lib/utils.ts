import type { Priority, Task, TaskStatus } from './types';

const WEEKDAY_CN = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];
const PRIORITY_CN: Record<Priority, string> = { high: '高', mid: '中', low: '低' };
const STATUS_CN: Record<TaskStatus, string> = { todo: '未完成', done: '已完成' };

export function uid(prefix = 'id'): string {
  return `${prefix}_${Math.random().toString(36).slice(2, 10)}`;
}

export function pad2(n: number): string {
  return String(n).padStart(2, '0');
}

export function hhmm(date: Date): string {
  return `${pad2(date.getHours())}:${pad2(date.getMinutes())}`;
}

export function sameDay(a: Date, b: Date): boolean {
  return (
    a.getFullYear() === b.getFullYear() &&
    a.getMonth() === b.getMonth() &&
    a.getDate() === b.getDate()
  );
}

export function startOfDay(date: Date): Date {
  const d = new Date(date);
  d.setHours(0, 0, 0, 0);
  return d;
}

export function dayDiff(iso: string, base = new Date()): number {
  const target = startOfDay(new Date(iso));
  const today = startOfDay(base);
  return Math.round((target.getTime() - today.getTime()) / 86_400_000);
}

/** 任务列表中的简洁截止文案 */
export function formatDueShort(iso: string | null, base = new Date()): string {
  if (!iso) return '未设置';
  const d = new Date(iso);
  const diff = dayDiff(iso, base);
  if (diff === 0) return `${hhmm(d)} 截止`;
  if (diff === 1) return `明天 ${hhmm(d)}`;
  if (diff === -1) return `昨天 ${hhmm(d)}`;
  if (diff > 1 && diff < 7) return `${WEEKDAY_CN[d.getDay()]} ${hhmm(d)}`;
  return `${d.getMonth() + 1}月${d.getDate()}日`;
}

/** 详情与历史中的完整截止文案 */
export function formatDueLong(iso: string | null, base = new Date()): string {
  if (!iso) return '无';
  const d = new Date(iso);
  const diff = dayDiff(iso, base);
  if (diff === 0) return `今天 ${hhmm(d)}`;
  if (diff === 1) return `明天 ${hhmm(d)}`;
  if (diff === -1) return `昨天 ${hhmm(d)}`;
  if (diff > 1 && diff < 7) return `${WEEKDAY_CN[d.getDay()]} ${hhmm(d)}`;
  return `${d.getMonth() + 1}月${d.getDate()}日 ${hhmm(d)}`;
}

/**
 * 任务是否已到开始时间。
 * `startAt` 为空或非法时视为已开始，兼容旧数据与早期未设置开始时间的任务。
 */
export function hasStarted(task: Task, base = new Date()): boolean {
  if (!task.startAt) return true;
  const startedAt = new Date(task.startAt).getTime();
  if (Number.isNaN(startedAt)) return true;
  return startedAt <= base.getTime();
}

/** 任务列表中的简洁开始文案 */
export function formatStartShort(iso: string | null, base = new Date()): string {
  return formatDueShort(iso, base).replace(' 截止', '');
}

export function isOverdue(task: Task, base = new Date()): boolean {
  if (!task.dueAt || task.status === 'done') return false;
  return new Date(task.dueAt).getTime() < base.getTime();
}

export function isUrgent(task: Task, base = new Date()): boolean {
  if (!task.dueAt || task.status === 'done') return false;
  const due = new Date(task.dueAt).getTime();
  const delta = due - base.getTime();
  return delta >= 0 && delta <= 4 * 60 * 60 * 1000;
}

export function priorityLabel(priority: Priority): string {
  return PRIORITY_CN[priority];
}

export function statusLabel(status: TaskStatus): string {
  return STATUS_CN[status];
}

/** 时间戳是否落在本地时区的今天（今日进度统计今天完成的任务）。 */
export function isTodayIso(iso: string | null, base = new Date()): boolean {
  if (!iso) return false;
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return false;
  return (
    d.getFullYear() === base.getFullYear() &&
    d.getMonth() === base.getMonth() &&
    d.getDate() === base.getDate()
  );
}

/**
 * 时间戳是否落在本地时区的最近 `days` 个自然日内（今天、昨天……）。
 * 例如 days=3 收录今天、昨天、前天的完成记录；空值或非法日期返回 false。
 */
export function isWithinLocalDays(iso: string | null, days: number, base = new Date()): boolean {
  if (!iso) return false;
  if (Number.isNaN(new Date(iso).getTime())) return false;
  const diff = dayDiff(iso, base);
  return diff <= 0 && diff > -days;
}

/** 新任务默认开始时间：创建任务的当天时间（即当前时刻）。 */
export function defaultStartAt(base = new Date()): string {
  return base.toISOString();
}

/** 新任务默认截止时间：当前时间 + 7 天 */
export function defaultDueAt(base = new Date()): string {
  const d = new Date(base);
  d.setDate(d.getDate() + 7);
  return d.toISOString();
}

export function timeLabelNow(base = new Date()): string {
  return `今天 ${hhmm(base)}`;
}

export function daysAgoAt(days: number, hour: number, minute = 0, base = new Date()): number {
  const d = new Date(base);
  d.setDate(d.getDate() - days);
  d.setHours(hour, minute, 0, 0);
  return d.getTime();
}

/**
 * 同步类时间戳的统一文案（dsh 通道的最近拉取 / 剪贴板收发、云同步的上次同步）。
 * 空值或 0 表示该动作还没发生过，统一说「尚未同步」而不是显示 1970 年。
 */
export function formatSyncTime(value: number | null): string {
  if (!value) return '尚未同步';
  return new Date(value).toLocaleString('zh-CN', { hour12: false });
}

export function truncate(text: string, max = 32): string {
  const clean = text.replace(/\s+/g, ' ').trim();
  return clean.length > max ? `${clean.slice(0, max)}…` : clean;
}

export function cloneTask(task: Task): Task {
  return {
    ...task,
    tagIds: [...task.tagIds],
    subtasks: task.subtasks.map((s) => ({ ...s }))
  };
}
