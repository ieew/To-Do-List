<script lang="ts">
  import { Check, ChevronRight } from 'lucide-svelte';

  interface Props {
    /** 是否已设置提醒 */
    enabled: boolean;
    /** 已格式化的提醒时间文案，例如「今天 18:00」；未启用时忽略 */
    valueLabel: string;
    /** 点击右侧复选框：切换是否启用提醒 */
    onToggle: (enabled: boolean) => void;
    /** 点击整行：打开提醒时间选择器 */
    onActivate: () => void;
    /** 抽屉等窄容器里使用更紧凑的尺寸 */
    compact?: boolean;
  }

  let { enabled, valueLabel, onToggle, onActivate, compact = false }: Props = $props();

  function handleToggle(event: MouseEvent): void {
    event.stopPropagation();
    onToggle(!enabled);
  }

  function handleCheckKeydown(event: KeyboardEvent): void {
    if (event.key !== ' ' && event.key !== 'Enter') return;
    event.preventDefault();
    event.stopPropagation();
    onToggle(!enabled);
  }
</script>

<button
  type="button"
  class="remind-field"
  class:is-compact={compact}
  class:is-enabled={enabled}
  aria-label={enabled ? `提醒：${valueLabel}，点击修改` : '未设置提醒，点击设置'}
  onclick={onActivate}
>
  <span class="remind-label">提醒</span>
  <span class="remind-value" class:is-empty={!enabled}>{enabled ? valueLabel : '不提醒'}</span>
  <span
    class="remind-check"
    class:is-checked={enabled}
    role="checkbox"
    aria-checked={enabled}
    aria-label="启用提醒"
    tabindex="0"
    onclick={handleToggle}
    onkeydown={handleCheckKeydown}
  >
    {#if enabled}<Check size="11" strokeWidth={3} />{/if}
  </span>
  <span class="remind-chevron"><ChevronRight size="14" /></span>
</button>

<style>
  .remind-field {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    width: 100%;
    min-width: 0;
    min-height: 34px;
    padding: 0 8px 0 10px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-card);
    color: var(--color-text-2);
    text-align: left;
    transition:
      border-color var(--duration-fast) var(--ease-out),
      background var(--duration-fast) var(--ease-out);
  }

  .remind-field:hover {
    border-color: var(--color-primary);
    background: var(--color-primary-50);
  }

  .remind-field.is-compact {
    min-height: 30px;
    padding: 0 6px 0 8px;
  }

  .remind-label {
    flex-shrink: 0;
    color: var(--color-text-3);
    font-size: var(--text-sm);
    font-weight: var(--weight-medium);
  }

  .remind-value {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    font-size: var(--text-base);
    font-weight: var(--weight-medium);
    color: var(--color-text);
    white-space: nowrap;
    text-overflow: ellipsis;
  }

  .remind-field.is-compact .remind-value {
    font-size: 11.5px;
  }

  .remind-value.is-empty {
    color: var(--color-text-3);
    font-weight: var(--weight-regular);
  }

  .remind-check {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    flex-shrink: 0;
    width: 16px;
    height: 16px;
    border: 1.5px solid var(--color-border);
    border-radius: 5px;
    color: #ffffff;
    cursor: pointer;
    transition:
      background var(--duration-fast) var(--ease-out),
      border-color var(--duration-fast) var(--ease-out);
  }

  .remind-check:hover {
    border-color: var(--color-primary);
  }

  .remind-check.is-checked {
    border-color: var(--color-primary);
    background: var(--color-primary);
  }

  .remind-chevron {
    flex-shrink: 0;
    color: var(--color-text-3);
  }
</style>
