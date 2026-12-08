const fs = require('node:fs');
const P = 'src/components/SettingsOverlay.svelte';
const src = fs.readFileSync(P, 'utf8').split('\n');
const start = src.findIndex((l) => l === '  .manage-list {');
if (start < 0) throw new Error('manage-list not found');
const addIdx = src.findIndex((l, i) => i > start && l === '  .manage-add .field-input {');
if (addIdx < 0) throw new Error('manage-add .field-input not found');
let end = addIdx + 1;
while (src[end] !== '  }') { end += 1; if (end > addIdx + 6) throw new Error('block end not found'); }
const raw = src.slice(start, end + 1);
const style = raw.map((l) => (l.startsWith('  ') ? l.slice(2) : l)).join('\n');
const markup = fs.readFileSync('.tmp-tasks-markup.txt', 'utf8').replace(/\n+$/, '');
const header = fs.readFileSync('.tmp-tasks-header.txt', 'utf8').replace(/\n+$/, '');
const head = [
  '<style>',
  '  /* 面板专属样式：.manage-* 只用于分类 / 标签管理区，随组件一起搬出父组件。',
  '     共享结构类（settings-panel / setting-group / setting-row 等）来自 settings-shared.css。 */',
].join('\n');
const tail = [
  '',
  '  /* app.css 已有 .segmented 的外壳与按钮底色，这里只补本面板按钮的内部排版（圆点 + 文字）。 */',
  '  .segmented button {',
  '    display: inline-flex;',
  '    align-items: center;',
  '    gap: 5px;',
  '  }',
  '</style>',
].join('\n');
const out = [header, '', markup, '', head, '', style, tail, ''].join('\n');
fs.writeFileSync('src/components/settings/TasksPanel.svelte', out);
console.log('styleStart=' + (start + 1) + ' styleEnd=' + (end + 1) + ' styleLines=' + raw.length);
console.log('outLines=' + out.split('\n').length);
console.log('braces=' + (style.match(/{/g) || []).length + '/' + (style.match(/}/g) || []).length);