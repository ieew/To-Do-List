import assert from 'node:assert/strict';
import { beforeEach, test } from 'node:test';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { compileModule } from 'svelte/compiler';
import ts from 'typescript';

/**
 * TodoStore 的行为测试。
 *
 * 这里加载的是**真实的** src/lib/store.svelte.ts——先 strip 类型、再交给 svelte 编译器
 * 处理 runes，最后当成 ESM 导入。不复制、不改写，否则测的就不是将来被拆分的那个东西。
 *
 * 为什么需要这么绕：`.svelte.ts` 里的 $state / $derived 是编译期宏，node 无法直接解析；
 * 而 Vite 下能跑只是因为插件在参与。另需配合 scripts/ts-resolve-register.mjs 补上
 * Vite 风格的无扩展名 import 解析。
 *
 * 这些断言盯的是「拆分后必须不变的对外契约」：选择器的兜底语义、视图过滤与排序、
 * 计数规则。store 拆成子 store + 门面时，它们应当一条都不用改。
 */
const here = path.dirname(fileURLToPath(import.meta.url));
const sourcePath = path.resolve(here, '../src/lib/store.svelte.ts');
const stripped = ts.transpileModule(fs.readFileSync(sourcePath, 'utf8'), {
  compilerOptions: { target: ts.ScriptTarget.ESNext, module: ts.ModuleKind.ESNext }
}).outputText;
const compiled = compileModule(stripped, {
  generate: 'client',
  filename: 'store.svelte.mjs'
});
// 必须落在 src/lib 下：编译产物里的 `./demo-data` 等相对 import 要能原样解析。
const tmpPath = path.resolve(here, '../src/lib/.tmp-store.generated.mjs');
fs.writeFileSync(tmpPath, compiled.js.code);
let store;
try {
  ({ store } = await import(pathToFileURL(tmpPath).href));
} finally {
  fs.unlinkSync(tmpPath);
}

const list = (id, smart = false) => ({ id, name: id, color: '#123456', smart });
const tag = (id, kind = 'tag', over = {}) => ({
  id, name: id, kind, bg: '#fff', fg: '#000', order: 0, ...over
});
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
  source: 'manual',
  createdAt: '2026-01-01T00:00:00.000Z',
  completedAt: null,
  order: 0,
  ...over
});

// store 是模块级单例，用例之间必须显式复位，否则顺序会互相污染。
beforeEach(() => {
  store.tasks = [];
  store.lists = [list('today', true), list('work'), list('life'), list('all')];
  store.tags = [];
  store.activeListId = 'work';
  store.activeTagId = null;
  store.statsRange = 'month';
});

test('taskById：空 id 与不存在的 id 都返回 undefined，不做兜底对象', () => {
  store.tasks = [task({ id: 'a' })];
  assert.equal(store.taskById('a')?.id, 'a');
  assert.equal(store.taskById(null), undefined);
  assert.equal(store.taskById(''), undefined);
  assert.equal(store.taskById('missing'), undefined);
});

test('名称兜底：清单未命中给「未分类」，标签未命中给 id 本身', () => {
  store.lists = [list('work')];
  store.tags = [tag('urgent')];
  assert.equal(store.listName('work'), 'work');
  assert.equal(store.listName('missing'), '未分类');
  assert.equal(store.tagName('urgent'), 'urgent');
  // 与 listName 不同：标签找不到时回退成 id，而不是「未分类」——因为这个返回值会进 `#xxx` 文案，
  // 给「未分类」会变成 `#未分类`，比露出 id 更误导。
  assert.equal(store.tagName('missing'), 'missing');
  assert.equal(store.tagText('urgent'), '#urgent');
  assert.equal(store.tagText('missing'), '#missing');
});

test('todayListId 取 smart 清单，没有则退回首个清单', () => {
  assert.equal(store.todayListId, 'today');
  store.lists = [list('work'), list('life')];
  assert.equal(store.todayListId, 'work');
  store.lists = [];
  assert.equal(store.todayListId, 'today');
});

