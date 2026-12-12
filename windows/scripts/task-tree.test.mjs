import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  ancestorPath,
  branchChildren,
  branchProgress,
  creationParentOptions,
  DEFAULT_BRANCH_VIEW,
  flattenTree,
  isBranchEnabled,
  parentCandidates,
  reorderBranchChildren,
  resolveViewMode
} from '../src/lib/task-tree.ts';

/**
 * 复杂任务树的纯函数测试。
 *
 * 树本身由 Rust 投影给出（parent_id / effective_enabled / progress_*），
 * 这里验证「投影 → 界面」这一层的确定性：混排顺序、进度口径、视图优先级、
 * 不能成环的候选父任务，以及图形视图的展开顺序。全部不依赖 IPC 与真实时钟。
 */
const task = (over = {}) => ({
  id: 't1',
  title: '任务',
  notes: '',
  startAt: null,
  dueAt: null,
  remindAt: null,
  priority: 'mid',
  status: 'todo',
  listId: 'work',
  categoryIds: [],
  tagIds: [],
  subtasks: [],
  source: 'human',
  createdAt: '2026-01-01T00:00:00.000Z',
  completedAt: null,
  order: 0,
  parent_task_id: null,
  parent_id: null,
  branch_enabled: true,
  effective_enabled: true,
  branch_order: undefined,
  progress_done: 0,
  progress_total: 0,
  ...over
});

const step = (id, text, done = false) => ({ id, text, done });

test('branchChildren：清单步骤与完整子任务混排，同位置步骤在前', () => {
  const parent = task({
    id: 'p',
    subtasks: [step('s1', '步骤一'), step('s2', '步骤二')]
  });
  const tasks = [
    parent,
    task({ id: 'c1', title: '子任务 A', parent_id: 'p', branch_order: 0 }),
    task({ id: 'c2', title: '子任务 B', parent_id: 'p', branch_order: 1 })
  ];

  const rows = branchChildren(tasks, parent);
  assert.deepEqual(
    rows.map((row) => `${row.kind}:${row.id}`),
    ['step:s1', 'task:c1', 'step:s2', 'task:c2'],
    '位置相同先排清单步骤，再排完整子任务'
  );
});

test('branchChildren：branch_order 缺省回退自身 order，关闭的子任务仍列出', () => {
  const parent = task({ id: 'p' });
  const tasks = [
    parent,
    task({ id: 'late', parent_id: 'p', order: 5 }),
    task({ id: 'early', parent_id: 'p', order: 1, effective_enabled: false, branch_enabled: false })
  ];
  const rows = branchChildren(tasks, parent);
  assert.deepEqual(rows.map((row) => row.id), ['early', 'late']);
  assert.equal(rows[0].disabled, true, '关闭的完整子任务标记为停用');
  assert.equal(rows[1].disabled, false);
});

test('branchChildren：父分支关闭时清单步骤随父停用', () => {
  const parent = task({ id: 'p', subtasks: [step('s1', '步骤')], effective_enabled: false });
  const rows = branchChildren([parent], parent);
  assert.equal(rows[0].disabled, true);
});

test('branchProgress：优先使用投影给出的数字', () => {
  const parent = task({ id: 'p', progress_done: 2, progress_total: 5 });
  const rows = branchChildren([parent], parent);
  assert.deepEqual(branchProgress(parent, rows), { done: 2, total: 5, pct: 40 });
});

test('branchProgress：没有投影数字时按启用子项现算，关闭项不进分母', () => {
  const parent = task({ id: 'p', progress_done: undefined, progress_total: undefined });
  parent.subtasks = [step('s1', '完成', true), step('s2', '未完成', false)];
  const tasks = [
    parent,
    task({ id: 'c1', parent_id: 'p', status: 'done', effective_enabled: true }),
    task({ id: 'c2', parent_id: 'p', status: 'todo', effective_enabled: false })
  ];
  const progress = branchProgress(parent, branchChildren(tasks, parent));
  assert.deepEqual(progress, { done: 2, total: 3, pct: 67 });
});

test('branchProgress：没有启用子项时进度为 0，不出现 NaN', () => {
  const parent = task({ id: 'p', progress_done: 0, progress_total: 0 });
  const progress = branchProgress(parent, []);
  assert.deepEqual(progress, { done: 0, total: 0, pct: 0 });
});

test('resolveViewMode：上次使用 > 任务默认 > 全局默认', () => {
  assert.equal(resolveViewMode('graph', 'list'), 'graph');
  assert.equal(resolveViewMode(null, 'graph'), 'graph');
  assert.equal(resolveViewMode(undefined, undefined), DEFAULT_BRANCH_VIEW);
  assert.equal(resolveViewMode('timeline', 'graph'), 'graph', '非法值被忽略');
  assert.equal(resolveViewMode(null, null, 'graph'), 'graph');
});

test('isBranchEnabled：缺失字段按启用处理（旧数据不补 op）', () => {
  assert.equal(isBranchEnabled({}), true);
  assert.equal(isBranchEnabled({ effective_enabled: undefined }), true);
  assert.equal(isBranchEnabled({ effective_enabled: false }), false);
});

