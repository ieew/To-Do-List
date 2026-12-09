import { register } from 'node:module';

// 测试用：补上 Vite 式无扩展名 import 的解析。见 ts-resolve-loader.mjs。
register('./ts-resolve-loader.mjs', import.meta.url);
