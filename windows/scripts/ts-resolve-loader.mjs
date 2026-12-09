import { fileURLToPath, pathToFileURL } from 'node:url';
import path from 'node:path';
import fs from 'node:fs';

/**
 * 让 node 能解析 Vite 风格的无扩展名相对 import（`./demo-data` → `./demo-data.ts`）。
 *
 * 为什么需要：store 这类模块在 Vite 下靠插件解析扩展名，而 node 的 ESM 要求显式扩展。
 * 测试要跑真实模块就必须补这一步，否则只能把模块改写一遍——那样测的就不是原物了。
 *
 * 注意不能简单用 `path.extname(specifier) === ''` 判断：`./ipc-bindings.generated` 的
 * extname 是 `.generated`，会被误判成「已带扩展名」而跳过。
 */
const KNOWN_EXT = /\.(ts|mts|cts|js|mjs|cjs|json|svelte)$/;

export async function resolve(specifier, context, nextResolve) {
  if (specifier.startsWith('.') && !KNOWN_EXT.test(specifier)) {
    const parent = context.parentURL ? fileURLToPath(context.parentURL) : process.cwd();
    const base = path.resolve(path.dirname(parent), specifier);
    for (const ext of ['.ts', '.svelte.ts', '.js', '.mjs']) {
      if (fs.existsSync(base + ext)) return nextResolve(pathToFileURL(base + ext).href, context);
      const idx = path.join(base, 'index' + ext);
      if (fs.existsSync(idx)) return nextResolve(pathToFileURL(idx).href, context);
    }
  }
  return nextResolve(specifier, context);
}