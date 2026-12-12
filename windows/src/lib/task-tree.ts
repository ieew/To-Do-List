import type { Subtask, Task } from './types';

/**
 * 复杂任务树的纯派生逻辑：父子分组、混排排序、进度、视图偏好。
 *
 * 树本身由 Rust 投影算好（`parent_id` / `effective_enabled` / `progress_*`），
 * 这里只做「投影 → 界面」的确定性整理，不读时钟、不访问 IPC，便于单独测试。
 * 字段全部按缺省值兜底：旧数据没有新字段时等价于「根任务 + 分支启用」。
 */

/** 分支展示方式：列表与图形共用同一份投影数据与命令。 */
export type BranchViewMode = 'list' | 'graph';

/** 未设置任何偏好时的全局默认视图。 */
export const DEFAULT_BRANCH_VIEW: BranchViewMode = 'list';

/** 每用户「上次使用视图」的本机偏好键（只存本机，不进共享字段）。 */
export const LAST_VIEW_STORAGE_KEY = 'todo.branchView';

/** 节点自身开关，缺省视为启用。 */
export function isBranchOwnEnabled(task: Pick<Task, 'branch_enabled'>): boolean {
  return task.branch_enabled !== false;
}

/** 有效启用状态：自身与祖先开关的组合，缺省视为启用。 */
export function isBranchEnabled(task: Pick<Task, 'effective_enabled'>): boolean {
  return task.effective_enabled !== false;
}

/** 规范化外部传入的视图值，非法值返回 null。 */
export function normalizeViewMode(value: unknown): BranchViewMode | null {
  return value === 'list' || value === 'graph' ? value : null;
}

/**
 * 视图优先级：上次使用 > 任务默认 > 全局默认。
 *
 * 任务默认来自共享字段 `branch_view_default`；「上次使用」只能存个人偏好，
 * 所以由调用方传入本机缓存值。
 */
export function resolveViewMode(
  lastUsed: unknown,
  taskDefault: unknown,
  globalDefault: BranchViewMode = DEFAULT_BRANCH_VIEW
): BranchViewMode {
  return normalizeViewMode(lastUsed) ?? normalizeViewMode(taskDefault) ?? globalDefault;
}

/** 直属完整子任务（按树投影的有效父边）。 */
export function childTasks(tasks: Task[], parentId: string): Task[] {
  return tasks.filter((task) => task.parent_id === parentId);
}

/** 全部后代任务 ID，供「不能挂到自己的后代下」与删除范围使用。 */
export function descendantTaskIds(tasks: Task[], taskId: string): string[] {
  const byParent = new Map<string, string[]>();
  for (const task of tasks) {
    const parent = task.parent_id;
    if (!parent) continue;
    const bucket = byParent.get(parent);
    if (bucket) bucket.push(task.id);
    else byParent.set(parent, [task.id]);
  }
  const collected: string[] = [];
  const stack = [...(byParent.get(taskId) ?? [])];
  while (stack.length > 0) {
    const id = stack.pop() as string;
    stack.push(...(byParent.get(id) ?? []));
    collected.push(id);
  }
  return collected;
}

/** 父任务的直属子项：清单步骤与完整子任务混排。 */
export interface BranchChild {
  kind: 'step' | 'task';
  id: string;
  /** 直属父任务 ID：图形视图下深层步骤要用它定位自己的父任务。 */
  ownerId: string;
  /** 同级位置：完整子任务用 `branch_order`（缺省回退自身 `order`），步骤用其在父内的顺序。 */
  order: number;
  text: string;
  done: boolean;
  disabled: boolean;
  subtask?: Subtask;
  task?: Task;
}

/**
 * 父任务详情的直属子项列表。
 *
 * 排序固定为 `(order, kind, id)`：`kind` 里清单步骤（step）排在同位置的完整子任务之前，
 * 三端投影与界面因此得到同一顺序。关闭的完整子任务不进入进度分母，但仍列出。
 */
export function branchChildren(tasks: Task[], parent: Task): BranchChild[] {
  const parentEnabled = isBranchEnabled(parent);
  const rows: BranchChild[] = parent.subtasks.map((step, index) => ({
    kind: 'step' as const,
    id: step.id,
    ownerId: parent.id,
    // 投影给出步骤自己的位置；旧数据没有该字段时按数组下标兜底。
    order: step.order ?? index,
    text: step.text,
    done: step.done,
    // 步骤没有独立开关：父分支关闭时它随父一起停用。
    disabled: !parentEnabled,
    subtask: step
  }));
  for (const task of childTasks(tasks, parent.id)) {
    rows.push({
      kind: 'task',
      id: task.id,
      ownerId: parent.id,
      order: task.branch_order ?? task.order ?? 0,
      text: task.title,
      done: task.status === 'done',
      disabled: !isBranchEnabled(task),
      task
    });
  }
  const kindRank = (kind: BranchChild['kind']): number => (kind === 'step' ? 0 : 1);
  return rows.sort((left, right) => {
    if (left.order !== right.order) return left.order - right.order;
    if (left.kind !== right.kind) return kindRank(left.kind) - kindRank(right.kind);
    return left.id < right.id ? -1 : left.id > right.id ? 1 : 0;
  });
}

/**
 * 浏览器演示模式下的本地排序：把子项移到目标下标，再把该父节点的直接子项
 * 等距重写（0,1,2,…）。桌面端由 Rust 计算相邻中间值并写 op，这里只保证
 * 演示数据顺序正确，不参与正式写入。
 */
