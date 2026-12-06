// 剪贴板暂存的逻辑测试。
//
// 这里注入一个假的剪贴板，不依赖 Tauri 或浏览器：暂存的全部风险都在
// 「读到什么、写了什么、还原成什么」这三步上，用内存实现就能完整覆盖。
//
// 运行：node --test scripts/clipboard-stash.test.mjs

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

/** 用 esbuild 把 TS 源码转成可直接 import 的 ESM（Tauri 与 ipc 依赖被替换掉）。 */
function loadStash() {
  const dir = mkdtempSync(join(tmpdir(), 'stash-'));
  const out = join(dir, 'clipboard-stash.mjs');
  execFileSync(
    process.execPath,
    [
      'node_modules/esbuild/bin/esbuild',
      'src/lib/clipboard-stash.ts',
      '--format=esm',
      '--platform=node',
      `--outfile=${out}`,
      '--log-level=error'
    ],
    { cwd: process.cwd(), stdio: 'inherit' }
  );
  // 转译产物里还留着两行 import：ipc（只用于判断 isTauri）和
  // clipboard-manager（只在 isTauri 分支执行）。测试固定走浏览器分支，
  // 把这两行换成等价桩，Node 就不必解析这些只存在于打包器里的包。
  const code = readFileSync(out, 'utf8')
    .replace(/^import\s*\{[^}]*\}\s*from\s*["']@tauri-apps\/plugin-clipboard-manager["']\s*;?$/m, '')
    .replace(
      /^import\s*\{[^}]*\}\s*from\s*["'][^"']*ipc["']\s*;?$/m,
      'const isTauri = false;'
    );
  return import(`data:text/javascript;base64,${Buffer.from(code).toString('base64')}`);
}

const { ClipboardStash } = await loadStash();

/** 内存剪贴板；canRead/canWrite 用来模拟权限被拒。 */
function fakeClipboard(initial = '', opts = {}) {
  let value = initial;
  const writes = [];
  return {
    writes,
    read: async () => {
      if (opts.canRead === false) throw new Error('denied');
      return value;
    },
    write: async (text) => {
      if (opts.canWrite === false) throw new Error('denied');
      value = text;
      writes.push(text);
    },
    peek: () => value
  };
}

test('暂存原内容并在结束时还原', async () => {
  const clip = fakeClipboard('用户原本复制的文字');
  const stash = new ClipboardStash(clip);

  assert.equal((await stash.begin()).status, 'isolated');
  assert.equal(clip.peek(), '', '进入隔离后剪贴板应为空');
  assert.equal(stash.active, true);

  await clip.write('AI 回复内容');
  assert.equal(await stash.end(), true);
  assert.equal(clip.peek(), '用户原本复制的文字', '结束时应还原原件');
  assert.equal(stash.active, false);
});

test('重复进入不覆盖已暂存的原件', async () => {
  const clip = fakeClipboard('原件');
  const stash = new ClipboardStash(clip);

  await stash.begin();
  await clip.write('AI 内容');
  // 第二次进入（例如切换通道再切回来）：不应把 AI 内容当成用户原件。
  assert.equal((await stash.begin()).status, 'isolated');
  await stash.end();
  assert.equal(clip.peek(), '原件');
});

test('剪贴板原本为空时不写剪贴板，也不需要还原', async () => {
  const clip = fakeClipboard('');
  const stash = new ClipboardStash(clip);

  assert.equal((await stash.begin()).status, 'empty');
  assert.equal(clip.writes.length, 0, '本来就空就不该写');
  assert.equal(await stash.end(), false);
});

test('读不到剪贴板时放弃隔离，不破坏原状态', async () => {
  const clip = fakeClipboard('原件', { canRead: false });
  const stash = new ClipboardStash(clip);

  assert.equal((await stash.begin()).status, 'unavailable');
  assert.equal(stash.active, false);
  assert.equal(clip.peek(), '原件', '原件不能被动');
});

test('清空失败时回滚为未隔离', async () => {
  const clip = fakeClipboard('原件', { canWrite: false });
  const stash = new ClipboardStash(clip);

  assert.equal((await stash.begin()).status, 'unavailable');
  assert.equal(stash.active, false, '清不掉就不该声称已隔离');
});

test('end 可重复调用且无副作用', async () => {
  const clip = fakeClipboard('原件');
  const stash = new ClipboardStash(clip);

  await stash.begin();
  assert.equal(await stash.end(), true);
  const count = clip.writes.length;
  assert.equal(await stash.end(), false);
  assert.equal(clip.writes.length, count, '重复 end 不应再写剪贴板');
});

test('未开始时调用 end 是空操作', async () => {
  const clip = fakeClipboard('原件');
  const stash = new ClipboardStash(clip);

  assert.equal(await stash.end(), false);
  assert.equal(clip.writes.length, 0);
});