test('parentCandidates：不能选自己或自己的后代', () => {
  const tasks = [
    task({ id: 'root', title: '顶层' }),
    task({ id: 'mid', title: '中层', parent_id: 'root' }),
    task({ id: 'leaf', title: '叶子', parent_id: 'mid' }),
    task({ id: 'other', title: '另一个顶层' })
  ];
  const ids = parentCandidates(tasks, 'mid').map((item) => item.id);
  assert.ok(!ids.includes('mid'), '不能挂到自己');
  assert.ok(!ids.includes('leaf'), '不能挂到自己的后代');
  assert.deepEqual(ids.sort(), ['other', 'root']);
});

test('ancestorPath：由近到远给出父链', () => {
  const tasks = [
    task({ id: 'root', title: '顶层' }),
    task({ id: 'mid', title: '中层', parent_id: 'root' }),
    task({ id: 'leaf', title: '叶子', parent_id: 'mid' })
  ];
  assert.deepEqual(
    ancestorPath(tasks, 'leaf').map((item) => item.title),
    ['中层', '顶层']
  );
  assert.deepEqual(ancestorPath(tasks, 'root'), []);
});

test('flattenTree：根按传入顺序，子任务按 (branch_order, id) 展开', () => {
  const tasks = [
    task({ id: 'b', title: '根 B', order: 1 }),
    task({ id: 'a', title: '根 A', order: 0 }),
    task({ id: 'a2', title: 'A 的第二个', parent_id: 'a', branch_order: 2 }),
    task({ id: 'a1', title: 'A 的第一个', parent_id: 'a', branch_order: 1 }),
    task({ id: 'a1x', title: '更深一层', parent_id: 'a1' })
  ];
  const rows = flattenTree(tasks);
  assert.deepEqual(
    rows.map((row) => `${row.depth}:${row.task.id}`),
    ['0:b', '0:a', '1:a1', '2:a1x', '1:a2']
  );
});

test('flattenTree：父任务不在集合里时按顶层处理，不丢任务', () => {
  const tasks = [task({ id: 'orphan', parent_id: 'missing' })];
  const rows = flattenTree(tasks);
  assert.equal(rows.length, 1);
  assert.equal(rows[0].depth, 0);
});

test('branchChildren：清单步骤使用投影 order，旧数据回退数组下标', () => {
  const parent = task({
    id: 'p',
    // 步骤顺序被显式改写过：s2 排到 s1 之前。
    subtasks: [step('s1', '步骤一'), { ...step('s2', '步骤二'), order: -1 }]
  });
  const rows = branchChildren([parent], parent);
  assert.deepEqual(
    rows.map((row) => row.id),
    ['s2', 's1'],
    '投影 order 优先于数组下标'
  );
});

test('reorderBranchChildren：置顶与下移都等距重写整条序列', () => {
  const parent = task({
    id: 'p',
    subtasks: [step('s1', '步骤一'), step('s2', '步骤二')]
  });
  const tasks = [
    parent,
    task({ id: 'c1', title: '子任务 A', parent_id: 'p', branch_order: 0 }),
    task({ id: 'c2', title: '子任务 B', parent_id: 'p', branch_order: 1 })
  ];
  const rows = branchChildren(tasks, parent);
  assert.deepEqual(rows.map((row) => row.id), ['s1', 'c1', 's2', 'c2']);

  // 置顶：步骤二移到最前，位置值重写为 0..3。
  const toTop = reorderBranchChildren(rows, 's2', 0);
  assert.deepEqual(
    toTop.map((item) => `${item.id}:${item.order}`),
    ['s2:0', 's1:1', 'c1:2', 'c2:3']
  );

  // 下移：步骤一落到子任务 B 之后（末尾）。
  const toBottom = reorderBranchChildren(rows, 's1', 3);
  assert.deepEqual(toBottom.map((item) => item.id), ['c1', 's2', 'c2', 's1']);
  assert.deepEqual(toBottom.map((item) => item.kind), ['task', 'step', 'task', 'step']);
});

test('reorderBranchChildren：位置未变化或未知子项时不产生写入计划', () => {
  const parent = task({
    id: 'p',
    subtasks: [step('s1', '步骤一'), step('s2', '步骤二')]
  });
  const rows = branchChildren([parent], parent);
  assert.deepEqual(reorderBranchChildren(rows, 's1', 0), [], '原位不动');
  assert.deepEqual(reorderBranchChildren(rows, 'nope', 0), [], '不存在的子项');
});

test('creationParentOptions：新建入口列出全部任务，用缩进表示层级', () => {
  const tasks = [
    task({ id: 'root-a', title: '项目 A' }),
    task({ id: 'child-a', title: '子 A', parent_id: 'root-a', branch_order: 0 }),
    task({ id: 'grand', title: '孙任务', parent_id: 'child-a', branch_order: 0 }),
    task({ id: 'root-b', title: '项目 B' })
  ];
  const options = creationParentOptions(tasks);
  assert.deepEqual(
    options.map((option) => `${option.depth}:${option.label}`),
    ['0:项目 A', '1:\u3000子 A', '2:\u3000\u3000孙任务', '0:项目 B'],
    '父在前、子随后，深度决定全角空格缩进'
  );
  assert.deepEqual(
    options.map((option) => option.id),
    ['root-a', 'child-a', 'grand', 'root-b'],
    '新建场景没有「自己」，不排除任何任务'
  );
  // 空列表是合法状态：下拉里只剩「顶层任务」。
  assert.deepEqual(creationParentOptions([]), []);
});
