<script lang="ts">
  import { untrack } from 'svelte';
  import { ipc, errorMessage } from '../lib/ipc';
  import RecurrenceSchedulePreview from './RecurrenceSchedulePreview.svelte';
  import { store } from '../lib/store.svelte';
  import { taskListOptions } from '../lib/task-options';
  import type { TemplateSummary } from '../lib/types';

  interface Props {
    workspaceId: string;
    mountId?: string;
    deviceId: string | null;
    onCreated: () => void;
    onCancel: () => void;
  }

  let { workspaceId, mountId = '', deviceId, onCreated, onCancel }: Props = $props();
  let name = $state('');
  let taskTitle = $state('');
  let sourceKind = $state<'inline' | 'snapshot' | 'template'>('inline');
  let sourceId = $state('');
  let trigger = $state<'manual' | 'cron'>('manual');
  let cron = $state('');
  let timezone = $state(Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC');
  let countLimit = $state<number | undefined>();
  let until = $state('');
  let executor = $state<'server' | 'device'>('server');
  let skipIfRunning = $state(false);
  let mount = $state(untrack(() => mountId));
  let busy = $state(false);
  let error = $state('');
  let templates = $state<TemplateSummary[]>([]);
  let templatesLoading = $state(false);
  let templatesError = $state('');
  let templatesLoaded = false;
  let attempt: { signature: string; id: string } | null = null;

  const lists = $derived(taskListOptions(store.lists));
  let listId = $state(untrack(() => lists.find((list) => list.id === store.activeListId)?.id ?? lists[0]?.id ?? ''));
  const canSubmit = $derived(
    !!name.trim() && !!listId && (sourceKind === 'inline' ? !!taskTitle.trim() : !!sourceId) &&
    (trigger === 'manual' || (!!cron.trim() && !!timezone.trim())) && !busy
  );

  async function loadTemplates(): Promise<void> {
    if (templatesLoaded || templatesLoading) return;
    templatesLoading = true;
    templatesError = '';
    try {
      templates = (await ipc.templateList()).templates;
      templatesLoaded = true;
    } catch (problem) {
      templatesError = errorMessage(problem);
    } finally {
      templatesLoading = false;
    }
  }

  async function submit(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    if (!canSubmit) return;
    const deadline = until ? new Date(until) : null;
    if (deadline && (!Number.isFinite(deadline.valueOf()) || deadline.valueOf() <= Date.now())) {
      error = '请选择未来的截止时间。';
      return;
    }
    if (countLimit != null && (!Number.isSafeInteger(countLimit) || countLimit < 1)) {
      error = '重演次数必须是正整数。';
      return;
    }
    if (executor === 'device' && !deviceId) {
      error = '请先登记本机，再选择设备执行。';
      return;
    }
    const body = {
      workspace_id: workspaceId,
      name: name.trim(),
      source_kind: sourceKind,
      source_id: sourceKind === 'inline' ? null : sourceId,
      list_id: listId,
      mount_task_id: mount || null,
      trigger,
      cron: trigger === 'cron' ? cron.trim() : null,
      timezone: trigger === 'cron' ? timezone.trim() : null,
      count_limit: countLimit ?? null,
      until_at: deadline?.toISOString() ?? null,
      skip_if_running: skipIfRunning,
      executor_kind: executor,
      executor_id: executor === 'device' ? deviceId : null,
      definition: sourceKind === 'inline' ? {
        schema_version: 1,
        root_id: 'root',
        nodes: [{ node_id: 'root', kind: 'task', title: taskTitle.trim() }]
      } : null
    };
    const signature = JSON.stringify(body);
    if (attempt?.signature !== signature) attempt = { signature, id: crypto.randomUUID() };
    busy = true;
    error = '';
    try {
      await ipc.recurrencePlanSave(null, { ...body, command_id: attempt.id });
      onCreated();
    } catch (problem) {
      error = errorMessage(problem);
    } finally {
      busy = false;
    }
  }
</script>

<form class="plan-form" onsubmit={submit} aria-labelledby="recurrence-create-heading">
  <h3 id="recurrence-create-heading">新建重演计划</h3>
  <fieldset disabled={busy}>
    <label>
      计划名称
      <input required maxlength={60} bind:value={name} placeholder="例如：每周巡检" />
    </label>
    <div class="form-grid">
      <label>
        任务来源
        <select value={sourceKind} onchange={(event) => {
          const value = event.currentTarget.value;
          sourceKind = value === 'snapshot' || value === 'template' ? value : 'inline';
          sourceId = '';
          if (sourceKind === 'template') void loadTemplates();
        }}>
          <option value="inline">轻量待办</option>
          <option value="snapshot">已有任务的快照</option>
          <option value="template">任务模板</option>
        </select>
      </label>
      {#if sourceKind === 'inline'}
        <label>任务标题<input required maxlength={500} bind:value={taskTitle} /></label>
      {:else}
        <label>
          {sourceKind === 'snapshot' ? '复制任务和子项' : '使用模板'}
          <select required bind:value={sourceId}>
            <option value="">选择…</option>
            {#if sourceKind === 'snapshot'}
              {#each store.tasks as task (task.id)}<option value={task.id}>{task.title}</option>{/each}
            {:else}
              {#each templates as template (template.id)}<option value={template.id}>{template.name}</option>{/each}
            {/if}
          </select>
        </label>
      {/if}
    </div>
    {#if sourceKind === 'template'}
      {#if templatesError}
        <div role="alert">{templatesError} <button type="button" class="btn" onclick={loadTemplates}>重试</button></div>
      {:else if !templates.length}
        <small>{templatesLoading ? '正在读取模板…' : '此工作区还没有模板。'}</small>
      {/if}
    {/if}
    <div class="form-grid">
      <label>
        任务清单
        <select required bind:value={listId}>
          <option value="">选择清单…</option>
          {#each lists as list (list.id)}<option value={list.id}>{list.name}</option>{/each}
        </select>
      </label>
      <label>
        挂到分支
        <select bind:value={mount}>
          <option value="">独立待办</option>
          {#each store.tasks as task (task.id)}
            <option value={task.id}>{task.title}{task.effective_enabled === false ? '（已暂停）' : ''}</option>
          {/each}
        </select>
      </label>
      <label>
        触发方式
        <select bind:value={trigger}>
          <option value="manual">手动触发</option>
          <option value="cron">定时触发</option>
        </select>
      </label>
      <label>
        执行方
        <select bind:value={executor}>
          <option value="server">服务器</option>
          {#if deviceId}<option value="device">本机</option>{/if}
        </select>
      </label>
      {#if trigger === 'cron'}
        <label>Cron 表达式<input required maxlength={128} bind:value={cron} placeholder="0 9 * * 1" /></label>
        <label>计划时区<input required maxlength={64} bind:value={timezone} /></label>
      {/if}
      <label>次数上限<input type="number" min="1" step="1" bind:value={countLimit} placeholder="不限" /></label>
      <label>截止时间（本地时间）<input type="datetime-local" bind:value={until} /></label>
    </div>
    {#if trigger === 'cron'}
      <RecurrenceSchedulePreview {workspaceId} {cron} {timezone}
        untilAt={until && Number.isFinite(Date.parse(until)) ? new Date(until).toISOString() : null}
        {countLimit} />
    {/if}
    <label class="check-row"><input type="checkbox" bind:checked={skipIfRunning} /> 上一轮未完成时跳过</label>
  </fieldset>
  {#if error}<p class="form-error" role="alert">{error}</p>{/if}
  <div class="form-actions">
    <button type="button" class="btn" disabled={busy} onclick={onCancel}>取消</button>
    <button type="submit" class="btn btn-primary" disabled={!canSubmit}>{busy ? '正在创建…' : '创建计划'}</button>
  </div>
</form>

<style>
  .plan-form, fieldset, .form-grid, label {
    display: grid;
    gap: var(--space-2);
  }
  .plan-form {
    padding: var(--space-4);
    gap: var(--space-3);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    background: var(--color-card);
  }
  h3, p { margin: 0; }
  fieldset { border: 0; margin: 0; padding: 0; min-width: 0; }
  .form-grid { grid-template-columns: repeat(auto-fit, minmax(min(100%, 190px), 1fr)); }
  label, small { color: var(--color-text-2); font-size: var(--text-base); }
  label input:not([type='checkbox']), select {
    min-width: 0;
    width: 100%;
    min-height: var(--space-8);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    padding: var(--space-1) var(--space-2);
    color: var(--color-text);
    background: var(--color-bg);
    font: inherit;
  }
  .check-row, .form-actions { display: flex; align-items: center; gap: var(--space-2); }
  .form-actions { justify-content: flex-end; }
  .form-error { color: var(--color-danger); }
</style>
