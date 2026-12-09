import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  doneWindowDays,
  groups,
  progress,
  rangeTasks,
  searchResults,
  scopedTasks,
  viewTasks
} from '../src/lib/selectors.ts';

/**
 * 派生视图的纯函数测试。
 *
 * 这些逻辑以前是 TodoStore 的 getter，只能连整个 store 一起验；抽成纯函数后
 * `now` 由调用方给出，时间相关的边界（统计窗口、完成时间收敛）变得完全确定，
 * 不必依赖真实时钟，也就不会出现「月末跑挂、月初跑过」的偶发失败。
 */
const NOW = new Date('2026-03-15T12:00:00');
const iso = (d) => d.toISOString();
const at = (month, day, hour = 12) => new Date(2026, month - 1, day, hour, 0, 0);

const list = (id, smart = false) => ({ id, name: id, color: '#123456', smart });
const tag = (id, kind = 'tag', over = {}) => ({
  id, name: id, kind, bg: '#fff', fg: '#000', order: 0, ...over
});
const task = (over = {}) => ({
  id: 't1', title: '任务', notes: '', startAt: null, dueAt: null, remindAt: null,
  priority: 'mid', status: 'todo', listId: 'work', categoryIds: [], tagIds: [],
  subtasks: [], source: 'manual', createdAt: '2026-01-01T00:00:00.000Z',
  completedAt: null, order: 0, ...over
});

const ctx = (over = {}) => ({
  tasks: [],
  lists: [list('today', true), list('work'), list('life'), list('all')],
  tags: [],
  activeListId: 'work',
  activeTagId: null,
  search: '',
  doneLimit: 5,
  statsRange: 'month',
  view: 'today',
  now: NOW,
  ...over
});

test('rangeTasks：month 只留本月截止的任务，没有截止时间的一律排除', () => {
  const c = ctx({
    statsRange: 'month',
    tasks: [
      task({ id: 'in', dueAt: iso(at(3, 20)) }),
      task({ id: 'before', dueAt: iso(at(2, 28)) }),
      task({ id: 'after', dueAt: iso(at(4, 1)) }),
      task({ id: 'none', dueAt: null })
    ]
  });
  assert.deepEqual(rangeTasks(c).map((t) => t.id), ['in']);
});

test('rangeTasks：week 从本周一起算，all 原样返回', () => {
  // 2026-03-15 是周日，本周一是 2026-03-09。
  const tasks = [
    task({ id: 'mon', dueAt: iso(at(3, 9)) }),
    task({ id: 'sun', dueAt: iso(at(3, 15)) }),
    task({ id: 'prev', dueAt: iso(at(3, 8)) })
  ];
  assert.deepEqual(rangeTasks(ctx({ statsRange: 'week', tasks })).map((t) => t.id), ['mon', 'sun']);
  assert.deepEqual(rangeTasks(ctx({ statsRange: 'all', tasks })).map((t) => t.id), ['mon', 'sun', 'prev']);
});

test('searchResults：空查询返回 null，命中标题/备注/标签任一即可', () => {
  const tasks = [
    task({ id: 'title', title: '季度汇报', order: 2 }),
    task({ id: 'notes', notes: '提到汇报', order: 1 }),
    task({ id: 'bytag', tagIds: ['urgent'], order: 3 }),
    task({ id: 'miss', title: '买菜', order: 4 })
  ];
  const tags = [tag('urgent', 'tag', { name: '紧急' })];
  assert.equal(searchResults(ctx({ search: '  ', tasks, tags })), null);
  assert.deepEqual(searchResults(ctx({ search: '汇报', tasks, tags })).map((t) => t.id), ['notes', 'title']);
  // 标签按 name 命中，不是按 id。
  assert.deepEqual(searchResults(ctx({ search: '紧急', tasks, tags })).map((t) => t.id), ['bytag']);
});

test('groups：搜索优先，且只返回一个 search 组', () => {
  const tasks = [task({ id: 'a', title: '汇报' })];
  const g = groups(ctx({ search: '汇报', tasks }));
  assert.equal(g.length, 1);
  assert.equal(g[0].key, 'search');
  assert.deepEqual(g[0].tasks.map((t) => t.id), ['a']);
});

test('groups：今天视图不含「即将到来」，全部视图才分组它', () => {
  const tasks = [
    task({ id: 'started', startAt: iso(at(3, 15, 9)), order: 1 }),
    task({ id: 'future', startAt: iso(at(3, 20)), order: 2 }),
    task({ id: 'doneNew', status: 'done', completedAt: iso(at(3, 14)), order: 3 }),
    task({ id: 'doneOld', status: 'done', completedAt: iso(at(2, 1)), order: 4 })
  ];
  // 注意这个容易误解的交互：「今天」视图里 viewTasks 已经把未开始的任务滤掉了，
  // 所以 groups 拿到的 base 里根本没有 future，不会产生「即将到来」组。
  const todayView = groups(ctx({ activeListId: 'today', tasks }));
  assert.deepEqual(todayView.map((g) => g.key), ['today', 'done']);
  assert.deepEqual(todayView[0].tasks.map((t) => t.id), ['started']);
  // 今天清单窗口 3 天：2 月的 doneOld 被收敛掉。
  assert.deepEqual(todayView[1].tasks.map((t) => t.id), ['doneNew']);

  // 「全部」视图不做开始时间过滤，future 才成为「即将到来」；窗口不限，两条已完成都在。
  const allView = groups(ctx({ activeListId: 'all', tasks }));
  assert.deepEqual(allView.map((g) => g.key), ['today', 'upcoming', 'done']);
  assert.deepEqual(allView[1].tasks.map((t) => t.id), ['future']);
  assert.deepEqual(allView[2].tasks.map((t) => t.id), ['doneNew', 'doneOld']);
});

test('progress：只算今天，空集为 0%', () => {
  const empty = progress(ctx({ tasks: [] }));
  assert.deepEqual(empty, { done: 0, total: 0, pct: 0 });

  const tasks = [
    task({ id: 'open', startAt: iso(at(3, 15, 9)) }),
    task({ id: 'done', status: 'done', completedAt: iso(at(3, 15, 10)) }),
    task({ id: 'future', startAt: iso(at(3, 20)) }),
    task({ id: 'doneOld', status: 'done', completedAt: iso(at(3, 1)) })
  ];
  // 今天未完成 1 + 今天完成 1 = 2，pct 50%；future 与 doneOld 都不进今天。
  assert.deepEqual(progress(ctx({ activeListId: 'today', tasks })), { done: 1, total: 2, pct: 50 });
});

test('viewTasks 与 scopedTasks 的关系：今天视图只做开始时间过滤', () => {
  const tasks = [
    task({ id: 'a', startAt: iso(at(3, 15, 9)), order: 1 }),
    task({ id: 'b', startAt: iso(at(3, 20)), order: 2 })
  ];
  const today = ctx({ activeListId: 'today', tasks });
  assert.deepEqual(scopedTasks(today).map((t) => t.id), ['a', 'b']);
  assert.deepEqual(viewTasks(today).map((t) => t.id), ['a']);
});

test('doneWindowDays：标签优先于清单', () => {
  assert.equal(doneWindowDays(ctx({ activeListId: 'today' })), 3);
  assert.equal(doneWindowDays(ctx({ activeListId: 'all' })), null);
  assert.equal(doneWindowDays(ctx({ activeListId: 'work' })), 7);
  assert.equal(doneWindowDays(ctx({ activeListId: 'all', activeTagId: 'x' })), 7);
});