test('doneWindowDays：今天 3 天 / 全部不限 / 其它与标签 7 天', () => {
  store.activeListId = 'today';
  assert.equal(store.doneWindowDays, 3);
  store.activeListId = 'all';
  assert.equal(store.doneWindowDays, null);
  store.activeListId = 'work';
  assert.equal(store.doneWindowDays, 7);
  // 标签视图优先于清单：即便停在「全部」，选中标签后也只回看 7 天。
  store.activeListId = 'all';
  store.activeTagId = 'urgent';
  assert.equal(store.doneWindowDays, 7);
});

test('countForList：今天只算已开始的待办，全部算所有待办，普通清单含分类命中', () => {
  const past = new Date(Date.now() - 3600_000).toISOString();
  const future = new Date(Date.now() + 3600_000).toISOString();
  store.tasks = [
    task({ id: 'started', listId: 'work', startAt: past, order: 1 }),
    task({ id: 'notyet', listId: 'work', startAt: future, order: 2 }),
    task({ id: 'done', listId: 'work', status: 'done', order: 3 }),
    task({ id: 'bycategory', listId: 'life', categoryIds: ['work'], order: 4 })
  ];
  // 「今天」= 已到开始时间且未完成：future 与 done 都不算。
  assert.equal(store.countForList('today'), 2);
  // 「全部」= 所有未完成，不看开始时间。
  assert.equal(store.countForList('all'), 3);
  // 普通清单 = listId 命中 或 categoryIds 命中（后者是系统分类派生出来的），
  // 且**不看开始时间**——所以还没开始的 notyet 也算在内（这是它与「今天」的关键差别）。
  assert.equal(store.countForList('work'), 3);
  assert.equal(store.countForList('life'), 1);
});

test('countForTag：同时匹配用户标签与系统分类', () => {
  store.tasks = [
    task({ id: 'a', tagIds: ['urgent'], order: 1 }),
    task({ id: 'b', categoryIds: ['urgent'], order: 2 }),
    task({ id: 'c', tagIds: ['other'], order: 3 }),
    task({ id: 'd', tagIds: ['urgent'], status: 'done', order: 4 })
  ];
  assert.equal(store.countForTag('urgent'), 2);
  assert.equal(store.countForTag('other'), 1);
  assert.equal(store.countForTag('missing'), 0);
});

test('scopedTasks：按 order 升序，且清单命中 listId 或 categoryIds', () => {
  store.tasks = [
    task({ id: 'c', listId: 'work', order: 30 }),
    task({ id: 'a', listId: 'work', order: 10 }),
    task({ id: 'bycat', listId: 'life', categoryIds: ['work'], order: 20 }),
    task({ id: 'other', listId: 'life', order: 5 })
  ];
  store.activeListId = 'work';
  assert.deepEqual(store.scopedTasks.map((t) => t.id), ['a', 'bycat', 'c']);
});

test('scopedTasks：标签与清单是「与」关系，标签同样匹配 categoryIds', () => {
  store.tasks = [
    task({ id: 'both', listId: 'work', tagIds: ['urgent'], order: 1 }),
    task({ id: 'tagonly', listId: 'life', tagIds: ['urgent'], order: 2 }),
    task({ id: 'listonly', listId: 'work', tagIds: [], order: 3 }),
    task({ id: 'bycat', listId: 'work', categoryIds: ['urgent'], order: 4 })
  ];
  store.activeListId = 'work';
  store.activeTagId = 'urgent';
  assert.deepEqual(store.scopedTasks.map((t) => t.id), ['both', 'bycat']);
});

test('scopedTasks：「今天」与「全部」不做清单过滤', () => {
  store.tasks = [
    task({ id: 'a', listId: 'work', order: 1 }),
    task({ id: 'b', listId: 'life', order: 2 })
  ];
  store.activeListId = 'all';
  assert.deepEqual(store.scopedTasks.map((t) => t.id), ['a', 'b']);
});

