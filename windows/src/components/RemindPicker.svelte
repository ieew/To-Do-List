<script lang="ts">
  import { ChevronLeft, ChevronRight } from 'lucide-svelte';
  import { untrack } from 'svelte';
  import { pad2 } from '../lib/utils';

  interface Props {
    /** 当前提醒时间（ISO），null 表示未设置 */
    value: string | null;
    /** 未设置提醒时的回退起点，通常是任务开始时间 */
    fallbackIso: string | null;
    onConfirm: (iso: string | null) => void;
    onCancel: () => void;
  }

  let { value, fallbackIso, onConfirm, onCancel }: Props = $props();

  const WEEKDAY_TITLES = ['一', '二', '三', '四', '五', '六', '日'];
  const WEEKDAY_SHORT = ['日', '一', '二', '三', '四', '五', '六'];
  const HOURS = Array.from({ length: 24 }, (_, i) => i);
  const MINUTE_CHIPS = [0, 15, 30, 45];

  function startOfDay(date: Date): Date {
    return new Date(date.getFullYear(), date.getMonth(), date.getDate());
  }

  function addDays(date: Date, days: number): Date {
    return new Date(date.getFullYear(), date.getMonth(), date.getDate() + days);
  }

  function mondayOf(date: Date): Date {
    return addDays(startOfDay(date), -((date.getDay() + 6) % 7));
  }

  function sameDay(a: Date, b: Date): boolean {
    return (
      a.getFullYear() === b.getFullYear() && a.getMonth() === b.getMonth() && a.getDate() === b.getDate()
    );
  }

  /** 与 utils.formatDueLong 的日期部分口径一致：今天/明天/周X/月日 */
  function dayText(date: Date): string {
    const today = startOfDay(new Date());
    const diff = Math.round((startOfDay(date).getTime() - today.getTime()) / 86_400_000);
    if (diff === 0) return '今天';
    if (diff === 1) return '明天';
    if (diff === -1) return '昨天';
    if (diff > 1 && diff < 7) return `周${WEEKDAY_SHORT[date.getDay()]}`;
    return `${date.getMonth() + 1}月${date.getDate()}日`;
  }

  // 弹层只在打开时创建一次，初始值只取一次即可。
  const initial = new Date(untrack(() => value ?? fallbackIso) ?? Date.now());

  let selected = $state(startOfDay(initial));
  let hour = $state(initial.getHours());
  let minute = $state(initial.getMinutes());
  let view = $state<'quick' | 'calendar' | 'time'>('quick');
  let anchor = $state(
    untrack(() => ({ year: selected.getFullYear(), month: selected.getMonth() }))
  );

  const today = startOfDay(new Date());
  const presets = [
    { label: '今天', date: today },
    { label: '明天', date: addDays(today, 1) },
    { label: '3 天后', date: addDays(today, 3) },
    { label: '下周', date: addDays(today, 7) }
  ];

  const cells = $derived.by(() => {
    const first = new Date(anchor.year, anchor.month, 1);
    const start = mondayOf(first);
    return Array.from({ length: 42 }, (_, i) => addDays(start, i));
  });

  const selectedText = $derived(`${dayText(selected)} ${pad2(hour)}:${pad2(minute)}`);
  const selectedLabel = $derived.by(() => {
    const at = new Date(selected.getFullYear(), selected.getMonth(), selected.getDate(), hour, minute);
    return `${at.getFullYear()}年${at.getMonth() + 1}月${at.getDate()}日 周${WEEKDAY_SHORT[at.getDay()]} ${pad2(hour)}:${pad2(minute)}`;
  });

  function shiftMonth(delta: number): void {
    const next = new Date(anchor.year, anchor.month + delta, 1);
    anchor = { year: next.getFullYear(), month: next.getMonth() };
  }

  function pickDay(cell: Date): void {
    selected = startOfDay(cell);
    view = 'quick';
  }

  function setMinute(value: number): void {
    minute = Math.min(59, Math.max(0, Math.round(value) || 0));
  }

  function confirm(): void {
    const at = new Date(selected.getFullYear(), selected.getMonth(), selected.getDate(), hour, minute);
    onConfirm(at.toISOString());
  }

  function handleKeydown(event: KeyboardEvent): void {
    if (event.key !== 'Escape') return;
    event.preventDefault();
    event.stopPropagation();
    onCancel();
  }
