<script lang="ts">
  import { commands } from '../lib/ipc-bindings.generated';
  import { errorMessage, isTauri } from '../lib/ipc';
  import { loadTaskAttachments, saveTaskAttachments, type LocalTaskAttachment } from '../lib/task-attachments';

  let { taskId, items = $bindable([]), disabled = false }: {
    taskId?: string;
    items?: LocalTaskAttachment[];
    disabled?: boolean;
  } = $props();
  let path = $state('');
  let error = $state('');
  let busy = $state(false);
  let loadedTaskId = $state<string>();
  const ready = $derived(!taskId || loadedTaskId === taskId);
  let expanded = $state<string | null>(null);
  let previews = $state<Record<string, string>>({});
  const allowed = ['image/png', 'image/jpeg', 'image/gif', 'image/webp', 'image/bmp', 'image/avif'];

  $effect(() => {
    const id = taskId;
    if (!id) return;
    let active = true;
    loadedTaskId = undefined;
    void loadTaskAttachments(id).then((loaded) => {
      if (!active) return;
      items = loaded;
      loadedTaskId = id;
    }).catch((e) => {
      if (active) error = `读取附件失败：${errorMessage(e)}`;
    });
    return () => { active = false; };
  });

  $effect(() => {
    const urls: Record<string, string> = {};
    for (const item of items) {
      if (item.kind === 'image') urls[item.id] = URL.createObjectURL(item.blob);
    }
    previews = urls;
    return () => Object.values(urls).forEach((url) => URL.revokeObjectURL(url));
  });

  async function update(next: LocalTaskAttachment[]): Promise<boolean> {
    if (busy || disabled || !ready) return false;
    error = '';
    busy = true;
    try {
      if (taskId) await saveTaskAttachments(taskId, next);
      items = next;
      return true;
    } catch (e) {
      error = `保存附件失败：${errorMessage(e)}`;
      return false;
    } finally {
      busy = false;
    }
  }

  async function addImages(files: File[]): Promise<void> {
    if (busy || disabled || !ready) return;
    const next = [...items];
    let skipped = false;
    for (const file of files) {
      if (!allowed.includes(file.type) || file.size === 0 || file.size > 10 * 1024 * 1024 ||
          next.filter((item) => item.kind === 'image').length >= 8) {
        skipped = true;
        continue;
      }
      next.push({ id: crypto.randomUUID(), kind: 'image', name: file.name || '粘贴的图片', blob: file });
    }
    if (next.length > items.length && !await update(next)) return;
    if (skipped) error = '部分图片未添加：每个任务最多 8 张，每张最多 10 MB，仅支持常见位图格式。';
  }

  function paste(event: ClipboardEvent): void {
    if (event.defaultPrevented || disabled || busy || !ready) return;
    const files = [...(event.clipboardData?.files ?? [])].filter((file) => file.type.startsWith('image/'));
    if (!files.length) return;
    event.preventDefault();
    void addImages(files);
  }

  async function addPath(): Promise<void> {
    const value = path.trim().replace(/^"(.*)"$/, '$1').replaceAll('/', '\\');
    if (!/^[a-z]:\\[^\\]/i.test(value) || /[:<>"|?*\x00-\x1f]/.test(value.slice(2)) || value.endsWith('\\')) {
      error = '请输入带盘符的 Windows 文件完整路径，例如 C:\\文档\\计划.pdf。';
      return;
    }
    if (items.some((item) => item.kind === 'file' && item.path.toLowerCase() === value.toLowerCase())) {
      error = '该路径已添加。';
      return;
    }
    if (await update([...items, { id: crypto.randomUUID(), kind: 'file', name: value.split('\\').at(-1) ?? value, path: value }])) path = '';
  }

  async function open(path: string): Promise<void> {
    error = '';
    try {
      if (!isTauri) throw new Error('请在 Windows 桌面应用中打开。');
      await commands.openTaskLocalFile(path);
    } catch (e) {
      error = `无法打开文件：${errorMessage(e)}`;
    }
  }
</script>

<svelte:window onpaste={paste} />

<section class="attachments" aria-label="任务附件" data-task-attachments>
  <div class="attachment-head"><strong>附件</strong><span>仅此设备，不同步</span></div>
  {#if !ready && !error}<p>正在读取附件…</p>{/if}
  <div class="controls">
    <label class="import">
      导入图片
      <input type="file" multiple accept={allowed.join(',')} disabled={disabled || busy || !ready}
        onchange={(event) => {
          const input = event.currentTarget;
          void addImages([...input.files ?? []]);
          input.value = '';
        }} />
    </label>
    <span>也可按 Ctrl+V 粘贴截图</span>
  </div>
  {#if items.some((item) => item.kind === 'image')}
    <div class="images">
      {#each items as item (item.id)}
        {#if item.kind === 'image' && previews[item.id]}
          <div class="image">
            <button type="button" title={item.name} aria-label={'预览 ' + item.name} onclick={() => expanded = expanded === item.id ? null : item.id}>
              <img src={previews[item.id]} alt={item.name} />
            </button>
            <button type="button" class="remove" aria-label={'移除 ' + item.name} disabled={disabled || busy} onclick={() => void update(items.filter((entry) => entry.id !== item.id))}>×</button>
          </div>
        {/if}
      {/each}
    </div>
  {/if}
  {#if expanded && previews[expanded]}
    <button type="button" class="preview" aria-label="收起图片预览" onclick={() => expanded = null}>
      <img src={previews[expanded]} alt="附件大图，点击收起" />
    </button>
  {/if}
  <div class="path-row">
    <input class="field-input" placeholder="粘贴本地文件完整路径" aria-label="本地文件完整路径" bind:value={path}
      disabled={disabled || busy || !ready} onkeydown={(event) => {
        if (event.key === 'Enter' && !event.isComposing) { event.preventDefault(); event.stopPropagation(); if (path.trim()) void addPath(); }
      }} />
    <button type="button" class="btn" disabled={disabled || busy || !ready || !path.trim()} onclick={addPath}>添加路径</button>
  </div>
  {#each items as item (item.id)}
    {#if item.kind === 'file'}
      <div class="file">
        <button type="button" class="file-link" title={item.path} onclick={() => void open(item.path)}>{item.name}</button>
        <button type="button" class="remove" aria-label={'移除 ' + item.name} disabled={disabled || busy} onclick={() => void update(items.filter((entry) => entry.id !== item.id))}>×</button>
      </div>
    {/if}
  {/each}
  {#if error}<p class="error" role="alert">{error}</p>{/if}
</section>

<style>
  .attachments { display: grid; gap: 8px; padding: 10px; border: 1px solid var(--color-border); border-radius: var(--radius-md); font-size: 12px; }
  .attachment-head, .controls, .path-row, .file { display: flex; align-items: center; gap: 8px; }
  .attachment-head { justify-content: space-between; }
  .attachment-head span, .controls span { opacity: .7; }
  .import { cursor: pointer; position: relative; overflow: hidden; padding: 5px 8px; border: 1px solid var(--color-border); border-radius: 6px; }
  .import input { position: absolute; inset: 0; opacity: 0; width: 100%; cursor: pointer; }
  .import:focus-within { outline: 2px solid currentColor; }
  .import:has(input:disabled) { opacity: .5; }
  .path-row input { flex: 1; min-width: 0; }
  .path-row button { white-space: nowrap; }
  .images { display: flex; gap: 8px; flex-wrap: wrap; }
  .image { position: relative; }
  .image img { width: 64px; height: 52px; object-fit: cover; border-radius: 5px; display: block; }
  .remove { padding: 2px 6px; border-radius: 4px; background: var(--color-card); }
  .image .remove { position: absolute; right: 0; top: 0; }
  .preview img { object-fit: contain; width: 100%; max-height: 320px; display: block; }
  .file-link { text-align: left; text-decoration: underline; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .error { color: var(--color-danger, #b42318); overflow-wrap: anywhere; }
  p { margin: 0; }
</style>
