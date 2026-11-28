<script lang="ts">
  import { tick } from 'svelte';
  import { Calendar, ChevronLeft, ChevronRight, Clock } from 'lucide-svelte';
  import { cellLabel, type CellLabel } from '../lib/lunar';

  interface PickerValue {
    y: number;
    mo: number;
    d: number;
    h: number;
    mi: number;
  }

  let {
    value = null,
    onchange,
    small = false,
    placeholder = '设置时间',
    allowClear = true,
  }: {
    value?: string | null;
    onchange: (iso: string | null) => void;
    small?: boolean;
    placeholder?: string;
    allowClear?: boolean;
  } = $props();

  const WEEKDAYS = ['日', '一', '二', '三', '四', '五', '六'];

  function pad(n: number): string {
    return String(n).padStart(2, '0');
  }

  function clamp(n: number, min: number, max: number): number {
    return Math.min(max, Math.max(min, n));
  }

  function toParts(iso: string | null): PickerValue | null {
    if (!iso) return null;
    const date = new Date(iso);
    if (Number.isNaN(date.getTime())) return null;
    return {
      y: date.getFullYear(),
      mo: date.getMonth() + 1,
      d: date.getDate(),
      h: date.getHours(),
      mi: date.getMinutes(),
    };
  }

  const today = toParts(new Date().toISOString())!;

  let open = $state(false);
  let panelTop = $state(0);
  let panelLeft = $state(0);
  let triggerEl = $state<HTMLButtonElement | null>(null);
  let panelEl = $state<HTMLDivElement | null>(null);

  let viewYear = $state(today.y);
  let viewMonth = $state(today.mo);
  let draft = $state<PickerValue | null>(null);
  let timeEditing = $state(false);
  let hourText = $state('09');
  let minuteText = $state('00');

  const display = $derived.by(() => {
    const parts = toParts(value);
    if (!parts) return null;
    const weekday = WEEKDAYS[new Date(parts.y, parts.mo - 1, parts.d).getDay()];
    const label = cellLabel(parts.y, parts.mo, parts.d);
    return {
      full: `${parts.mo}月${parts.d}日 周${weekday} ${pad(parts.h)}:${pad(parts.mi)}`,
      compact: `${parts.mo}月${parts.d}日 ${pad(parts.h)}:${pad(parts.mi)}`,
      sub: label?.text ?? '',
      tone: label?.tone ?? 'day',
    };
  });

  const cells = $derived.by(() => {
    const first = new Date(viewYear, viewMonth - 1, 1);
    const start = new Date(viewYear, viewMonth - 1, 1 - first.getDay());
    const list: {
      key: string;
      y: number;
      mo: number;
      d: number;
      outside: boolean;
      label: CellLabel | null;
    }[] = [];
    for (let i = 0; i < 42; i++) {
      const date = new Date(start.getFullYear(), start.getMonth(), start.getDate() + i);
      const y = date.getFullYear();
      const mo = date.getMonth() + 1;
      const d = date.getDate();
      list.push({
        key: `${y}-${mo}-${d}`,
        y,
        mo,
        d,
        outside: y !== viewYear || mo !== viewMonth,
        label: cellLabel(y, mo, d),
      });
    }
    return list;
  });

  function positionPanel(): void {
    const rect = triggerEl?.getBoundingClientRect();
    if (!rect) return;
    const margin = 8;
    const gap = 6;
    const width = panelEl?.offsetWidth ?? 300;
    // offsetHeight 已经受 CSS 的 max-height 约束，超长时面板内部滚动
    const height = panelEl?.offsetHeight ?? 432;

    const belowTop = rect.bottom + gap;
    const belowSpace = window.innerHeight - margin - belowTop;
    const aboveSpace = rect.top - gap - margin;

    let top: number;
    if (height <= belowSpace) {
      top = belowTop;
    } else if (height <= aboveSpace) {
      top = rect.top - gap - height;
    } else {
      // 上下都放不下（窗口偏矮）：取空间更大的一侧贴边，面板内部滚动
      top =
        aboveSpace >= belowSpace
          ? margin
          : Math.max(margin, window.innerHeight - margin - height);
    }

    let left = rect.left;
    if (left + width > window.innerWidth - margin) {
      left = Math.max(margin, window.innerWidth - width - margin);
    }
    panelTop = top;
    panelLeft = left;
  }

  async function toggle(): Promise<void> {
    if (open) {
      open = false;
      return;
    }
    const parts = toParts(value) ?? { ...today, h: 9, mi: 0 };
    viewYear = parts.y;
    viewMonth = parts.mo;
    draft = { ...parts };
    hourText = pad(parts.h);
    minuteText = pad(parts.mi);
    timeEditing = false;
    open = true;
    // 面板渲染后才能拿到真实尺寸，再决定向上还是向下展开
    await tick();
    positionPanel();
  }

  function shiftMonth(delta: number): void {
    const date = new Date(viewYear, viewMonth - 1 + delta, 1);
    viewYear = date.getFullYear();
    viewMonth = date.getMonth() + 1;
  }

  function jumpToday(): void {
    viewYear = today.y;
    viewMonth = today.mo;
    if (draft) draft = { ...draft, y: today.y, mo: today.mo, d: today.d };
  }

  function pick(y: number, mo: number, d: number): void {
    if (!draft) return;
    draft = { ...draft, y, mo, d };
    if (y !== viewYear || mo !== viewMonth) {
      viewYear = y;
      viewMonth = mo;
    }
  }

  function isSelected(y: number, mo: number, d: number): boolean {
    return !!draft && draft.y === y && draft.mo === mo && draft.d === d;
  }

  function isToday(y: number, mo: number, d: number): boolean {
    return today.y === y && today.mo === mo && today.d === d;
  }

  function setNow(): void {
    const now = new Date();
    hourText = pad(now.getHours());
    minuteText = pad(now.getMinutes());
    viewYear = now.getFullYear();
    viewMonth = now.getMonth() + 1;
    draft = {
      y: now.getFullYear(),
      mo: now.getMonth() + 1,
      d: now.getDate(),
      h: now.getHours(),
      mi: now.getMinutes(),
    };
  }

  function confirm(): void {
    if (!draft) return;
    const h = clamp(Number(hourText) || 0, 0, 23);
    const mi = clamp(Number(minuteText) || 0, 0, 59);
    const date = new Date(draft.y, draft.mo - 1, draft.d, h, mi, 0, 0);
    onchange(date.toISOString());
    open = false;
  }

  function clear(): void {
    onchange(null);
    open = false;
  }

  function digitsOf(event: Event): string {
    const input = event.currentTarget as HTMLInputElement;
    const digits = input.value.replace(/\D/g, '').slice(0, 2);
    if (digits !== input.value) input.value = digits;
    return digits;
  }

  $effect(() => {
    if (!open) return;
    const onPointerDown = (event: MouseEvent) => {
      const target = event.target as Node | null;
      if (target && (panelEl?.contains(target) || triggerEl?.contains(target))) return;
      open = false;
    };
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') open = false;
    };
    document.addEventListener('mousedown', onPointerDown, true);
    document.addEventListener('keydown', onKey, true);
    return () => {
      document.removeEventListener('mousedown', onPointerDown, true);
      document.removeEventListener('keydown', onKey, true);
    };
  });

  $effect(() => {
    if (!open) return;
    const onResize = () => positionPanel();
    window.addEventListener('resize', onResize);
    return () => window.removeEventListener('resize', onResize);
  });
