<script lang="ts">
  import { onDestroy, tick, untrack } from 'svelte';
  import { convertFileSrc } from '@tauri-apps/api/core';
  import { FileText, FolderOpen, Image as ImageIcon, Maximize2, Minus, Plus, X } from 'lucide-svelte';
  import type { PDFDocumentProxy } from 'pdfjs-dist';
  import { attachmentViewer, type AttachmentViewerItem } from '../lib/attachment-viewer.svelte';
  import { commands } from '../lib/ipc-bindings.generated';
  import { errorMessage } from '../lib/ipc';

  const MIN_SCALE = 0.02;
  const MAX_SCALE = 16;
  const ZOOM_STEP = 1.25;
  const PAN_STEP = 72;
  const PDF_MAX_PAGES = 200;
  const PDF_RENDER_DELAY_MS = 120;

  type ImageItem = Extract<AttachmentViewerItem, { kind: 'image' }>;
  type PdfItem = Extract<AttachmentViewerItem, { kind: 'pdf' }>;

  let item = $derived(attachmentViewer.item);
  let viewer = $state<HTMLElement>();
  let stage = $state<HTMLElement>();
  let image = $state<HTMLImageElement>();

  let imageSrc = $state('');
  let imageLoading = $state(false);
  let imageReady = $state(false);
  let naturalWidth = $state(0);
  let naturalHeight = $state(0);
  let fitScale = $state(1);
  let scale = $state(1);
  let offsetX = $state(0);
  let offsetY = $state(0);
  let dragging = $state(false);
  let pointerMoved = false;
  let fitted = true;
  let drag = { x: 0, y: 0, offsetX: 0, offsetY: 0 };

  let pdfDoc: PDFDocumentProxy | null = null;
  let pdfWorker: Worker | null = null;
  let pdfContainer = $state<HTMLElement>();
  let pdfLoading = $state(false);
  let pdfPageCount = $state(0);
  let pdfZoom = $state(1);
  let pdfGeneration = 0;
  let pdfRenderVersion = 0;
  let pdfRenderTimer: ReturnType<typeof setTimeout> | undefined;

  let error = $state('');

  let previousFocus: HTMLElement | null = null;
  let wasOpen = false;

  const imageTransform = $derived(
    `translate(-50%, -50%) translate(${offsetX}px, ${offsetY}px) scale(${scale})`
  );

  function resetViewer(): void {
    imageSrc = '';
    imageReady = false;
    imageLoading = false;
    naturalWidth = 0;
    naturalHeight = 0;
    fitScale = 1;
    scale = 1;
    offsetX = 0;
    offsetY = 0;
    fitted = true;
    dragging = false;
    pointerMoved = false;
    error = '';
    pdfGeneration++;
    if (pdfRenderTimer !== undefined) {
      clearTimeout(pdfRenderTimer);
      pdfRenderTimer = undefined;
    }
    if (pdfDoc) {
      void pdfDoc.destroy().catch(() => {});
      pdfDoc = null;
    }
    if (pdfWorker) {
      pdfWorker.terminate();
      pdfWorker = null;
    }
    pdfContainer?.replaceChildren();
    pdfLoading = false;
    pdfPageCount = 0;
    pdfZoom = 1;
  }

  $effect(() => {
    const current = attachmentViewer.item;
    untrack(() => resetViewer());
    if (current) {
      if (!wasOpen) {
        previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
        wasOpen = true;
      }
      void tick().then(() => {
        if (attachmentViewer.item === current) viewer?.focus();
      });
      if (current.kind === 'image') void showImage(current);
      else void showPdf(current);
    } else if (wasOpen) {
      wasOpen = false;
      const target = previousFocus;
      previousFocus = null;
      void tick().then(() => target?.focus());
    }
  });

  $effect(() => {
    const host = stage;
    if (!host) return;
    const observer = new ResizeObserver(() => {
      if (attachmentViewer.item?.kind === 'image' && fitted) fitImage();
    });
    observer.observe(host);
    return () => observer.disconnect();
  });

  onDestroy(() => {
    pdfGeneration++;
    if (pdfRenderTimer !== undefined) clearTimeout(pdfRenderTimer);
    if (pdfDoc) void pdfDoc.destroy().catch(() => {});
    pdfWorker?.terminate();
  });

  async function showImage(current: ImageItem): Promise<void> {
    if (current.src) {
      imageSrc = current.src;
      return;
    }
    if (!current.path) {
      error = '图片地址无效。';
      return;
    }
    imageLoading = true;
    try {
      const actual = await commands.prepareTaskLocalFile(current.path);
      if (attachmentViewer.item !== current) return;
      imageSrc = convertFileSrc(actual);
    } catch (e) {
      if (attachmentViewer.item === current) error = `无法打开图片：${errorMessage(e)}`;
    } finally {
      if (attachmentViewer.item === current) imageLoading = false;
    }
  }

  async function showPdf(current: PdfItem): Promise<void> {
    pdfLoading = true;
    const generation = ++pdfGeneration;
    try {
      const actual = await commands.prepareTaskLocalFile(current.path);
      if (generation !== pdfGeneration) return;
      const url = convertFileSrc(actual);
      const [pdfjs, workerModule] = await Promise.all([
        import('pdfjs-dist'),
        import('pdfjs-dist/build/pdf.worker.min.mjs?worker&inline')
      ]);
      if (generation !== pdfGeneration) return;
      const worker = new workerModule.default();
      if (generation !== pdfGeneration) {
        worker.terminate();
        return;
      }
      pdfWorker?.terminate();
      pdfWorker = worker;
      pdfjs.GlobalWorkerOptions.workerPort = worker;
      const task = pdfjs.getDocument({ url, isEvalSupported: false });
      const pdf = await task.promise;
      if (generation !== pdfGeneration) {
        void pdf.destroy().catch(() => {});
        return;
      }
      pdfDoc = pdf;
      pdfPageCount = pdf.numPages;
      await renderPdf(generation);
    } catch (e) {
      if (generation === pdfGeneration) error = `无法打开 PDF：${errorMessage(e)}`;
    } finally {
      if (generation === pdfGeneration) pdfLoading = false;
    }
  }

  async function renderPdf(generation: number): Promise<void> {
    const pdf = pdfDoc;
    const host = pdfContainer;
    if (!pdf || !host || generation !== pdfGeneration) return;
    const version = ++pdfRenderVersion;
    const scrollTop = host.scrollTop;
    host.replaceChildren();
    const available = Math.max(240, host.clientWidth - 48);
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const count = Math.min(pdf.numPages, PDF_MAX_PAGES);
    for (let index = 1; index <= count; index++) {
      if (generation !== pdfGeneration || version !== pdfRenderVersion) return;
      const page = await pdf.getPage(index);
      if (generation !== pdfGeneration || version !== pdfRenderVersion) {
        page.cleanup();
        return;
      }
      const base = page.getViewport({ scale: 1 });
      const viewport = page.getViewport({ scale: (available / base.width) * pdfZoom });
      const canvas = window.document.createElement('canvas');
      canvas.className = 'pdf-page';
      canvas.width = Math.max(1, Math.floor(viewport.width * dpr));
      canvas.height = Math.max(1, Math.floor(viewport.height * dpr));
      canvas.style.width = `${Math.floor(viewport.width)}px`;
      canvas.style.height = `${Math.floor(viewport.height)}px`;
      canvas.setAttribute('aria-label', `第 ${index} 页`);
      host.append(canvas);
      const context = canvas.getContext('2d', { alpha: false });
      if (context) {
        context.fillStyle = '#ffffff';
        context.fillRect(0, 0, canvas.width, canvas.height);
        await page.render({
          canvasContext: context,
          viewport,
          transform: dpr === 1 ? undefined : [dpr, 0, 0, dpr, 0, 0]
        }).promise;
      }
      page.cleanup();
      // 第一页绘制完成后撤掉遮罩；剩余页面继续在后台渲染。
      if (index === 1) pdfLoading = false;
      // 每页渲染后让出主线程，长文档也不会卡住关闭按钮。
      await new Promise<void>((resolve) => requestAnimationFrame(() => resolve()));
    }
    host.scrollTop = scrollTop;
    if (generation === pdfGeneration && version === pdfRenderVersion && pdf.numPages > PDF_MAX_PAGES) {
      const note = window.document.createElement('p');
      note.className = 'pdf-more';
      note.textContent = `仅显示前 ${PDF_MAX_PAGES} 页，共 ${pdf.numPages} 页。`;
      host.append(note);
    }
  }

  function schedulePdfRender(): void {
    if (pdfRenderTimer !== undefined) clearTimeout(pdfRenderTimer);
    const generation = pdfGeneration;
    pdfRenderTimer = setTimeout(() => {
      pdfRenderTimer = undefined;
      void renderPdf(generation);
    }, PDF_RENDER_DELAY_MS);
  }

  function fitImage(): void {
    const host = stage;
    if (!host || !naturalWidth || !naturalHeight) return;
    const availableWidth = Math.max(1, host.clientWidth - 48);
    const availableHeight = Math.max(1, host.clientHeight - 48);
    fitScale = Math.max(
      MIN_SCALE,
      Math.min(availableWidth / naturalWidth, availableHeight / naturalHeight, 1)
    );
    scale = fitScale;
    offsetX = 0;
    offsetY = 0;
    fitted = true;
  }

  function zoomTo(next: number, anchorX: number, anchorY: number): void {
    const minimum = Math.max(MIN_SCALE, fitScale * 0.1);
    const clamped = Math.min(MAX_SCALE, Math.max(minimum, next));
    if (Math.abs(clamped - scale) < 0.0001) return;
    // 缩放锚点保持在光标下方；anchor 为相对视口中心的坐标。
    const imageX = (anchorX - offsetX) / scale;
    const imageY = (anchorY - offsetY) / scale;
    scale = clamped;
    offsetX = anchorX - imageX * clamped;
    offsetY = anchorY - imageY * clamped;
    fitted = false;
  }

  function zoomImage(factor: number): void {
    if (item?.kind !== 'image') return;
    // 工具栏缩放以图片中心为锚点，滚轮缩放以光标为锚点。
    zoomTo(scale * factor, offsetX, offsetY);
  }

  function resetImage(): void {
    if (item?.kind === 'image') fitImage();
  }

  function actualSize(): void {
    if (item?.kind !== 'image') return;
    scale = 1;
    offsetX = 0;
    offsetY = 0;
    fitted = false;
  }

  function zoomPdf(factor: number): void {
    if (item?.kind !== 'pdf') return;
    pdfZoom = Math.min(4, Math.max(0.25, pdfZoom * factor));
    schedulePdfRender();
  }

  function resetPdf(): void {
    if (item?.kind !== 'pdf') return;
    pdfZoom = 1;
    schedulePdfRender();
  }

  function onImageLoad(): void {
    naturalWidth = image?.naturalWidth ?? 0;
    naturalHeight = image?.naturalHeight ?? 0;
    imageLoading = false;
    imageReady = true;
    fitImage();
  }

  function onImageError(): void {
    imageLoading = false;
    error = '无法显示这张图片：文件可能已损坏或格式不受支持。';
  }

  function onWheel(event: WheelEvent): void {
    if (item?.kind !== 'image' || !naturalWidth) return;
    event.preventDefault();
    const host = stage;
    if (!host) return;
    const rect = host.getBoundingClientRect();
    const delta = event.deltaY * (event.deltaMode === 1 ? 16 : 1);
    const factor = Math.min(2, Math.max(0.5, Math.exp(-delta * 0.0015)));
    zoomTo(
      scale * factor,
      event.clientX - rect.left - rect.width / 2,
      event.clientY - rect.top - rect.height / 2
    );
  }

  function onPointerDown(event: PointerEvent): void {
    if (item?.kind !== 'image' || event.button !== 0) return;
    dragging = true;
    pointerMoved = false;
    drag = { x: event.clientX, y: event.clientY, offsetX, offsetY };
    (event.currentTarget as HTMLElement).setPointerCapture(event.pointerId);
  }

  function onPointerMove(event: PointerEvent): void {
    if (!dragging) return;
    const dx = event.clientX - drag.x;
    const dy = event.clientY - drag.y;
    if (Math.hypot(dx, dy) > 3) pointerMoved = true;
    offsetX = drag.offsetX + dx;
    offsetY = drag.offsetY + dy;
  }

  function onPointerUp(event: PointerEvent): void {
    dragging = false;
    const target = event.currentTarget as HTMLElement;
    if (target.hasPointerCapture(event.pointerId)) target.releasePointerCapture(event.pointerId);
  }

  function onDoubleClick(event: MouseEvent): void {
    if (item?.kind !== 'image' || !naturalWidth) return;
    const host = stage;
    if (!host) return;
    const rect = host.getBoundingClientRect();
    const x = event.clientX - rect.left - rect.width / 2;
    const y = event.clientY - rect.top - rect.height / 2;
    // 双击在「适应窗口」与原始大小之间切换，并以点击位置为缩放中心。
    if (Math.abs(scale - fitScale) < 0.01 && fitScale < 1) zoomTo(1, x, y);
    else fitImage();
  }

  function closeOnBackdrop(event: MouseEvent): void {
    // 键盘（Enter/Space）触发的合成 click 不关闭窗口。
    if (event.detail === 0) return;
    if (event.target !== event.currentTarget) return;
    if (pointerMoved) {
      pointerMoved = false;
      return;
    }
    attachmentViewer.close();
  }

  function onKeydown(event: KeyboardEvent): void {
    if (!item) return;
    if (event.key === 'Escape') {
      event.preventDefault();
      event.stopPropagation();
      attachmentViewer.close();
      return;
    }
    const target = event.target;
    if (target instanceof HTMLElement && target.closest('input, textarea, [contenteditable="true"]')) {
      return;
    }
    if (event.ctrlKey || event.metaKey || event.altKey) return;
    if (item.kind === 'pdf') {
      if (event.key === '+' || event.key === '=') {
        event.preventDefault();
        zoomPdf(ZOOM_STEP);
      } else if (event.key === '-' || event.key === '_') {
        event.preventDefault();
        zoomPdf(1 / ZOOM_STEP);
      } else if (event.key === '0') {
        event.preventDefault();
        resetPdf();
      }
      return;
    }
    switch (event.key) {
      case '+':
      case '=':
        event.preventDefault();
        zoomImage(ZOOM_STEP);
        break;
      case '-':
      case '_':
        event.preventDefault();
        zoomImage(1 / ZOOM_STEP);
        break;
      case '0':
        event.preventDefault();
        resetImage();
        break;
      case '1':
        event.preventDefault();
        actualSize();
        break;
      case 'ArrowLeft':
        event.preventDefault();
        offsetX += PAN_STEP;
        fitted = false;
        break;
      case 'ArrowRight':
        event.preventDefault();
        offsetX -= PAN_STEP;
        fitted = false;
        break;
      case 'ArrowUp':
        event.preventDefault();
        offsetY += PAN_STEP;
        fitted = false;
        break;
      case 'ArrowDown':
        event.preventDefault();
        offsetY -= PAN_STEP;
        fitted = false;
        break;
    }
  }

  async function revealItem(): Promise<void> {
    if (!item) return;
    const path = item.path;
    if (!path) return;
    try {
      await commands.revealTaskLocalFile(path);
    } catch (e) {
      error = `无法在资源管理器中定位文件：${errorMessage(e)}`;
    }
  }

  function close(): void {
    attachmentViewer.close();
  }
