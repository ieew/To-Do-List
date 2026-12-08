const fs = require('node:fs');
const P = 'src/components/SettingsOverlay.svelte';
const orig = fs.readFileSync(P, 'utf8');
fs.writeFileSync('.tmp-SettingsOverlay.backup.svelte', orig);
let src = orig.split('\n');
const find = (needle, from = 0) => {
  const i = src.findIndex((l, k) => k >= from && l.includes(needle));
  if (i < 0) throw new Error('not found: ' + needle);
  return i;
};

// 1) 替换 tasks 面板 markup
const tIdx = find("{:else if active === 'tasks'}");
const rIdx = find("{:else if active === 'reminders'}", tIdx);
if (rIdx - tIdx < 3) throw new Error('unexpected tasks block size: ' + (rIdx - tIdx));
const removedMarkup = src.slice(tIdx + 1, rIdx);
src.splice(tIdx + 1, rIdx - tIdx - 1, '        <TasksPanel bind:draft />');
console.log('markup removed lines=' + removedMarkup.length);

// 2) import
const impIdx = find("import RemindersPanel from './settings/RemindersPanel.svelte';");
src.splice(impIdx, 0, "  import TasksPanel from './settings/TasksPanel.svelte';");

// 3) 删除面板专属 state 与 handler（从 let newCategoryName 到 deleteTag 函数结束，含其后空行）
const sStart = find('  let newCategoryName = $state(\'\');');
const sEnd = find('  async function deleteTag(id: string): Promise<void> {');
const fnEnd = src.findIndex((l, k) => k > sEnd && l === '  }');
if (fnEnd < 0) throw new Error('deleteTag end not found');
const removedScript = src.slice(sStart, fnEnd + 1);
src.splice(sStart, fnEnd + 1 - sStart);
console.log('script removed lines=' + removedScript.length);
console.log('  head=' + JSON.stringify(removedScript[0]));
console.log('  tail=' + JSON.stringify(removedScript[removedScript.length - 1]));

// 清理遗留的连续空行
for (let i = src.length - 1; i > 0; i -= 1) {
  if (src[i] === '' && src[i - 1] === '') src.splice(i, 1);
}

// 4) 删除 priorities 常量（仅 tasks 面板使用）
const pIdx = find('  const priorities: { value: Priority; label: string }[] = [');
const pEnd = src.findIndex((l, k) => k > pIdx && l === '  ];');
if (pEnd < 0) throw new Error('priorities end not found');
console.log('priorities removed=' + JSON.stringify(src.slice(pIdx, pEnd + 1).length));
src.splice(pIdx, pEnd + 1 - pIdx);
// 其后的多余空行合并
if (src[pIdx] === '' && src[pIdx - 1] === '') src.splice(pIdx, 1);

// 5) Priority 类型不再使用
const tIdx2 = src.findIndex((l) => l.includes("import type { Priority, Role, Settings, SyncPreflight }"));
if (tIdx2 < 0) throw new Error('type import not found');
src[tIdx2] = src[tIdx2].replace('Priority, ', '');
console.log('type import -> ' + src[tIdx2].trim());

// 6) 删除 .manage-* 样式（tasks 面板专属）
const mStart = src.findIndex((l) => l === '  .manage-list {');
const mAdd = src.findIndex((l, k) => k > mStart && l === '  .manage-add .field-input {');
const mEnd = src.findIndex((l, k) => k > mAdd && l === '  }');
if (mStart < 0 || mAdd < 0 || mEnd < 0) throw new Error('manage style block not found');
console.log('style removed lines=' + (mEnd + 1 - mStart));
src.splice(mStart, mEnd + 1 - mStart);
if (src[mStart] === '' && src[mStart - 1] === '') src.splice(mStart, 1);

fs.writeFileSync(P, src.join('\n'));
console.log('newLines=' + src.length + ' oldLines=' + orig.split('\n').length);