export function reorderBranchChildren(
  rows: BranchChild[],
  childId: string,
  targetIndex: number
): Array<{ kind: BranchChild['kind']; id: string; order: number }> {
  const from = rows.findIndex((row) => row.id === childId);
  if (from < 0) return [];
  const next = [...rows];
  const [moved] = next.splice(from, 1);
  const to = Math.max(0, Math.min(targetIndex, next.length));
  if (to === from) return [];
  next.splice(to, 0, moved);
  return next.map((row, index) => ({ kind: row.kind, id: row.id, order: index }));
}

export interface BranchProgress {
  done: number;
  total: number;
  pct: number;
}

/**
 * 分支进度：投影给了 `progress_*` 就直接用（三端同一口径），否则按启用子项现算。
 * 关闭的子项不计分母；没有启用子项时进度为 0。
 */
export function branchProgress(task: Task, children: BranchChild[]): BranchProgress {
  let done = task.progress_done;
  let total = task.progress_total;
  if (typeof done !== 'number' || typeof total !== 'number') {
    const counted = children.filter((child) => !child.disabled);
    done = counted.filter((child) => child.done).length;
    total = counted.length;
  }
  return { done, total, pct: total === 0 ? 0 : Math.round((done / total) * 100) };
}

/** 父链标题（由近到远），用于「所属任务」与列表里的路径提示。 */
export function ancestorPath(tasks: Task[], taskId: string): Task[] {
  const byId = new Map(tasks.map((task) => [task.id, task]));
  const path: Task[] = [];
  let current = byId.get(taskId)?.parent_id ?? null;
  // 投影已保证无环；这里仍限制步数，避免脏数据把界面拖死。
  let guard = 0;
  while (current && guard < tasks.length + 1) {
    const parent = byId.get(current);
    if (!parent) break;
    path.push(parent);
    current = parent.parent_id ?? null;
    guard += 1;
  }
  return path;
}

/**
 * 可选的「所属任务」：同工作区任一任务，但不能是自己或自己的后代（否则成环）。
 * 命令层还会再校验一次，这里只是把明显不合法的选项从下拉里去掉。
 */
export function parentCandidates(tasks: Task[], taskId: string): Task[] {
  const blocked = new Set([taskId, ...descendantTaskIds(tasks, taskId)]);
  return tasks
    .filter((task) => !blocked.has(task.id))
    .sort((left, right) => left.title.localeCompare(right.title, 'zh-CN'));
}

/** 新建任务时「所属任务」下拉的一项：标签带缩进，层级一眼可辨。 */
export interface ParentOption {
  id: string;
  /** 下拉框没有缩进能力，用全角空格表示层级。 */
  label: string;
  depth: number;
}

/**
 * 新建入口的父任务候选：新建场景还没有任务本身，所以不需要排除任何节点，
 * 直接按树序（父在前、同级按 branch_order）列出全部存活任务。
 *
 * 与详情抽屉里的 `parentCandidates` 不同：那个是「移动已有任务」，要排除自己与后代。
 */
export function creationParentOptions(tasks: Task[]): ParentOption[] {
  return flattenTree(tasks).map((row) => ({
    id: row.task.id,
    label: `${'\u3000'.repeat(row.depth)}${row.task.title}`,
    depth: row.depth
  }));
}

/** 树形展开的一行（图形视图与详情树共用）。 */
export interface TreeRow {
  task: Task;
  depth: number;
  /** 是否为同级最后一个，界面据此决定连线收尾。 */
  last: boolean;
}

/**
 * 把任务集合按树序展开：先根任务（沿用传入顺序），再逐层展开子任务。
 * 不在集合里的任务不出现，避免挂到关闭分支或其它清单的任务混进来。
 */
export function flattenTree(tasks: Task[]): TreeRow[] {
  const ids = new Set(tasks.map((task) => task.id));
  const byParent = new Map<string, Task[]>();
  for (const task of tasks) {
    const parent = task.parent_id;
    if (!parent || !ids.has(parent)) continue;
    const bucket = byParent.get(parent);
    if (bucket) bucket.push(task);
    else byParent.set(parent, [task]);
  }
  const sortSiblings = (items: Task[]): Task[] =>
    [...items].sort((left, right) => {
      const leftOrder = left.branch_order ?? left.order ?? 0;
      const rightOrder = right.branch_order ?? right.order ?? 0;
      if (leftOrder !== rightOrder) return leftOrder - rightOrder;
      return left.id < right.id ? -1 : left.id > right.id ? 1 : 0;
    });

  const rows: TreeRow[] = [];
  // 根任务沿用传入顺序：调用方已按清单内的 order 排好，重复排序只会打乱同分项。
  const roots = tasks.filter((task) => !task.parent_id || !ids.has(task.parent_id));
  const walk = (items: Task[], depth: number): void => {
    items.forEach((task, index) => {
      rows.push({ task, depth, last: index === items.length - 1 });
      const children = byParent.get(task.id);
      if (children) walk(sortSiblings(children), depth + 1);
    });
  };
  walk(roots, 0);
  return rows;
}

/** 运行中（未完成、分支启用）的任务数量，用于侧栏与空态提示。 */
export function activeBranchCount(tasks: Task[]): number {
  return tasks.filter((task) => task.status === 'todo' && isBranchEnabled(task)).length;
}
