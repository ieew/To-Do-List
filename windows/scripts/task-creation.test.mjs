import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { test } from 'node:test';
import { build, transform } from 'esbuild';
import { compileModule } from 'svelte/compiler';

// 编译真实 store，只有 IPC 边界替身；不启动服务器、不访问真实工作区数据。
async function loadStore(native) {
  const result = await build({
    stdin: {
      contents: "export { store } from './src/lib/store.svelte.ts'; export { ipc } from './src/lib/ipc.ts';",
      resolveDir: fileURLToPath(new URL('..', import.meta.url)),
      loader: 'ts'
    },
    bundle: true,
    write: false,
    platform: 'node',
    format: 'esm',
    plugins: [{
      name: 'store-test',
      setup(builder) {
        builder.onLoad({ filter: /\.svelte\.ts$/ }, async ({ path }) => {
          const source = await readFile(path, 'utf8');
          const { code } = await transform(source, { loader: 'ts', target: 'esnext' });
          return { contents: compileModule(code, { filename: path, generate: 'server' }).js.code, loader: 'js' };
        });
        builder.onLoad({ filter: /[\\/]ipc\.ts$/ }, () => ({
          contents: 'export const isTauri = ' + native + '; export const errorMessage = String; export const ipc = { calls: [], async createTask(input) { this.calls.push(input); return "native-created"; } };',
          loader: 'js'
        }));
      }
    }]
  });
  const module = await import('data:text/javascript;base64,' + Buffer.from(result.outputFiles[0].text).toString('base64'));
  module.store.showToast = (message) => { module.store.toast = { message }; };
  return module;
}

const preview = await loadStore(false);
const native = await loadStore(true);
const lists = [
  { id: 'ws-today', name: '今天', smart: true, color: '#123' },
  { id: 'work', name: '工作', color: '#123' },
  { id: 'life', name: '生活', color: '#123' }
];
const tags = [
  ...lists.map((list) => ({ ...list, kind: 'category', bg: '#fff', fg: '#000', order: 0 })),
  { id: 'important', name: '重要', kind: 'tag', bg: '#fff', fg: '#000', order: 1 }
];

function reset(store) {
  store.lists = structuredClone(lists);
  store.tags = structuredClone(tags);
  store.tasks = [];
  store.history = [];
  store.activeTagId = null;
}

test('真实 store 从今天和全部新建时只写普通清单，自动视图仍包含任务', async () => {
  const { store } = preview;
  for (const activeId of ['ws-today', 'all']) {
    reset(store);
    store.activeListId = activeId;
    const task = await store.createTask({ title: '回归任务' });
    assert.equal(task.listId, 'work');
    assert.deepEqual(task.categoryIds, ['work']);
    assert.ok(store.scopedTasks.some((item) => item.id === task.id));
    assert.equal(store.activeListId, activeId);
  }
});

test('真实 store 保留普通清单上下文、用户标签并剔除分类型标签', async () => {
  const { store } = preview;
  reset(store);
  store.activeListId = 'life';
  const task = await store.createTask({ title: '标签回归', tagIds: ['work', 'ws-today', 'important', 'important'] });
  assert.equal(task.listId, 'life');
  assert.deepEqual(task.categoryIds, ['life']);
  assert.deepEqual(task.tagIds, ['important']);
  assert.deepEqual(store.categoryTags.map((tag) => tag.id), ['work', 'life']);
  assert.deepEqual(store.userTags.map((tag) => tag.id), ['important']);
});

test('原生 IPC 提交与预览使用同一套过滤规则', async () => {
  const { store, ipc } = native;
  reset(store);
  ipc.calls = [];
  store.refresh = async () => {};
  store.taskById = (id) => ({ id });
  const task = await store.createTask({
    title: '原生回归', listId: 'ws-today', categoryIds: ['ws-today', 'life', 'all'], tagIds: ['work', 'important']
  });
  assert.equal(task.id, 'native-created');
  assert.equal(ipc.calls.length, 1);
  assert.equal(ipc.calls[0].listId, 'life');
  assert.deepEqual(ipc.calls[0].categoryIds, ['life']);
  assert.deepEqual(ipc.calls[0].tagIds, ['important']);
});

test('没有普通清单时不创建任务也不发 IPC，恢复普通清单后可以创建', async () => {
  for (const { store, ipc } of [preview, native]) {
    reset(store);
    ipc.calls = [];
    store.lists = [structuredClone(lists[0])];
    assert.equal(await store.createTask({ title: '不应创建' }), null);
    assert.equal(store.tasks.length, 0);
    assert.equal(ipc.calls.length, 0);
    assert.equal(store.toast.message, '请先创建清单');
    store.lists = structuredClone(lists);
    assert.ok(await store.createTask({ title: '可以创建' }));
  }
});