</script>

<svelte:window onkeydowncapture={onKeydown} />

{#if item}
  <div
    class="viewer"
    role="dialog"
    aria-modal="true"
    aria-label={`附件查看器：${item.name}`}
    bind:this={viewer}
    tabindex="-1"
  >
    <header class="viewer-bar">
      <div class="viewer-title">
        {#if item.kind === 'pdf'}
          <FileText size={16} aria-hidden="true" />
        {:else}
          <ImageIcon size={16} aria-hidden="true" />
        {/if}
        <span class="viewer-name" title={item.name}>{item.name}</span>
        <span class="viewer-meta">
          {#if item.kind === 'pdf'}
            PDF{#if pdfPageCount} · {pdfPageCount} 页{/if}
          {:else if naturalWidth}
            {naturalWidth} × {naturalHeight}
          {/if}
        </span>
      </div>
      <div class="viewer-actions">
        {#if item.kind === 'image'}
          <button class="viewer-button" type="button" title="缩小 (-)" aria-label="缩小"
            onclick={() => zoomImage(1 / ZOOM_STEP)}><Minus size={16} /></button>
          <span class="viewer-percent">{Math.round(scale * 100)}%</span>
          <button class="viewer-button" type="button" title="放大 (+)" aria-label="放大"
            onclick={() => zoomImage(ZOOM_STEP)}><Plus size={16} /></button>
          <button class="viewer-button" type="button" title="适应窗口 (0)" aria-label="适应窗口"
            onclick={resetImage}><Maximize2 size={15} /></button>
          <button class="viewer-button viewer-text-button" type="button" title="原始大小 (1)"
            aria-label="原始大小" onclick={actualSize}>1:1</button>
        {:else}
          <button class="viewer-button" type="button" title="缩小 (-)" aria-label="缩小 PDF"
            onclick={() => zoomPdf(1 / ZOOM_STEP)}><Minus size={16} /></button>
          <span class="viewer-percent">{Math.round(pdfZoom * 100)}%</span>
          <button class="viewer-button" type="button" title="放大 (+)" aria-label="放大 PDF"
            onclick={() => zoomPdf(ZOOM_STEP)}><Plus size={16} /></button>
          <button class="viewer-button" type="button" title="适应宽度 (0)" aria-label="适应宽度"
            onclick={resetPdf}><Maximize2 size={15} /></button>
        {/if}
        <button class="viewer-button viewer-close" type="button" title="关闭 (Esc)"
          aria-label="关闭查看器" onclick={close}><X size={18} /></button>
      </div>
    </header>

    <div class="viewer-stage" bind:this={stage}>
      {#if item.kind === 'image'}
        <!-- 画布级交互：滚轮/拖拽/双击的键盘等价操作在 window capture 中统一处理。 -->
        <button
          type="button"
          class="image-viewport"
          class:is-dragging={dragging}
          aria-label="图片预览：滚轮缩放，拖拽平移"
          onwheel={onWheel}
          onpointerdown={onPointerDown}
          onpointermove={onPointerMove}
          onpointerup={onPointerUp}
          onpointercancel={onPointerUp}
          ondblclick={onDoubleClick}
          onclick={closeOnBackdrop}
        >
          {#if imageSrc}
            <img
              bind:this={image}
              src={imageSrc}
              alt={item.name}
              class:is-ready={imageReady}
              draggable="false"
              style:transform={imageTransform}
              onload={onImageLoad}
              onerror={onImageError}
            />
          {/if}
        </button>
      {:else}
        <div class="pdf-viewport" bind:this={pdfContainer}></div>
      {/if}

      {#if imageLoading || pdfLoading}
        <div class="viewer-status" role="status">
          {item.kind === 'pdf' ? '正在渲染 PDF…' : '正在加载图片…'}
        </div>
      {/if}

      {#if error}
        <div class="viewer-error" role="alert">
          <p>{error}</p>
          {#if item.kind === 'pdf' || item.path}
            <button class="viewer-text-button" type="button" onclick={() => void revealItem()}>
              <FolderOpen size={14} /> 在资源管理器中定位
            </button>
          {/if}
        </div>
      {/if}
    </div>

    <footer class="viewer-foot">
      {#if item.kind === 'pdf'}
        滚轮滚动 · 工具栏缩放 · Esc 关闭
      {:else}
        滚轮缩放 · 拖拽移动 · 双击放大 · Esc 关闭
      {/if}
    </footer>
  </div>
{/if}

<style>
  .viewer {
    position: fixed;
    inset: 0;
    z-index: var(--z-viewer);
    display: flex;
    flex-direction: column;
    background: var(--color-viewer-bg);
    color: var(--color-viewer-fg);
    outline: none;
    animation: viewer-in var(--duration-fast) var(--ease-out);
  }

  @keyframes viewer-in {
    from { opacity: 0; }
    to { opacity: 1; }
  }

  .viewer-bar {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: var(--space-3);
    min-height: 44px;
    padding: 0 var(--space-3);
    border-bottom: 1px solid var(--color-viewer-border);
    background: var(--color-viewer-bar);
  }

  .viewer-title {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    min-width: 0;
    color: var(--color-viewer-fg-2);
  }

  .viewer-name {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--color-viewer-fg);
    font-size: var(--text-md);
    font-weight: var(--weight-medium);
  }

  .viewer-meta {
    flex-shrink: 0;
    font-size: var(--text-sm);
    color: var(--color-viewer-fg-3);
  }

  .viewer-actions {
    display: flex;
    align-items: center;
    gap: 2px;
    flex-shrink: 0;
  }

  .viewer-button {
    display: grid;
    place-items: center;
    width: 30px;
    height: 30px;
    border-radius: var(--radius-sm);
    color: var(--color-viewer-fg-2);
    background: transparent;
  }

  .viewer-button:hover {
    color: var(--color-viewer-fg);
    background: var(--color-viewer-control-hover);
  }

  .viewer-text-button {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    width: auto;
    padding: 0 10px;
    font-size: var(--text-sm);
  }

  .viewer-percent {
    min-width: 46px;
    text-align: center;
    font-size: var(--text-sm);
    font-variant-numeric: tabular-nums;
    color: var(--color-viewer-fg-2);
  }

  .viewer-close:hover {
    background: var(--wc-close-hover-bg);
    color: var(--wc-close-hover-fg);
  }

  .viewer-stage {
    position: relative;
    flex: 1;
    min-height: 0;
    overflow: hidden;
  }

  .image-viewport {
    position: absolute;
    inset: 0;
    padding: 0;
    border: 0;
    background: transparent;
    overflow: hidden;
    cursor: grab;
    touch-action: none;
    text-align: initial;
  }

  .image-viewport.is-dragging {
    cursor: grabbing;
  }

  .image-viewport :global(img) {
    position: absolute;
    left: 50%;
    top: 50%;
    max-width: none;
    max-height: none;
    opacity: 0;
    transform-origin: center center;
    user-select: none;
    -webkit-user-drag: none;
    will-change: transform;
  }

  .image-viewport :global(img.is-ready) {
    opacity: 1;
  }

  .pdf-viewport {
    position: absolute;
    inset: 0;
    overflow: auto;
    padding: var(--space-4);
    background: var(--color-viewer-stage);
  }

  .pdf-viewport :global(.pdf-page) {
    display: block;
    margin: 0 auto var(--space-3);
    border-radius: 2px;
    background: #ffffff;
    box-shadow: var(--shadow-lg);
  }

  .pdf-viewport :global(.pdf-more) {
    margin: 0 auto;
    padding: var(--space-2);
    color: var(--color-viewer-fg-3);
    font-size: var(--text-sm);
    text-align: center;
  }

  .viewer-status {
    position: absolute;
    left: 50%;
    top: 50%;
    transform: translate(-50%, -50%);
    padding: 8px 16px;
    border-radius: var(--radius-full);
    background: var(--color-viewer-status);
    color: var(--color-viewer-fg-2);
    font-size: var(--text-sm);
    pointer-events: none;
  }

  .viewer-error {
    position: absolute;
    left: 50%;
    top: 50%;
    transform: translate(-50%, -50%);
    display: grid;
    justify-items: center;
    gap: var(--space-3);
    max-width: min(520px, calc(100% - 48px));
    padding: var(--space-4) var(--space-5);
    border: 1px solid var(--color-viewer-border);
    border-radius: var(--radius-md);
    background: var(--color-viewer-bar);
    color: var(--color-viewer-fg-2);
    font-size: var(--text-base);
    text-align: center;
  }

  .viewer-error p {
    margin: 0;
    overflow-wrap: anywhere;
  }

  .viewer-error .viewer-text-button {
    color: var(--color-primary);
    background: var(--color-viewer-control);
  }

  .viewer-foot {
    padding: 6px var(--space-3);
    border-top: 1px solid var(--color-viewer-border);
    color: var(--color-viewer-fg-3);
    font-size: var(--text-xs);
    text-align: center;
    user-select: none;
  }
</style>
