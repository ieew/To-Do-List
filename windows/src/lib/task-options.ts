import type { Tag, TodoList } from './types';

/** 智能清单只用于查看，不能作为任务归属。all 是前端的虚拟清单。 */
export function taskListOptions(lists: TodoList[]): TodoList[] {
  return lists.filter((list) => !list.smart && list.id !== 'all');
}

export function taskCategoryOptions(lists: TodoList[], tags: Tag[]): Tag[] {
  const ids = new Set(taskListOptions(lists).map((list) => list.id));
  return tags.filter((tag) => tag.kind === 'category' && ids.has(tag.id));
}

export function taskTagOptions(tags: Tag[]): Tag[] {
  return tags.filter((tag) => tag.kind === 'tag');
}

/** 过滤过期/系统分类；从今天或全部新建时回落到首个普通清单。 */
export function taskCategorySelection(
  lists: TodoList[],
  categoryIds: string[] = [],
  preferredListId?: string
): string[] {
  const options = taskListOptions(lists);
  const ids = new Set(options.map((list) => list.id));
  const selected = [...new Set(categoryIds.filter((id) => ids.has(id)))];
  if (selected.length) return selected;
  const fallback = options.find((list) => list.id === preferredListId) ?? options[0];
  return fallback ? [fallback.id] : [];
}
