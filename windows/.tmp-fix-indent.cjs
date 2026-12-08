const fs = require('node:fs');
const P = 'src/components/settings/TasksPanel.svelte';
const src = fs.readFileSync(P, 'utf8').split('\n');
const styleStart = src.findIndex((l) => l === '<style>');
const styleEnd = src.findIndex((l) => l === '</style>');
if (styleStart < 0 || styleEnd < 0) throw new Error('style block not found');
for (let i = styleStart + 1; i < styleEnd; i += 1) {
  if (src[i].trim() === '') { src[i] = ''; continue; }
  if (!/^  \s*\S/.test(src[i]) && !/^  \//.test(src[i])) src[i] = '  ' + src[i];
}
fs.writeFileSync(P, src.join('\n'));
console.log('ok');