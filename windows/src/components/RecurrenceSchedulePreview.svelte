<script lang="ts">
  import { ipc, errorMessage } from '../lib/ipc';

  interface Props {
    workspaceId: string;
    cron: string;
    timezone: string;
    untilAt?: string | null;
    countLimit?: number;
  }

  let { workspaceId, cron, timezone, untilAt = null, countLimit }: Props = $props();
  let occurrences = $state<string[] | null>(null);
  let error = $state('');
  let loading = $state(false);

  $effect(() => {
    occurrences = null;
    error = '';
    loading = false;
    if (!cron.trim() || !timezone.trim()) return;
    if (countLimit != null && (!Number.isSafeInteger(countLimit) || countLimit < 0)) return;

    const body = {
      workspace_id: workspaceId,
      cron: cron.trim(),
      timezone: timezone.trim(),
      until_at: untilAt,
      count_limit: countLimit ?? null
    };
    let current = true;
    loading = true;
    const timer = setTimeout(async () => {
      try {
        const result = await ipc.recurrenceSchedulePreview(body);
        if (current) occurrences = result.occurrences;
      } catch (problem) {
        if (current) error = errorMessage(problem);
      } finally {
        if (current) loading = false;
      }
    }, 350);
    return () => {
      clearTimeout(timer);
      current = false;
    };
  });
</script>

{#if loading || error || occurrences !== null}
  <section aria-label="Cron 触发预览" class="preview">
    <header>接下来的触发时间 <span>{timezone.trim()}</span></header>
    {#if loading}
      <span role="status">正在计算…</span>
    {:else if error}
      <span role="alert" class="error">{error}</span>
    {:else if occurrences?.length}
      <ol>
        {#each occurrences as value (value)}
          <li><time datetime={value}>{value.replace('T', ' ')}</time></li>
        {/each}
      </ol>
    {:else}
      <span>当前规则和限额下没有可预览的定时点。</span>
    {/if}
  </section>
{/if}

<style>
  .preview {
    display: grid;
    gap: var(--space-1);
    padding: var(--space-3);
    border-radius: var(--radius-sm);
    background: var(--color-bg);
    border: 1px solid var(--color-border);
    color: var(--color-text-2);
  }

  header { color: var(--color-text); font-weight: var(--weight-semibold); }
  header span { margin-left: var(--space-2); color: var(--color-text-2); font-weight: normal; }
  ol { padding-inline-start: var(--space-5); margin: 0; }
  time { font-variant-numeric: tabular-nums; }
  .error { color: var(--color-danger); }
</style>
