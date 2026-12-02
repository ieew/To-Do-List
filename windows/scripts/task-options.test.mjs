import assert from 'node:assert/strict';
import { test } from 'node:test';
import { taskListOptions, taskCategoryOptions, taskTagOptions, taskCategorySelection } from '../src/lib/task-options.ts';

const list = (id, smart = false, name = id) => ({ id, smart, name, color: '#123456' });
const tag = (id, kind = 'tag') => ({ id, name: id, kind, bg: '#fff', fg: '#000', order: 0 });
const lists = [list('today', true), list('work'), list('life'), list('all')];
const tags = [tag('today', 'category'), tag('work', 'category'), tag('life', 'category'), tag('all', 'category'), tag('deleted', 'category'), tag('important')];

test('标签选项仅保留用户标签，不混入清单分类', () => {
  assert.deepEqual(taskTagOptions(tags).map((t) => t.id), ['important']);
  assert.deepEqual(taskTagOptions(tags.filter((t) => t.kind === 'category')), []);
});

test('清单和分类选项排除今天、全部和失效清单', () => {
  assert.deepEqual(taskListOptions(lists).map((l) => l.id), ['work', 'life']);
  assert.deepEqual(taskCategoryOptions(lists, tags).map((t) => t.id), ['work', 'life']);
});

test('从今天或全部新建回落到首个普通清单', () => {
  for (const id of ['today', 'all', 'missing', undefined]) {
    assert.deepEqual(taskCategorySelection(lists, [], id), ['work']);
  }
});

test('普通清单上下文及有效多分类顺序保留并去重', () => {
  assert.deepEqual(taskCategorySelection(lists, [], 'life'), ['life']);
  assert.deepEqual(taskCategorySelection(lists, ['life', 'today', 'work', 'all', 'life']), ['life', 'work']);
});

test('过期选择过滤后使用当前有效清单', () => {
  assert.deepEqual(taskCategorySelection(lists, ['deleted', 'today'], 'life'), ['life']);
});

test('仅有系统视图或无清单时绝不回退到今天或全部', () => {
  for (const options of [[], [list('today', true), list('all')]]) {
    assert.deepEqual(taskCategorySelection(options, ['today', 'all'], 'today'), []);
    assert.deepEqual(taskCategoryOptions(options, tags), []);
  }
});

test('工作区前缀和改名不改变智能清单判定，不按显示名称误伤普通清单', () => {
  const options = [list('ws-today', true, '已改名'), list('custom', false, '今天')];
  assert.deepEqual(taskListOptions(options).map((l) => l.id), ['custom']);
  assert.deepEqual(taskCategorySelection(options, ['ws-today']), ['custom']);
});

test('过滤不修改供浏览视图使用的原始投影', () => {
  const before = structuredClone({ lists, tags });
  taskListOptions(lists);
  taskCategoryOptions(lists, tags);
  taskTagOptions(tags);
  taskCategorySelection(lists, ['today']);
  assert.deepEqual({ lists, tags }, before);
});
