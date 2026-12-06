<script lang="ts">
  import { FileText } from 'lucide-svelte';
  import { attachmentViewer } from '../lib/attachment-viewer.svelte';
  import { commands } from '../lib/ipc-bindings.generated';
  import { errorMessage, isTauri } from '../lib/ipc';
  import { loadTaskAttachments, saveTaskAttachments, type LocalTaskAttachment } from '../lib/task-attachments';

  let { taskId, items = $bindable([]), pasting = $bindable(false), disabled = false }: {
    taskId?: string;
    items?: LocalTaskAttachment[];
    disabled?: boolean;
    pasting?: boolean;
  } = $props();
  let path = $state('');
  let error = $state('');
  let busy = $state(false);
  let opening = $state(false);
  let loadedTaskId = $state<string>();
  const ready = $derived(!taskId || loadedTaskId === taskId);
  let thumbnails = $state<Record<string, string>>({});
  const requested = new Set<string>();
  let previews = $state<Record<string, string>>({});
  const allowed = ['image/png', 'image/jpeg', 'image/gif', 'image/webp', 'image/bmp', 'image/avif'];
  const viewerImageExtensions = new Set([
    'png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp', 'avif', 'tif', 'tiff', 'ico'
  ]);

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

  $effect(() => {
    if (!isTauri) return;
    for (const item of items) {
      if (item.kind !== 'file' || requested.has(item.id)) continue;
      requested.add(item.id);
      void commands.getTaskLocalFileThumbnail(item.path).then((image) => {
        if (image?.startsWith('data:image/png;base64,') && items.some((entry) => entry.id === item.id)) {
          thumbnails[item.id] = image;
        }
      }).catch(() => {}); // 没有系统缩略图时显示通用文件图标。
    }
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

  function normalizePath(raw: string): string | null {
    const value = raw.trim().replace(/^"(.*)"$/, '$1').replaceAll('/', '\\');
    if (!/^[a-z]:\\[^\\]/i.test(value) || /[:<>"|?*\x00-\x1f]/.test(value.slice(2)) || value.endsWith('\\')) return null;
    return value;
  }

  async function addPaths(paths: string[]): Promise<boolean> {
    const next = [...items];
    const existing = new Set(items.flatMap((item) => item.kind === 'file' ? [item.path.toLowerCase()] : []));
    let skipped = false;
    for (const raw of paths) {
      const value = normalizePath(raw);
      if (!value || existing.has(value.toLowerCase())) { skipped = true; continue; }
      existing.add(value.toLowerCase());
      next.push({ id: crypto.randomUUID(), kind: 'file', name: value.split('\\').at(-1) ?? value, path: value });
    }
    const changed = next.length > items.length;
    const saved = changed && await update(next);
    if (skipped && (saved || !changed)) error = '已跳过重复或无效的路径。请使用带盘符的 Windows 本地文件完整路径。';
    return saved;
  }

  async function addPath(): Promise<void> {
    if (await addPaths([path])) path = '';
  }

  async function readClipboard(images: File[], textPaths: string[], explicit = false): Promise<void> {
    if (pasting || busy || disabled || !ready) return;
    pasting = true;
    let nativeError: unknown;
    try {
      let paths: string[] = [];
      if (isTauri) {
        try { paths = await commands.readTaskClipboardFiles(); }
        catch (e) { nativeError = e; }
      }
      if (disabled || !ready) return;
      if (paths.length) await addPaths(paths);
      else if (images.length) await addImages(images);
      else if (textPaths.length) await addPaths(textPaths);
      else if (explicit) error = nativeError ? `读取剪贴板失败：${errorMessage(nativeError)}` : '剪贴板里没有复制的文件。请在资源管理器选中文件并按 Ctrl+C。';
    } finally {
      pasting = false;
    }
  }

  function paste(event: ClipboardEvent): void {
    if (attachmentViewer.item) return;
    if (event.defaultPrevented || disabled || busy || !ready) return;
    const files = [...(event.clipboardData?.files ?? [])];
    const images = files.filter((file) => file.type.startsWith('image/'));
    const rawPaths = (event.clipboardData?.getData('text/plain') ?? '').trim().split(/\r?\n/);
    const textPaths = rawPaths.every((entry) => normalizePath(entry) !== null) ? rawPaths : [];
    const inAttachments = event.target instanceof Element && !!event.target.closest('[data-task-attachments]');
    const editable = event.target instanceof Element && !!event.target.closest('input, textarea, [contenteditable]');
    if (files.length || (textPaths.length && (inAttachments || !editable))) event.preventDefault();
    // WebView 可能不暴露 CF_HDROP；即使没有 files 也查询原生剪贴板。
    if (isTauri || images.length || (textPaths.length && (inAttachments || !editable))) {
      void readClipboard(images, inAttachments || !editable ? textPaths : []);
    }
  }

  function fileExtension(name: string): string {
    const dot = name.lastIndexOf('.');
    return dot >= 0 ? name.slice(dot + 1).toLowerCase() : '';
  }

  /** 图片与 PDF 交给内置查看器；其他文件只在资源管理器中定位。 */
  function isViewable(item: LocalTaskAttachment): boolean {
    if (item.kind === 'image') return true;
    const extension = fileExtension(item.name);
    return extension === 'pdf' || viewerImageExtensions.has(extension);
  }

  function openLabel(item: LocalTaskAttachment): string {
    return isViewable(item) ? '用查看器打开 ' + item.name : '在资源管理器中定位 ' + item.name;
  }

  async function open(item: LocalTaskAttachment): Promise<void> {
    if (opening) return;
    error = '';
    if (!isTauri) {
      error = '请在 Windows 桌面应用中打开。';
      return;
    }
    if (item.kind === 'image') {
      const src = previews[item.id];
      if (!src) {
        error = '图片预览还在加载，请稍后再试。';
        return;
      }
      attachmentViewer.open({ kind: 'image', name: item.name, src });
      return;
    }
    const extension = fileExtension(item.name);
    if (extension === 'pdf') {
      attachmentViewer.open({ kind: 'pdf', name: item.name, path: item.path });
      return;
    }
    if (viewerImageExtensions.has(extension)) {
      attachmentViewer.open({ kind: 'image', name: item.name, path: item.path });
      return;
    }
    opening = true;
    try {
      await commands.revealTaskLocalFile(item.path);
    } catch (e) {
      error = `无法在资源管理器中定位文件：${errorMessage(e)}`;
    } finally {
      opening = false;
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
    {#if isTauri}
      <button type="button" class="btn" disabled={disabled || busy || !ready} onclick={() => void readClipboard([], [], true)}>粘贴文件</button>
    {/if}
    <span>Ctrl+V 可粘贴截图或复制的文件</span>
  </div>
  {#if items.length}
    <div class="attachment-grid">
      {#each items as item (item.id)}
        {@const src = item.kind === 'image' ? previews[item.id] : thumbnails[item.id]}
        <div class="attachment-card">
          <button type="button" class="attachment-open" title={item.kind === 'file' ? item.path : item.name}
            aria-label={openLabel(item)} onclick={() => void open(item)}>
            <span class="thumbnail">
              {#if src}<img {src} alt="" />{:else}<FileText size={28} aria-hidden="true" />{/if}
            </span>
            <span class="attachment-name">{item.name}</span>
          </button>
          <button type="button" class="remove" aria-label={'移除 ' + item.name} disabled={disabled || busy}
            onclick={() => void update(items.filter((entry) => entry.id !== item.id))}>×</button>
        </div>
      {/each}
    </div>
  {/if}
  <div class="path-row">
    <input class="field-input" placeholder="粘贴本地文件完整路径" aria-label="本地文件完整路径" bind:value={path}
      disabled={disabled || busy || !ready} onkeydown={(event) => {
        if (event.key === 'Enter' && !event.isComposing) { event.preventDefault(); event.stopPropagation(); if (path.trim()) void addPath(); }
      }} />
    <button type="button" class="btn" disabled={disabled || busy || !ready || !path.trim()} onclick={addPath}>添加路径</button>
  </div>
  {#if error}<p class="error" role="alert">{error}</p>{/if}
</section>

<style>
  .attachments { display: grid; gap: 8px; padding: 10px; border: 1px solid var(--color-border); border-radius: var(--radius-md); font-size: 12px; }
  .attachment-head, .controls, .path-row { display: flex; align-items: center; gap: 8px; }
  .attachment-head { justify-content: space-between; }
  .attachment-head span, .controls span { opacity: .7; }
  .import { cursor: pointer; position: relative; overflow: hidden; padding: 5px 8px; border: 1px solid var(--color-border); border-radius: 6px; }
  .import input { position: absolute; inset: 0; opacity: 0; width: 100%; cursor: pointer; }
  .import:focus-within { outline: 2px solid currentColor; }
  .import:has(input:disabled) { opacity: .5; }
  .path-row input { flex: 1; min-width: 0; }
  .path-row button { white-space: nowrap; }
  .controls { flex-wrap: wrap; }
  .attachment-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(82px, 1fr)); gap: 8px; }
  .attachment-card { position: relative; min-width: 0; }
  .attachment-open { display: grid; gap: 4px; width: 100%; min-width: 0; text-align: left; }
  .thumbnail { display: grid; place-items: center; width: 100%; height: 64px; border-radius: 6px; background: var(--color-border); overflow: hidden; }
  .thumbnail img { width: 100%; height: 64px; object-fit: contain; }
  .attachment-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .remove { position: absolute; right: 3px; top: 3px; padding: 2px 6px; border-radius: 4px; background: var(--color-card); }
  .error { color: var(--color-danger, #b42318); overflow-wrap: anywhere; }
  p { margin: 0; }
</style>
