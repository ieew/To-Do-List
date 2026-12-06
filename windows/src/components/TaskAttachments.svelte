<script lang="ts">
  import { Download, ExternalLink, Eye, FileText, FolderOpen } from 'lucide-svelte';
  import { save } from '@tauri-apps/plugin-dialog';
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
  let notice = $state('');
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
  const imageExtensionByMime: Record<string, string> = {
    'image/png': 'png',
    'image/jpeg': 'jpg',
    'image/gif': 'gif',
    'image/webp': 'webp',
    'image/bmp': 'bmp',
    'image/avif': 'avif'
  };
  type AttachmentMenu = { x: number; y: number; item: LocalTaskAttachment };
  let menu = $state<AttachmentMenu | null>(null);
  const menuItem = $derived(menu?.item ?? null);
  const menuPosition = $derived.by(() => {
    if (!menu || typeof window === 'undefined') return { left: 0, top: 0 };
    const width = 210;
    const height = menu.item.kind === 'file' ? 176 : 132;
    return {
      left: Math.max(8, Math.min(menu.x, window.innerWidth - width - 8)),
      top: Math.max(8, Math.min(menu.y, window.innerHeight - height - 8))
    };
  });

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

  function openMenu(event: MouseEvent, item: LocalTaskAttachment): void {
    event.preventDefault();
    event.stopPropagation();
    menu = { x: event.clientX, y: event.clientY, item };
  }

  function closeMenu(): void {
    menu = null;
  }

  /** 另存为的默认文件名保持附件存入待办时的名称；无扩展名的粘贴图片按 MIME 补全。 */
  function saveName(item: LocalTaskAttachment): string {
    if (item.kind === 'file') return item.name;
    if (/\.[a-z0-9]{1,8}$/i.test(item.name)) return item.name;
    return `${item.name || '图片'}.${imageExtensionByMime[item.blob.type] ?? 'png'}`;
  }

  async function openWithDefault(item: LocalTaskAttachment): Promise<void> {
    if (item.kind !== 'file' || opening) return;
    opening = true;
    error = '';
    notice = '';
    try {
      await commands.openTaskLocalFile(item.path);
    } catch (e) {
      error = `无法用默认程序打开：${errorMessage(e)}`;
    } finally {
      opening = false;
    }
  }

  async function reveal(item: LocalTaskAttachment): Promise<void> {
    if (item.kind !== 'file' || opening) return;
    opening = true;
    error = '';
    notice = '';
    try {
      await commands.revealTaskLocalFile(item.path);
    } catch (e) {
      error = `无法打开文件所在位置：${errorMessage(e)}`;
    } finally {
      opening = false;
    }
  }

  async function saveAs(item: LocalTaskAttachment): Promise<void> {
    if (!isTauri) {
      error = '请在 Windows 桌面应用中另存。';
      return;
    }
    error = '';
    notice = '';
    try {
      const target = await save({ defaultPath: saveName(item), title: '另存附件' });
      if (!target) return;
      if (item.kind === 'image') {
        const bytes = Array.from(new Uint8Array(await item.blob.arrayBuffer()));
        await commands.saveTaskImageAs(bytes, target);
      } else {
        await commands.saveTaskLocalFileAs(item.path, target);
      }
      notice = `已另存为：${target}`;
    } catch (e) {
      error = `另存附件失败：${errorMessage(e)}`;
    }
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
    await openWithDefault(item);
  }
</script>

<svelte:window onpaste={paste} onclick={closeMenu} oncontextmenu={closeMenu}
  onkeydowncapture={(event) => {
    if (event.key === 'Escape' && menu) {
      closeMenu();
      event.preventDefault();
      event.stopPropagation();
    }
  }} />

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
            aria-label={openLabel(item)} onclick={() => void open(item)}
            oncontextmenu={(event) => openMenu(event, item)}>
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
  {#if notice}<p class="notice" role="status">{notice}</p>{/if}
  {#if error}<p class="error" role="alert">{error}</p>{/if}
</section>

{#if menuItem}
  {@const current = menuItem}
  <div class="attachment-menu" style="left:{menuPosition.left}px;top:{menuPosition.top}px"
    role="menu" tabindex="-1" onclick={(event) => event.stopPropagation()}
    onkeydown={(event) => event.stopPropagation()}
    oncontextmenu={(event) => { event.preventDefault(); event.stopPropagation(); }}>
    <div class="attachment-menu-title" title={current.name}>{current.name}</div>
    {#if isViewable(current)}
      <button class="attachment-menu-item" role="menuitem" type="button"
        onclick={() => { const target = current; closeMenu(); void open(target); }}>
        <Eye size={14} /> 用查看器打开
      </button>
    {:else}
      <button class="attachment-menu-item" role="menuitem" type="button"
        onclick={() => { const target = current; closeMenu(); void openWithDefault(target); }}>
        <ExternalLink size={14} /> 用默认程序打开
      </button>
    {/if}
    <button class="attachment-menu-item" role="menuitem" type="button"
      onclick={() => { const target = current; closeMenu(); void saveAs(target); }}>
      <Download size={14} /> 另存为…
    </button>
    {#if current.kind === 'file'}
      <div class="attachment-menu-divider"></div>
      <button class="attachment-menu-item" role="menuitem" type="button"
        onclick={() => { const target = current; closeMenu(); void reveal(target); }}>
        <FolderOpen size={14} /> 打开文件所在位置
      </button>
    {/if}
  </div>
{/if}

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
  .notice { color: var(--color-success); overflow-wrap: anywhere; }
  .attachment-menu { position: fixed; z-index: var(--z-popover); width: 210px; padding: 5px; border: 1px solid var(--color-border); border-radius: var(--radius-sm); background: var(--color-card); box-shadow: var(--shadow-lg); animation: attachment-menu-in var(--duration-fast) var(--ease-out); }
  .attachment-menu-title { padding: 6px 8px; color: var(--color-text-3); font-size: 10.5px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .attachment-menu-item { display: flex; align-items: center; gap: var(--space-2); width: 100%; padding: 7px 8px; border: none; border-radius: 6px; background: transparent; color: var(--color-text-2); font-size: var(--text-base); text-align: left; }
  .attachment-menu-item:hover { background: var(--color-border-2); color: var(--color-text); }
  .attachment-menu-divider { height: 1px; margin: 4px 6px; background: var(--color-border-2); }
  @keyframes attachment-menu-in { from { opacity: 0; transform: translateY(-4px) scale(0.98); } to { opacity: 1; transform: translateY(0) scale(1); } }
  p { margin: 0; }
</style>
