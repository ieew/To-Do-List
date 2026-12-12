<script lang="ts">
  import { untrack } from 'svelte';
  import DateTimePicker from './DateTimePicker.svelte';
  import type { TemplateDate } from '../lib/template-editor';

  interface Props {
    label: string;
    value: TemplateDate | undefined;
    onchange: (value: TemplateDate) => void;
  }

  let { label, value, onchange }: Props = $props();
  const units = [
    ['天', 86_400], ['小时', 3_600], ['分钟', 60], ['秒', 1]
  ] as const;
  let unit = $state(untrack(() => {
    const offset = value?.kind === 'relative' ? value.offset_seconds : 0;
    return offset ? units.find((entry) => offset % entry[1] === 0)?.[1] ?? 1 : 86_400;
  }));

  function setKind(kind: string): void {
    if (kind === 'relative') onchange({ kind, offset_seconds: 0 });
    else if (kind === 'absolute') onchange({ kind, value: '' });
    else onchange({ kind: 'unset' });
  }

  function step(amount: number | undefined, factor: number): void {
    onchange({ kind: 'relative', offset_seconds: amount == null ? Number.NaN : amount * factor });
  }
</script>

<div class="date-field">
  <label>
    {label}
    <select value={value?.kind ?? 'unset'} onchange={(event) => setKind(event.currentTarget.value)}>
      <option value="unset">不设置</option>
      <option value="relative">相对本次开始</option>
      <option value="absolute">固定日期</option>
    </select>
  </label>
  {#if value?.kind === 'absolute'}
    <DateTimePicker value={value.value || null} placeholder={`选择${label}`} allowClear={false}
      onchange={(iso) => onchange({ kind: 'absolute', value: iso ?? '' })} />
  {:else if value?.kind === 'relative'}
    <div class="relative">
      <input type="number" step="any" value={Number.isFinite(value.offset_seconds) ? value.offset_seconds / unit : ''}
        aria-label={`${label}偏移`} oninput={(event) => step(event.currentTarget.valueAsNumber, unit)} />
      <select aria-label={`${label}偏移单位`} value={unit} onchange={(event) => {
        unit = Number(event.currentTarget.value) as typeof unit;
      }}>
        {#each units as [name, factor] (factor)}<option value={factor}>{name}</option>{/each}
      </select>
    </div>
  {/if}
</div>

<style>
  .date-field, label { display: grid; gap: var(--space-1); min-width: 0; }
  .relative { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: var(--space-2); }
  select, input {
    width: 100%;
    min-width: 0;
    padding: var(--space-1) var(--space-2);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-card);
    color: var(--color-text);
    font: inherit;
  }
</style>