test('viewTasks：今天视图过滤掉「还没到开始时间」的任务，其它视图不过滤', () => {
  const past = new Date(Date.now() - 3600_000).toISOString();
  const future = new Date(Date.now() + 3600_000).toISOString();
  store.tasks = [
    task({ id: 'started', startAt: past, order: 1 }),
    task({ id: 'notyet', startAt: future, order: 2 }),
    task({ id: 'nostart', startAt: null, order: 3 })
  ];
  store.activeListId = 'today';
  assert.deepEqual(store.viewTasks.map((t) => t.id), ['started', 'nostart']);
  // 普通清单不过滤开始时间：那里的任务是「清单里的全部」，不是「今天该做的」。
  store.activeListId = 'work';
  assert.deepEqual(store.viewTasks.map((t) => t.id), ['started', 'notyet', 'nostart']);
});

test('viewTasks：今天视图下选中标签后不再按开始时间过滤', () => {
  const future = new Date(Date.now() + 3600_000).toISOString();
  store.tasks = [task({ id: 'notyet', startAt: future, tagIds: ['urgent'], order: 1 })];
  store.activeListId = 'today';
  store.activeTagId = 'urgent';
  assert.deepEqual(store.viewTasks.map((t) => t.id), ['notyet']);
});

test('todayTasks：待办在前按 order，已完成在后', () => {
  const past = new Date(Date.now() - 3600_000).toISOString();
  store.tasks = [
    task({ id: 'done', status: 'done', completedAt: new Date().toISOString(), order: 1 }),
    task({ id: 'late', startAt: past, order: 90 }),
    task({ id: 'early', startAt: past, order: 10 })
  ];
  assert.deepEqual(store.todayTasks.map((t) => t.id), ['early', 'late', 'done']);
});

test('分类与用户标签分组：分类由清单派生，标签只留 kind=tag', () => {
  store.lists = [list('today', true), list('work'), list('life'), list('all')];
  store.tags = [
    tag('work', 'category'),
    tag('life', 'category'),
    tag('urgent'),
    tag('later', 'tag', { showInSidebar: true })
  ];
  assert.deepEqual(store.categoryTags.map((t) => t.id), ['work', 'life']);
  assert.deepEqual(store.userTags.map((t) => t.id), ['urgent', 'later']);
  assert.deepEqual(store.sidebarTags.map((t) => t.id), ['later']);
});

test('moveBranchChild：浏览器演示模式按目标下标等距重写父内顺序', async () => {
  store.tasks = [
    task({
      id: 'p',
      subtasks: [
        { id: 's1', text: '步骤一', done: false },
        { id: 's2', text: '步骤二', done: false }
      ]
    }),
    task({ id: 'c1', parent_id: 'p', branch_order: 0 }),
    task({ id: 'c2', parent_id: 'p', branch_order: 1 })
  ];

  await store.moveBranchChild('p', 's2', 0);

  assert.deepEqual(
    store.branchChildrenOf('p').map((row) => row.id),
    ['s2', 's1', 'c1', 'c2'],
    '清单步骤可以排到完整子任务之前'
  );
  // 等距重写：步骤写 order，完整子任务写 branch_order，两者共用一条序列。
  const parent = store.taskById('p');
  assert.deepEqual(
    parent.subtasks.map((step) => step.order),
    [1, 0]
  );
  assert.equal(store.taskById('c1').branch_order, 2);
  assert.equal(store.taskById('c2').branch_order, 3);
});

test('任务详情视图偏好按账号和工作区隔离，不修改全局默认', () => {
  const account = store.currentUserId;
  const workspace = store.activeWorkspaceId;
  try {
    store.currentUserId = 'view-preferences-owner';
    store.activeWorkspaceId = 'view-preferences-first';
    store.tasks = [task({ id: 'tree', branch_view_default: 'list' })];
    store.rememberBranchView(null, 'list');
    store.rememberBranchView('tree', 'graph');
    assert.equal(store.branchViewFor('tree'), 'graph');
    assert.equal(store.branchView, 'list');
    store.activeWorkspaceId = 'view-preferences-other';
    assert.equal(store.branchViewFor('tree'), 'list');
    store.activeWorkspaceId = 'view-preferences-first';
    store.currentUserId = 'view-preferences-viewer';
    assert.equal(store.branchViewFor('tree'), 'list');
  } finally {
    store.currentUserId = account;
    store.activeWorkspaceId = workspace;
  }
});