</script>

<div class="remind-backdrop" role="presentation" onclick={onCancel}>
  <div
    class="remind-panel"
    role="dialog"
    aria-modal="true"
    aria-label="设置提醒时间"
    tabindex="-1"
    onclick={(event) => event.stopPropagation()}
    onkeydown={handleKeydown}
  >
    {#if view === 'quick'}
      <header class="panel-head">
        <span class="panel-title">设置提醒</span>
        <button class="panel-close" type="button" aria-label="关闭" onclick={onCancel}>×</button>
      </header>

      <div class="panel-body">
        <div class="panel-caption">快捷日期</div>
        <div class="preset-row">
          {#each presets as preset (preset.label)}
            <button
              class="preset-chip"
              class:is-active={sameDay(selected, preset.date)}
              type="button"
              onclick={() => (selected = preset.date)}
            >
              {preset.label}
            </button>
          {/each}
        </div>

        <button class="picker-row" type="button" onclick={() => (view = 'calendar')}>
          <span class="picker-label">日期</span>
          <span class="picker-value">{dayText(selected)}</span>
          <span class="picker-action">修改</span>
        </button>

        <button class="picker-row" type="button" onclick={() => (view = 'time')}>
          <span class="picker-label">时间</span>
          <span class="picker-value">{pad2(hour)}:{pad2(minute)}</span>
          <span class="picker-action">修改</span>
        </button>

        <p class="panel-selected">已选：{selectedLabel}</p>
      </div>

      <footer class="panel-actions">
        <button class="link-danger" type="button" onclick={() => onConfirm(null)}>清除</button>
        <span class="spacer"></span>
        <button class="btn-ghost" type="button" onclick={onCancel}>取消</button>
        <button class="btn-primary" type="button" onclick={confirm}>确定</button>
      </footer>
    {:else if view === 'calendar'}
      <header class="panel-head">
        <button class="panel-back" type="button" onclick={() => (view = 'quick')}>
          <ChevronLeft size="14" />返回
        </button>
        <span class="panel-title">{anchor.year} 年 {anchor.month + 1} 月</span>
        <span class="month-nav">
          <button type="button" aria-label="上个月" onclick={() => shiftMonth(-1)}><ChevronLeft size="14" /></button>
          <button type="button" aria-label="下个月" onclick={() => shiftMonth(1)}><ChevronRight size="14" /></button>
        </span>
      </header>

      <div class="calendar-body">
        <div class="weekday-row">
          {#each WEEKDAY_TITLES as title (title)}<span>{title}</span>{/each}
        </div>
        <div class="day-grid">
          {#each cells as cell (cell.toISOString())}
            <button
              class="day-cell"
              class:is-outside={cell.getMonth() !== anchor.month}
              class:is-today={sameDay(cell, today)}
              class:is-selected={sameDay(cell, selected)}
              type="button"
              onclick={() => pickDay(cell)}
            >
              {cell.getDate()}
            </button>
          {/each}
        </div>
      </div>

      <footer class="panel-actions">
        <span class="spacer"></span>
        <button class="btn-ghost" type="button" onclick={() => (view = 'quick')}>返回</button>
      </footer>
    {:else}
      <header class="panel-head">
        <button class="panel-back" type="button" onclick={() => (view = 'quick')}>
          <ChevronLeft size="14" />返回
        </button>
        <span class="panel-title">选择时间</span>
        <span class="panel-time-preview">{pad2(hour)}:{pad2(minute)}</span>
      </header>

      <div class="time-body">
        <div class="hour-grid">
          {#each HOURS as h (h)}
            <button
              class="hour-cell"
              class:is-active={hour === h}
              type="button"
              onclick={() => (hour = h)}
            >
              {pad2(h)}
            </button>
          {/each}
        </div>

        <div class="minute-row">
          <span class="minute-label">分钟</span>
          <button class="step-btn" type="button" aria-label="减一分钟" onclick={() => (minute = (minute + 59) % 60)}>−</button>
          <input
            class="minute-input"
            type="number"
            min="0"
            max="59"
            value={pad2(minute)}
            oninput={(event) => setMinute(Number(event.currentTarget.value))}
          />
          <button class="step-btn" type="button" aria-label="加一分钟" onclick={() => (minute = (minute + 1) % 60)}>＋</button>
          <div class="minute-chips">
            {#each MINUTE_CHIPS as m (m)}
              <button class="minute-chip" class:is-active={minute === m} type="button" onclick={() => (minute = m)}>
                {pad2(m)}
              </button>
            {/each}
          </div>
        </div>
      </div>

      <footer class="panel-actions">
        <span class="spacer"></span>
        <button class="btn-ghost" type="button" onclick={() => (view = 'quick')}>返回</button>
        <button class="btn-primary" type="button" onclick={() => (view = 'quick')}>完成</button>
      </footer>
    {/if}
  </div>
</div>

<style>
  .remind-backdrop {
    position: absolute;
    inset: 0;
    z-index: 40;
    display: flex;
    align-items: center;
    justify-content: center;
    padding: 12px;
    background: rgba(15, 23, 42, 0.18);
    backdrop-filter: blur(1px);
    animation: backdrop-in var(--duration-fast) var(--ease-out);
  }

  .remind-panel {
    display: flex;
    flex-direction: column;
    width: min(320px, 100%);
    max-height: 100%;
    overflow: hidden;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    background: var(--color-card);
    box-shadow: var(--shadow-lg);
    animation: panel-in var(--duration-fast) var(--ease-out);
  }

  .panel-head {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    min-height: 40px;
    padding: 0 12px;
    border-bottom: 1px solid var(--color-border);
    background: var(--color-bg-2);
  }

  .panel-title {
    flex: 1;
    font-size: var(--text-sm);
    font-weight: var(--weight-semibold);
    color: var(--color-text);
  }

  .panel-close,
  .panel-back {
    display: inline-flex;
    align-items: center;
    gap: 2px;
    border: none;
    background: transparent;
    color: var(--color-text-3);
    font-size: 12px;
    cursor: pointer;
    padding: 4px;
    border-radius: var(--radius-sm);
  }

  .panel-close {
    font-size: 16px;
    line-height: 1;
  }

  .panel-close:hover,
  .panel-back:hover {
    color: var(--color-text);
    background: var(--color-bg-3);
  }

  .panel-time-preview {
    font-size: var(--text-sm);
    font-weight: var(--weight-semibold);
    color: var(--color-primary);
  }

  .panel-body {
    display: flex;
    flex-direction: column;
    gap: var(--space-2);
    padding: 12px;
    overflow-y: auto;
  }

  .panel-caption {
    font-size: 11px;
    color: var(--color-text-3);
  }

  .preset-row {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
  }

  .preset-chip {
    padding: 3px 10px;
    border: 1px solid var(--color-border);
    border-radius: 999px;
    background: transparent;
    color: var(--color-text-2);
    font-size: 12px;
    cursor: pointer;
  }

  .preset-chip:hover {
    border-color: var(--color-primary);
    color: var(--color-primary);
  }

  .preset-chip.is-active {
    border-color: var(--color-primary);
    background: var(--color-primary-50);
    color: var(--color-primary);
    font-weight: var(--weight-semibold);
  }

  .picker-row {
    display: flex;
    align-items: center;
    gap: 8px;
    min-height: 34px;
    padding: 0 10px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text);
    cursor: pointer;
  }

  .picker-row:hover {
    border-color: var(--color-primary);
    background: var(--color-primary-50);
  }

  .picker-label {
    flex-shrink: 0;
    min-width: 32px;
    font-size: 12px;
    color: var(--color-text-3);
  }

  .picker-value {
    flex: 1;
    font-size: var(--text-sm);
    font-weight: var(--weight-medium);
  }

  .picker-action {
    flex-shrink: 0;
    font-size: 12px;
    color: var(--color-primary);
  }

  .panel-selected {
    margin: 2px 0 0;
    font-size: 12px;
    color: var(--color-primary);
  }

  .panel-actions {
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 10px 12px;
    border-top: 1px solid var(--color-border);
    background: var(--color-bg-2);
  }

  .spacer {
    flex: 1;
  }

  .btn-primary,
  .btn-ghost,
  .link-danger {
    min-height: 26px;
    padding: 0 12px;
    border-radius: var(--radius-sm);
    font-size: 12px;
    cursor: pointer;
  }

  .btn-primary {
    border: 1px solid var(--color-primary);
    background: var(--color-primary);
    color: #ffffff;
  }

  .btn-ghost {
    border: 1px solid var(--color-border);
    background: transparent;
    color: var(--color-text-2);
  }

  .btn-ghost:hover {
    background: var(--color-bg-3);
  }

  .link-danger {
    border: none;
    background: transparent;
    color: var(--color-danger, #dc2626);
    padding: 0 4px;
  }

  .calendar-body,
  .time-body {
    padding: 10px 12px;
    overflow-y: auto;
  }

  .weekday-row {
    display: grid;
    grid-template-columns: repeat(7, 1fr);
    margin-bottom: 4px;
  }

  .weekday-row span {
    text-align: center;
    font-size: 11px;
    color: var(--color-text-3);
  }

  .day-grid {
    display: grid;
    grid-template-columns: repeat(7, 1fr);
    gap: 2px;
  }

  .day-cell {
    height: 28px;
    border: none;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text);
    font-size: 12px;
    cursor: pointer;
  }

  .day-cell:hover {
    background: var(--color-bg-3);
  }

  .day-cell.is-outside {
    color: var(--color-text-3);
    opacity: 0.55;
  }

  .day-cell.is-today {
    color: var(--color-primary);
    font-weight: var(--weight-semibold);
  }

  .day-cell.is-selected {
    background: var(--color-primary);
    color: #ffffff;
    font-weight: var(--weight-semibold);
  }

  .hour-grid {
    display: grid;
    grid-template-columns: repeat(6, 1fr);
    gap: 4px;
    margin-bottom: 10px;
  }

  .hour-cell {
    height: 28px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text);
    font-size: 12px;
    cursor: pointer;
  }

  .hour-cell:hover {
    border-color: var(--color-primary);
  }

  .hour-cell.is-active {
    border-color: var(--color-primary);
    background: var(--color-primary-50);
    color: var(--color-primary);
    font-weight: var(--weight-semibold);
  }

  .minute-row {
    display: flex;
    align-items: center;
    gap: 6px;
    flex-wrap: wrap;
  }

  .minute-label {
    font-size: 12px;
    color: var(--color-text-3);
  }

  .step-btn {
    width: 24px;
    height: 24px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text-2);
    cursor: pointer;
  }

  .minute-input {
    width: 48px;
    height: 26px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text);
    text-align: center;
    font-size: 12px;
  }

  .minute-chips {
    display: flex;
    gap: 4px;
    margin-left: auto;
  }

  .minute-chip {
    min-width: 34px;
    height: 24px;
    padding: 0 6px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text-2);
    font-size: 11px;
    cursor: pointer;
  }

  .minute-chip.is-active {
    border-color: var(--color-primary);
    background: var(--color-primary-50);
    color: var(--color-primary);
  }

  @keyframes backdrop-in {
    from {
      opacity: 0;
    }
    to {
      opacity: 1;
    }
  }

  @keyframes panel-in {
    from {
      opacity: 0;
      transform: translateY(4px) scale(0.98);
    }
    to {
      opacity: 1;
      transform: translateY(0) scale(1);
    }
  }
</style>
