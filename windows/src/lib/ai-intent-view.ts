import { store } from './store.svelte';
import type { AiOperation, Priority } from './types';
import { formatDueShort, formatStartShort } from './utils';

/** 一条 AI 操作在列表里的展示形态。派生自 op，不携带任何 UI 状态。 */
export interface AiOperationView {
  kind: string;
  title: string;
  detail: string;
  danger?: boolean;
}

export function priorityText(priority: Priority): string {
  return priority === 'high' ? '高' : priority === 'mid' ? '中' : '低';
}

/** 字段名的中文标签。同时接受后端下发的两种命名（snake_case 与 camelCase）。 */
export function fieldLabel(field: string): string {
  const map: Record<string, string> = {
    title: '标题',
    notes: '备注',
    start_at: '开始时间',
    startAt: '开始时间',
    due_at: '截止时间',
    dueAt: '截止时间',
    remind_at: '提醒时间',
    remindAt: '提醒时间',
    priority: '优先级',
    list_id: '清单',
    listId: '清单',
    status: '状态'
  };
  return map[field] ?? field;
}

export function displayPatch(field: string, value: unknown): string {
  if (value === null || value === undefined) return '清空';
  if (field === 'priority') return priorityText(value as Priority);
  if (/^(start_at|startAt)$/.test(field)) {
    // 开始时间不能用截止文案渲染，否则「今天 09:00 截止」会把用户看到的字段也带偏。
    return typeof value === 'string' ? formatStartShort(value) : String(value);
  }
  if (/^(due_at|remind_at|dueAt|remindAt)$/.test(field)) {
    return typeof value === 'string' ? formatDueShort(value) : String(value);
  }
  if (field === 'status') return value === 'done' ? '已完成' : '未完成';
  if (field === 'list_id' || field === 'listId') return store.listName(String(value));
  return String(value);
}

/**
 * 把一条 AI 操作翻译成「做什么 + 目标 + 细节」。
 *
 * 放在 lib 而不是组件里：它是「操作 → 文案」的映射，属于展示模型而非界面状态，
 * 与渲染方式无关；这也让组件只剩模板与交互。
 */
export function viewOf(op: AiOperation): AiOperationView {
  switch (op.op) {
    case 'create_task': {
      const parts = [
        store.listName(op.listId),
        priorityText(op.priority),
        op.dueAt ? formatDueShort(op.dueAt) : '',
        op.tagIds.map((id) => `#${store.tagName(id)}`).join(' '),
        op.subtasks.length ? `${op.subtasks.length} 个子任务` : ''
      ].filter(Boolean);
      return { kind: '新建任务', title: op.title, detail: parts.join(' · ') };
    }
    case 'update_fields': {
      const changes = Object.entries(op.patch)
        .map(([key, value]) => `${fieldLabel(key)} → ${displayPatch(key, value)}`)
        .join('；');
      const cleared = op.clearFields.length
        ? `；清空 ${op.clearFields.map(fieldLabel).join('、')}`
        : '';
      return {
        kind: '修改任务',
        title: store.taskById(op.taskId)?.title ?? op.taskId,
        detail: changes + cleared,
        danger: 'status' in op.patch
      };
    }
    case 'add_subtasks':
      return {
        kind: '添加子任务',
        title: store.taskById(op.taskId)?.title ?? op.taskId,
        detail: op.subtasks.join('、')
      };
    case 'set_subtask_done':
      return {
        kind: op.done ? '完成子任务' : '恢复子任务',
        title: store.taskById(op.taskId)?.title ?? op.taskId,
        detail: op.subtaskId
      };
    case 'add_tags':
    case 'remove_tags':
      return {
        kind: op.op === 'add_tags' ? '添加标签' : '移除标签',
        title: store.taskById(op.taskId)?.title ?? op.taskId,
        detail: op.tagIds.map((id) => `#${store.tagName(id)}`).join(' ')
      };
    case 'set_status':
      return {
        kind: '改完成状态',
        title: store.taskById(op.taskId)?.title ?? op.taskId,
        detail: op.status === 'done' ? '标记为已完成' : '恢复为待办',
        danger: true
      };
    case 'delete_task':
      return {
        kind: '删除任务',
        title: store.taskById(op.taskId)?.title ?? op.taskId,
        detail: '删除后可通过历史撤销',
        danger: true
      };
    default:
      return { kind: '未知操作', title: '', detail: '' };
  }
}
