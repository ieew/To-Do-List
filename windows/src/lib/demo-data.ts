import type { HistoryOp, Member, Settings, Tag, Task, TodoList, Workspace } from './types';

/*
 * 浏览器预览使用的初始投影。
 * 与 Tauri 首次启动保持一致：默认工作区、默认清单与常用标签，
 * 不包含任何演示任务、协作成员或历史。
 */

/**
 * 预设清单与预设标签：必须与 Rust `storage::seed_workspace_presets` 保持一致。
 * `prefix` 默认工作区传 `me`，新工作区传工作区 id，实体 id 形如 `me-today` / `ws-xxx-tag-work`。
 */
export function presetLists(prefix: string): TodoList[] {
  return [
    { id: `${prefix}-today`, name: '今天', color: '#3B82F6', smart: true },
    { id: `${prefix}-work`, name: '工作', color: '#F59E0B' },
    { id: `${prefix}-life`, name: '生活', color: '#10B981' },
    { id: `${prefix}-study`, name: '学习', color: '#8B5CF6' }
  ];
}

/**
 * 系统级分类：由预设清单派生，与 Rust 投影一致（kind=category，id 即清单 id）。
 */
export function presetCategoryTags(prefix: string): Tag[] {
  // 「今天」是智能视图，不作为分类；只有非智能清单派生分类。
  return presetLists(prefix)
    .filter((list) => !list.smart)
    .map((list, index) => ({
      id: list.id,
      name: list.name,
      kind: 'category' as const,
      color: list.color,
      bg: '#EFF6FF',
      fg: list.color,
      order: index
    }));
}

/**
 * 预设附加标签：工作 / 生活 / 学习 已是清单派生的分类，不再重复铺设。
 */
export function presetTags(prefix: string): Tag[] {
  return [
    {
      id: `${prefix}-tag-important`,
      name: '重要',
      kind: 'tag',
      color: '#DC2626',
      bg: '#FEF2F2',
      fg: '#DC2626',
      order: 1000,
      showInSidebar: true
    },
    {
      id: `${prefix}-tag-week`,
      name: '本周',
      kind: 'tag',
      color: '#B45309',
      bg: '#FEF3C7',
      fg: '#B45309',
      order: 1001,
      showInSidebar: true
    }
  ];
}

export const seedLists: TodoList[] = presetLists('me');
export const seedTags: Tag[] = [...presetCategoryTags('me'), ...presetTags('me')];

export const seedWorkspaces: Workspace[] = [{ id: 'ws-me', name: '我的空间' }];

export function seedMembers(): Member[] {
  return [
    {
      id: 'u-me',
      name: '我',
      initial: '我',
      color: '#3B82F6',
      role: 'owner',
      email: 'me@todo.local',
      workspaceId: 'ws-me'
    }
  ];
}

export function seedTasks(): Task[] {
  return [];
}

export function seedHistory(): HistoryOp[] {
  return [];
}

export const defaultSettings: Settings = {
  theme: 'light',
  density: 'comfortable',
  stickyOpacity: 94,
  notifications: true,
  reminderLead: 10,
  dndEnabled: false,
  dndStart: '22:00',
  dndEnd: '08:00',
  closeToTray: true,
  autoStart: false,
  defaultPriority: 'mid',
  confirmDelete: true,
  autoArchive: false,
  syncInterval: 5,
  serverUrl: 'http://127.0.0.1:8000',
  aiEnabled: true,
  aiEndpoint: 'http://127.0.0.1:11434/v1',
  aiModel: 'qwen2.5-7b',
  aiConfirmThreshold: 10,
  aiRecallLimit: 20,
  aiAllowDestructive: false,
  aiImageInput: true,
  pushEnabled: true,
  clipEnabled: false
};