</script>

<div class="picker">
  <button
    type="button"
    class="trigger"
    class:is-small={small}
    class:is-open={open}
    class:is-empty={!display}
    bind:this={triggerEl}
    onclick={toggle}
    aria-haspopup="dialog"
    aria-expanded={open}
    title={display?.full ?? placeholder}
  >
    <Calendar size={small ? 12 : 13} class="trigger-icon" />
    {#if display}
      <span class="trigger-main">{small ? display.compact : display.full}</span>
      {#if !small && display.sub}
        <span class="trigger-sub tone-{display.tone}">{display.sub}</span>
      {/if}
    {:else}
      <span class="trigger-main is-placeholder">{placeholder}</span>
    {/if}
  </button>

  {#if open}
    <div
      class="panel"
      class:is-small={small}
      bind:this={panelEl}
      style="top:{panelTop}px;left:{panelLeft}px"
      role="dialog"
      aria-label="选择日期与时间"
    >
      <div class="panel-head">
        <button type="button" class="nav" onclick={() => shiftMonth(-1)} aria-label="上个月">
          <ChevronLeft size="14" />
        </button>
        <span class="panel-title">{viewYear}年{viewMonth}月</span>
        <button type="button" class="nav" onclick={() => shiftMonth(1)} aria-label="下个月">
          <ChevronRight size="14" />
        </button>
        <button type="button" class="today-btn" onclick={jumpToday}>今天</button>
      </div>

      <div class="weekdays">
        {#each WEEKDAYS as name (name)}
          <span>{name}</span>
        {/each}
      </div>

      <div class="grid">
        {#each cells as cell (cell.key)}
          <button
            type="button"
            class="cell"
            class:is-outside={cell.outside}
            class:is-selected={isSelected(cell.y, cell.mo, cell.d)}
            class:is-today={isToday(cell.y, cell.mo, cell.d)}
            onclick={() => pick(cell.y, cell.mo, cell.d)}
            aria-label="{cell.y}年{cell.mo}月{cell.d}日 {cell.label?.text ?? ''}"
            aria-pressed={isSelected(cell.y, cell.mo, cell.d)}
          >
            <span class="cell-day">{cell.d}</span>
            <span class="cell-sub tone-{cell.label?.tone ?? 'day'}">{cell.label?.text ?? ''}</span>
          </button>
        {/each}
      </div>

      <div class="time-row">
        <button
          type="button"
          class="time-toggle"
          class:is-open={timeEditing}
          onclick={() => (timeEditing = !timeEditing)}
          aria-expanded={timeEditing}
        >
          <Clock size="13" />
          <span class="time-label">时间</span>
          <span class="time-value">{pad(clamp(Number(hourText) || 0, 0, 23))}:{pad(clamp(Number(minuteText) || 0, 0, 59))}</span>
          <ChevronRight size="13" class="time-chevron" />
        </button>
        {#if timeEditing}
          <div class="time-fields">
            <input
              class="time-input"
              type="text"
              inputmode="numeric"
              maxlength="2"
              value={hourText}
              oninput={(event) => (hourText = digitsOf(event))}
              aria-label="小时"
            />
            <span class="time-colon">:</span>
            <input
              class="time-input"
              type="text"
              inputmode="numeric"
              maxlength="2"
              value={minuteText}
              oninput={(event) => (minuteText = digitsOf(event))}
              aria-label="分钟"
            />
            <button type="button" class="now-btn" onclick={setNow}>现在</button>
          </div>
        {/if}
      </div>

      <div class="panel-footer">
        {#if allowClear && value}
          <button type="button" class="clear-btn" onclick={clear}>清除</button>
        {/if}
        <span class="footer-spacer"></span>
        <button type="button" class="cancel-btn" onclick={() => (open = false)}>取消</button>
        <button type="button" class="confirm-btn" onclick={confirm}>确定</button>
      </div>
    </div>
  {/if}
</div>

<style>
  .picker {
    position: relative;
    width: 100%;
    min-width: 0;
  }

  .trigger {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    width: 100%;
    min-width: 0;
    padding: 6px 9px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-card);
    color: var(--color-text);
    font-size: var(--text-base);
    font-family: inherit;
    text-align: left;
    cursor: pointer;
    transition:
      border-color var(--duration-fast) var(--ease-standard),
      box-shadow var(--duration-fast) var(--ease-standard);
  }

  .trigger:hover {
    border-color: var(--color-text-3);
  }

  .trigger.is-open {
    border-color: var(--color-primary);
    box-shadow: 0 0 0 3px var(--color-primary-50);
  }

  .trigger.is-small {
    padding: 4px 8px;
    font-size: 11.5px;
  }

  .trigger-icon {
    flex-shrink: 0;
    color: var(--color-text-3);
  }

  .trigger.is-open .trigger-icon {
    color: var(--color-primary);
  }

  .trigger-main {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--color-text);
  }

  .trigger-main.is-placeholder {
    color: var(--color-text-3);
  }

  .trigger-sub {
    flex-shrink: 0;
    font-size: var(--text-xs);
    color: var(--color-text-3);
  }

  .tone-term,
  .tone-month {
    color: var(--color-primary);
  }

  .tone-festival {
    color: var(--color-warning-fg);
  }

  .panel {
    position: fixed;
    z-index: var(--z-popover);
    width: 300px;
    max-height: calc(100vh - 16px);
    overflow-y: auto;
    overscroll-behavior: contain;
    padding: var(--space-3);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    background: var(--color-card);
    box-shadow: var(--shadow-lg);
  }

  .panel-head {
    display: flex;
    align-items: center;
    gap: var(--space-1);
    margin-bottom: var(--space-2);
  }

  .panel-title {
    flex: 1;
    text-align: center;
    font-size: var(--text-base);
    font-weight: var(--weight-semibold);
    color: var(--color-text);
  }

  .nav,
  .today-btn {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    border: none;
    background: transparent;
    color: var(--color-text-3);
    cursor: pointer;
    border-radius: var(--radius-sm);
    transition: background var(--duration-fast) var(--ease-standard);
  }

  .nav {
    width: 24px;
    height: 24px;
  }

  .nav:hover,
  .today-btn:hover {
    background: var(--color-border-2);
    color: var(--color-text);
  }

  .today-btn {
    margin-left: var(--space-1);
    padding: 3px 6px;
    font-size: var(--text-xs);
    color: var(--color-primary);
    font-family: inherit;
  }

  .weekdays {
    display: grid;
    grid-template-columns: repeat(7, 1fr);
    margin-bottom: var(--space-1);
    font-size: var(--text-xs);
    color: var(--color-text-3);
    text-align: center;
  }

  .grid {
    display: grid;
    grid-template-columns: repeat(7, 1fr);
    gap: 1px;
  }

  .cell {
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 1px;
    height: 44px;
    padding: 0;
    border: none;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text);
    font-family: inherit;
    cursor: pointer;
    transition: background var(--duration-fast) var(--ease-standard);
  }

  .cell:hover {
    background: var(--color-border-2);
  }

  .cell-day {
    font-size: var(--text-base);
    font-variant-numeric: tabular-nums;
    line-height: 1.1;
  }

  .cell-sub {
    font-size: var(--text-xs);
    line-height: 1.1;
    color: var(--color-text-3);
  }

  .cell.is-outside .cell-day {
    color: var(--color-text-3);
  }

  .cell.is-outside .cell-sub {
    opacity: 0.6;
  }

  .cell.is-today:not(.is-selected) {
    box-shadow: inset 0 0 0 1px var(--color-primary-100);
  }

  .cell.is-selected {
    background: var(--color-primary);
    color: #fff;
  }

  .cell.is-selected .cell-day,
  .cell.is-selected .cell-sub {
    color: #fff;
  }

  .cell.is-selected .cell-sub {
    opacity: 0.85;
  }

  .time-row {
    margin-top: var(--space-2);
    border-top: 1px solid var(--color-border-2);
    padding-top: var(--space-2);
  }

  .time-toggle {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    width: 100%;
    padding: 5px 7px;
    border: none;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text-2);
    font-size: var(--text-base);
    font-family: inherit;
    cursor: pointer;
    transition: background var(--duration-fast) var(--ease-standard);
  }

  .time-toggle:hover,
  .time-toggle.is-open {
    background: var(--color-border-2);
  }

  .time-label {
    flex: 1;
    text-align: left;
  }

  .time-value {
    font-variant-numeric: tabular-nums;
    color: var(--color-text);
  }

  .time-chevron {
    color: var(--color-text-3);
    transition: transform var(--duration-fast) var(--ease-standard);
  }

  .time-toggle.is-open :global(.time-chevron) {
    transform: rotate(90deg);
  }

  .time-fields {
    display: flex;
    align-items: center;
    gap: var(--space-1);
    padding: var(--space-2) 0 var(--space-1);
  }

  .time-input {
    width: 44px;
    padding: 4px 0;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-card);
    color: var(--color-text);
    font-size: var(--text-base);
    font-variant-numeric: tabular-nums;
    font-family: inherit;
    text-align: center;
    outline: none;
  }

  .time-input:focus {
    border-color: var(--color-primary);
    box-shadow: 0 0 0 3px var(--color-primary-50);
  }

  .time-colon {
    color: var(--color-text-3);
  }

  .now-btn {
    margin-left: var(--space-1);
    padding: 3px 8px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-card);
    color: var(--color-text-2);
    font-size: var(--text-xs);
    font-family: inherit;
    cursor: pointer;
  }

  .now-btn:hover {
    border-color: var(--color-primary);
    color: var(--color-primary);
  }

  .panel-footer {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    margin-top: var(--space-2);
    padding-top: var(--space-2);
    border-top: 1px solid var(--color-border-2);
  }

  .footer-spacer {
    flex: 1;
  }

  .clear-btn,
  .cancel-btn,
  .confirm-btn {
    padding: 5px 10px;
    border-radius: var(--radius-sm);
    font-size: var(--text-sm);
    font-family: inherit;
    font-weight: var(--weight-medium);
    cursor: pointer;
    transition:
      background var(--duration-fast) var(--ease-standard),
      border-color var(--duration-fast) var(--ease-standard);
  }

  .clear-btn {
    border: none;
    background: transparent;
    color: var(--color-danger);
    padding-left: 0;
  }

  .clear-btn:hover {
    color: var(--color-danger);
    text-decoration: underline;
  }

  .cancel-btn {
    border: 1px solid var(--color-border);
    background: var(--color-card);
    color: var(--color-text-2);
  }

  .cancel-btn:hover {
    border-color: var(--color-text-3);
    color: var(--color-text);
  }

  .confirm-btn {
    border: 1px solid var(--color-primary);
    background: var(--color-primary);
    color: #fff;
  }

  .confirm-btn:hover {
    border-color: var(--color-primary);
    background: var(--color-primary);
    color: #fff;
    filter: brightness(1.04);
  }
</style>
