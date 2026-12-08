const fs = require('node:fs');
const P = 'src/components/settings/TasksPanel.svelte';
const src = fs.readFileSync(P, 'utf8');
const style = fs.readFileSync('.tmp-style.txt', 'utf8').replace(/\n+$/, '');
const s = src.indexOf('<style>');
const e = src.indexOf('</style>') + '</style>'.length;
if (s < 0 || e < '</style>'.length) throw new Error('style not found');
fs.writeFileSync(P, src.slice(0, s) + style + src.slice(e));
console.log('rewritten');