const fs = require('node:fs');
for (const P of ['src/components/SettingsOverlay.svelte', 'src/components/settings/TasksPanel.svelte']) {
  const txt = fs.readFileSync(P, 'utf8');
  const c = (re) => (txt.match(re) || []).length;
  console.log(P);
  console.log('  <div> open=' + c(/<div\b/g) + ' close=' + c(/<\/div>/g));
  console.log('  {#if}=' + c(/{#if\b/g) + ' {:else if}=' + c(/\{:else if\b/g) + ' {:else}=' + c(/\{:else\}/g) + ' {/if}=' + c(/\{\/if\}/g));
  console.log('  {#each}=' + c(/{#each\b/g) + ' {/each}=' + c(/\{\/each\}/g));
  console.log('  <style>=' + c(/<style>/g) + ' </style>=' + c(/<\/style>/g));
  const styleStart = txt.indexOf('<style>');
  const styleEnd = txt.indexOf('</style>');
  if (styleStart >= 0) {
    const css = txt.slice(styleStart, styleEnd);
    console.log('  css braces=' + c.call(null, /x/) + (css.match(/{/g) || []).length + '/' + (css.match(/}/g) || []).length);
  }
}