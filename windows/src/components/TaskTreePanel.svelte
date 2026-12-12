<script lang="ts">
  import { ArrowUpRight, Ban, ChevronDown, ChevronRight, GitBranch, Plus, Trash2, Unlink } from 'lucide-svelte';
  import { store } from '../lib/store.svelte';
  import { ipc, isTauri } from '../lib/ipc';
  import { taskTemplateDefinition, templateErrorMessage } from '../lib/templates';
  import {
    ancestorPath,
    branchProgress,
    parentCandidates,
    type BranchChild,
    type BranchViewMode
  } from '../lib/task-tree';
  import type { Task } from '../lib/types';

  /**
   * 详情抽屉里的「子任务树」区域。
   *
   * 只读 `store` 的投影数据，所有写入走 store → IPC 命令（写本地 op → 投影 → 异步 push），
   * 组件本身不碰数据库与网络。树的交互只读取最新投影，保留详情中还未保存的表单。
   */
  interface Props {
    task: Task;
  }

  let { task }: Props = $props();

  let newChildTitle = $state('');
  let newStepText = $state('');
  let expandedIds = $state<string[]>([]);
  let addingChild = $state(false);
  let addingStep = $state(false);
  let advanced = $state(false);

  let templateName = $state<string | null>(null);
  let templateDates = $state<'unset' | 'relative'>('unset');
  let templateBusy = $state(false);
  let templateError = $state('');
  let templateAttempt: { key: string; id: string } | null = null;

  function toggleExpanded(id: string): void {
    expandedIds = expandedIds.includes(id)
      ? expandedIds.filter((value) => value !== id)
      : [...expandedIds, id];
  }

  /** 投影里的最新值：抽屉里改的是草稿，进度与开关要以投影为准。 */
  const live = $derived(store.taskById(task.id) ?? task);
  /** 直属子项：清单步骤与完整子任务混排，清单步骤排在同位置前面。 */
  const rows = $derived(store.branchChildrenOf(task.id));
  const progress = $derived(branchProgress(live, rows));
  const parentPath = $derived(ancestorPath(store.tasks, task.id));
  const parentPathText = $derived(
    parentPath
      .map((item) => item.title)
      .reverse()
      .join(' › ')
  );
  const candidates = $derived(parentCandidates(store.tasks, task.id));
  const childCandidates = $derived(store.tasks.filter((item) =>
    item.id !== task.id && item.parent_id !== task.id && !parentPath.some((ancestor) => ancestor.id === item.id)
  ));
  const ownEnabled = $derived(live.branch_enabled !== false);
  const effectiveEnabled = $derived(live.effective_enabled !== false);
  const fullChildren = $derived(rows.some((row) => row.kind === 'task'));
  /** 视图：上次使用（本机）> 任务默认 > 全局默认。 */
  const view = $derived(store.branchViewFor(task.id));

  function switchView(mode: BranchViewMode): void {
    store.rememberBranchView(task.id, mode);
  }

  async function toggleBranch(enabled: boolean): Promise<void> {
    await store.setBranchEnabled(task.id, enabled);
  }

  async function unbindParent(): Promise<void> {
    await store.setTaskParent(task.id, null);
  }

  async function bindParent(event: Event): Promise<void> {
    const select = event.currentTarget as HTMLSelectElement;
    const parentId = select.value;
    select.value = '';
    if (!parentId) return;
    await store.setTaskParent(task.id, parentId);
  }

  async function attachChild(event: Event): Promise<void> {
    const select = event.currentTarget as HTMLSelectElement;
    const childId = select.value;
    select.value = '';
    if (childId) await store.setTaskParent(childId, task.id);
  }

  async function promoteStep(row: BranchChild): Promise<void> {
    if (!row.subtask) return;
    await store.promoteChecklistStep(row.ownerId, row.id, row.text);
  }

  async function toggleStep(row: BranchChild): Promise<void> {
    await store.toggleSubtask(row.ownerId, row.id);
  }

  async function removeStep(row: BranchChild): Promise<void> {
    await store.removeSubtask(row.ownerId, row.id);
  }

  async function toggleChild(row: BranchChild): Promise<void> {
    if (!row.task) return;
    await store.toggleTask(row.id);
  }

  async function toggleChildBranch(row: BranchChild): Promise<void> {
    if (!row.task) return;
    await store.setBranchEnabled(row.id, row.task.branch_enabled === false);
  }

  async function unbindChild(row: BranchChild): Promise<void> {
    await store.setTaskParent(row.id, null);
  }

  async function createChildTask(): Promise<void> {
    const title = newChildTitle.trim();
    if (!title || addingChild) return;
    addingChild = true;
    try {
      const created = await store.createTask({
        title,
        listId: live.listId,
        categoryIds: [...live.categoryIds],
        startAt: new Date().toISOString(),
        parentTaskId: task.id
      });
      if (created) newChildTitle = '';
    } finally {
      addingChild = false;
    }
  }

  async function createStep(): Promise<void> {
    const text = newStepText.trim();
    if (!text || addingStep) return;
    addingStep = true;
    try {
      if (await store.addSubtask(task.id, text)) newStepText = '';
    } finally {
      addingStep = false;
    }
  }

  async function markDefaultView(): Promise<void> {
    await store.setTaskViewDefault(task.id, live.branch_view_default === view ? null : view);
  }

  async function saveTemplate(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    if (templateBusy || !templateName?.trim()) return;
    const body = {
      workspace_id: store.activeWorkspaceId,
      name: templateName.trim(),
      definition: taskTemplateDefinition(live, store.tasks, templateDates)
    };
    const key = JSON.stringify(body);
    if (templateAttempt?.key !== key) templateAttempt = { key, id: crypto.randomUUID() };
    templateBusy = true;
    templateError = '';
    try {
      await ipc.templateSave({ ...body, command_id: templateAttempt.id });
      store.showToast('已保存为模板');
      templateName = null;
      templateAttempt = null;
    } catch (error) {
      templateError = templateErrorMessage(error);
    } finally {
      templateBusy = false;
    }
  }

  /**
   * 调整同一父任务下直接子项的位置：完整子任务与清单步骤共用一条序列。
   *
   * 只传目标下标，位置值（相邻中间值或批量等距重排）由 Rust 计算；
   * 浏览器演示模式由 store 在本地等距重写。
   */
  async function moveRow(parentId: string, childId: string, targetIndex: number): Promise<void> {
    await store.moveBranchChild(parentId, childId, targetIndex);
  }

  /** 正在拖拽的子项；跨父拖拽一律忽略（跨父移动走「所属任务」下拉）。 */
  let dragging = $state<{ parentId: string; childId: string } | null>(null);
  /** 当前悬停的落点行，用于高亮。 */
  let dropTarget = $state<string | null>(null);

  function startDrag(event: DragEvent, row: BranchChild): void {
    dragging = { parentId: row.ownerId, childId: row.id };
    if (event.dataTransfer) {
      event.dataTransfer.effectAllowed = 'move';
      event.dataTransfer.setData('text/plain', row.id);
    }
  }

  function overRow(event: DragEvent, row: BranchChild): void {
    if (!dragging || dragging.parentId !== row.ownerId) return;
    // 不阻止默认行为就不会触发 drop。
    event.preventDefault();
    dropTarget = row.id;
  }

  function dropOn(event: DragEvent, row: BranchChild, index: number): void {
    event.preventDefault();
    const source = dragging;
    dragging = null;
    dropTarget = null;
    if (!source || source.parentId !== row.ownerId || source.childId === row.id) return;
    void moveRow(source.parentId, source.childId, index);
  }

  /** 键盘替代：行聚焦后 Alt+↑/↓ 调整同级顺序（拖拽对键盘不可达）。 */
  function rowKeydown(event: KeyboardEvent, row: BranchChild, index: number, total: number): void {
    if (!event.altKey) return;
    if (event.key === 'ArrowUp' && index > 0) {
      event.preventDefault();
      void moveRow(row.ownerId, row.id, index - 1);
    } else if (event.key === 'ArrowDown' && index < total - 1) {
      event.preventDefault();
      void moveRow(row.ownerId, row.id, index + 1);
    }
  }
</script>

{#snippet tree(items: BranchChild[], depth: number)}
  {#each items as row, index (row.kind + ':' + row.id)}
    {@const childRows = row.kind === 'task' ? store.branchChildrenOf(row.id) : []}
    <div
      class="tree-row"
      class:is-step={row.kind === 'step'}
      class:is-disabled={row.disabled}
      class:is-done={row.done}
      class:is-dragging={dragging?.childId === row.id}
      class:is-drop-target={dropTarget === row.id}
      style="--tree-depth:{Math.min(depth, 4)}"
      role="group"
      aria-label={row.text}
      draggable="true"
      title="拖动可调整同级顺序；聚焦后按 Alt+↑/↓ 也可调整"
      ondragstart={(event) => startDrag(event, row)}
      ondragover={(event) => overRow(event, row)}
      ondragleave={() => {
        if (dropTarget === row.id) dropTarget = null;
      }}
      ondrop={(event) => dropOn(event, row, index)}
      ondragend={() => {
        dragging = null;
        dropTarget = null;
      }}
    >
      {#if childRows.length}
        <button class="tree-action tree-expand" aria-expanded={expandedIds.includes(row.id)}
          aria-label={expandedIds.includes(row.id) ? `折叠「${row.text}」` : `展开「${row.text}」`}
          onclick={() => toggleExpanded(row.id)}>
          {#if expandedIds.includes(row.id)}<ChevronDown size={14} />{:else}<ChevronRight size={14} />{/if}
        </button>
      {/if}
      <button
        class="mini-check"
        class:is-checked={row.done}
        role="checkbox"
        aria-keyshortcuts="Alt+ArrowUp Alt+ArrowDown"
        onkeydown={(event) => rowKeydown(event, row, index, items.length)}
        aria-checked={row.done}
        aria-label={row.done ? `标记「${row.text}」为未完成` : `完成「${row.text}」`}
        onclick={() => (row.kind === 'step' ? toggleStep(row) : toggleChild(row))}
      ></button>

      {#if row.kind === 'step'}
        <span class="tree-text">{row.text}</span>
        <button class="tree-action" title="转为完整子任务" aria-label={`将「${row.text}」转为完整子任务`} onclick={() => promoteStep(row)}>
          <ArrowUpRight size="12" />
        </button>
        <button class="tree-action" title="删除清单步骤" aria-label={`删除步骤「${row.text}」`} onclick={() => removeStep(row)}>
          <Trash2 size="12" />
        </button>
      {:else}
        <button class="tree-text is-link" title="打开该子任务详情" onclick={() => store.openTask(row.id)}>
          {row.text}
        </button>
        {#if row.task}
          {#if row.disabled}
            <span class="tree-flag">{row.task.branch_enabled === false ? '已关闭' : '上级关闭'}</span>
          {:else if row.task.progress_total}
            <span class="tree-progress" title="直接子项进度">{row.task.progress_done}/{row.task.progress_total}</span>
          {/if}
          <button
            class="tree-action"
            title={row.task.branch_enabled === false ? '启用该分支' : '关闭该分支（保留状态与历史）'}
            onclick={() => toggleChildBranch(row)}
          >
            <GitBranch size="12" />
            {row.task.branch_enabled === false ? '启用' : '关闭'}
          </button>
          <button class="tree-action" title="解除与当前任务的归属" onclick={() => unbindChild(row)}>
            <Unlink size="12" />
          </button>
        {/if}
      {/if}
    </div>

    {#if childRows.length && expandedIds.includes(row.id)}
      {@render tree(childRows, depth + 1)}
    {/if}
  {/each}
{/snippet}

{#snippet graph(node: Task, root = false)}
  {@const children = store.branchChildrenOf(node.id)}
  {@const steps = children.filter((row) => row.kind === 'step')}
  {@const tasks = children.flatMap((row) => row.task ? [row.task] : [])}
  <li>
    <button class="graph-node" class:is-root={root} onclick={() => !root && store.openTask(node.id)}
      aria-current={root ? 'true' : undefined} disabled={root}>
      <span>{node.title}</span>
      <small>
        {node.effective_enabled === false ? (node.branch_enabled === false ? '已关闭' : '上级关闭') : node.status === 'done' ? '已完成' : '待办'}
        {#if node.progress_total} · {node.progress_done}/{node.progress_total}{/if}
        {#if steps.length} · 步骤 {steps.filter((step) => step.done).length}/{steps.length}{/if}
      </small>
    </button>
    {#if tasks.length}
      <ul class="graph-children">
        {#each tasks as child (child.id)}
          {@render graph(child)}
        {/each}
      </ul>
    {/if}
  </li>
{/snippet}

<div class="tree-panel">
  <div class="tree-head">
    <span class="tree-title">{fullChildren ? '任务树' : '清单步骤'}</span>
    {#if fullChildren || view === 'graph'}
      <div class="tree-head-actions" aria-label="任务树视图">
        <button class="tree-toggle" class:is-active={view === 'list'} aria-pressed={view === 'list'}
          onclick={() => switchView('list')}>列表</button>
        <button class="tree-toggle" class:is-active={view === 'graph'} aria-pressed={view === 'graph'}
          onclick={() => switchView('graph')}>流程图</button>
      </div>
    {/if}
  </div>

  {#if progress.total > 0}
    <div class="tree-head">
      <span class="tree-label">直接子项 {progress.done}/{progress.total} 已完成</span>
      <progress max={progress.total} value={progress.done} aria-label="直接子项进度"></progress>
    </div>
  {:else if rows.length}
    <span class="tree-label">无启用子项</span>
  {/if}

  {#if view === 'graph'}
    <div class="graph-scroll" aria-label="任务归属流程图" role="region">
      <ul class="graph-root">{@render graph(live, true)}</ul>
    </div>
  {:else if rows.length}
    <div class="tree-list">
      {@render tree(rows, 0)}
    </div>
  {/if}

  <form class="tree-add" onsubmit={(event) => { event.preventDefault(); void createStep(); }}>
    <input class="tree-input" placeholder="添加清单步骤" aria-label="添加清单步骤"
      maxlength={2000} bind:value={newStepText} />
    <button class="tree-add-btn" aria-label="保存清单步骤" disabled={!newStepText.trim() || addingStep}>
      <Plus size={14} />
    </button>
  </form>

  <button class="tree-toggle advanced" aria-expanded={advanced}
    onclick={() => (advanced = !advanced)}>
    {#if advanced}<ChevronDown size={14} />{:else}<ChevronRight size={14} />{/if}
    任务归属与分支设置
  </button>
  {#if advanced || parentPath.length || !effectiveEnabled}
    <div class="tree-parent">
      <label class="tree-label" for="task-parent">所属任务</label>
      <select id="task-parent" class="tree-select" value="" onchange={bindParent} title={parentPathText}>
        <option value="">{parentPathText || '顶层任务'}</option>
        {#each candidates.filter((candidate) => candidate.id !== live.parent_id) as candidate (candidate.id)}
          <option value={candidate.id}>{candidate.title}</option>
        {/each}
      </select>
      {#if parentPath.length}
        <button class="tree-action" title="解除归属" aria-label="解除归属" onclick={unbindParent}>
          <Unlink size={14} />
        </button>
      {/if}
    </div>
    {#if !effectiveEnabled}
      <span class="tree-flag"><Ban size={12} /> {ownEnabled ? '因上级关闭而暂停' : '此分支已关闭'}</span>
    {/if}
  {/if}
  {#if advanced}
    <label class="tree-switch">
      <input type="checkbox" checked={ownEnabled} onchange={(event) => toggleBranch(event.currentTarget.checked)} />
      启用分支
    </label>
    <form class="tree-add" onsubmit={(event) => { event.preventDefault(); void createChildTask(); }}>
      <input class="tree-input" placeholder="新建完整子任务" aria-label="新建完整子任务"
        maxlength={500} bind:value={newChildTitle} />
      <button class="tree-add-btn" disabled={!newChildTitle.trim() || addingChild}>添加</button>
    </form>
    {#if childCandidates.length}
      <select class="tree-select" value="" onchange={attachChild} aria-label="加入已有待办">
        <option value="">加入已有待办…</option>
        {#each childCandidates as candidate (candidate.id)}
          <option value={candidate.id}>{candidate.title}</option>
        {/each}
      </select>
    {/if}
    {#if isTauri && store.isSignedIn && store.members.find((member) => member.id === store.currentUserId)?.role !== 'viewer'}
      {#if templateName === null}
        <button class="tree-toggle advanced" onclick={() => {
          templateError = '';
          templateName = live.title.slice(0, 60);
        }}>保存为模板</button>
      {:else}
        <form class="template-save" onsubmit={saveTemplate}>
          <label>
            模板名称
            <input class="tree-input" maxlength={60} required bind:value={templateName} disabled={templateBusy} />
          </label>
          <label>
            日期
            <select class="tree-select" bind:value={templateDates} disabled={templateBusy}>
              <option value="unset">清除原日期</option>
              <option value="relative">保存距主任务开始的偏移</option>
            </select>
          </label>
          {#if templateError}<span class="tree-flag" role="alert">{templateError}</span>{/if}
          <div class="tree-head-actions">
            <button type="button" class="tree-toggle" onclick={() => (templateName = null)} disabled={templateBusy}>取消</button>
            <button type="submit" class="tree-toggle" disabled={templateBusy || !templateName.trim()}>保存模板</button>
          </div>
        </form>
      {/if}
      <button class="tree-toggle advanced" onclick={() => {
        store.recurrenceMountId = task.id;
        store.closeDrawer();
        store.view = 'recurrence';
      }}>为此分支添加重演计划</button>
    {/if}
    {#if fullChildren}
      <button class="tree-toggle advanced" onclick={markDefaultView}>
        {live.branch_view_default === view ? '清除任务默认视图' : '将当前视图设为默认'}
      </button>
    {/if}
  {/if}
</div>

<style>
  .tree-panel, .tree-list {
    display: grid;
    gap: var(--space-2);
  }

  .tree-panel {
    padding-top: var(--space-3);
    border-top: 1px solid var(--color-border);
  }

  .tree-head, .tree-head-actions, .tree-parent, .tree-switch, .tree-add, .tree-row {
    display: flex;
    align-items: center;
    gap: var(--space-2);
  }

  .tree-head { justify-content: space-between; }
  .tree-title { font-weight: var(--weight-semibold); }
  .tree-label, .tree-switch, .tree-progress { color: var(--color-text-2); font-size: var(--text-sm); }
  progress { min-width: 0; flex: 1; accent-color: var(--color-primary); }

  .tree-toggle, .tree-action, .tree-add-btn {
    background: var(--color-card);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    color: var(--color-text-2);
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: var(--space-1);
    min-height: var(--space-6);
    padding: var(--space-1) var(--space-2);
    font-size: var(--text-sm);
  }

  .tree-toggle.is-active {
    color: var(--color-primary);
    border-color: var(--color-primary);
  }

  .advanced { justify-self: start; }
  .tree-action { padding-inline: var(--space-1); flex-shrink: 0; }
  .tree-expand, .tree-action:not(:hover):not(:focus-visible) { border-color: transparent; }
  .tree-row {
    min-height: var(--space-8);
    margin-left: calc(var(--tree-depth) * var(--space-2));
    padding: var(--space-1) var(--space-2);
    border-radius: var(--radius-sm);
    background: var(--color-bg);
  }
  .tree-row.is-dragging { opacity: .5; }
  .tree-row.is-drop-target { outline: 1px dashed var(--color-primary); }
  .tree-row.is-disabled .tree-text { color: var(--color-text-2); }
  .tree-row.is-done .tree-text { text-decoration: line-through; }
  .tree-row.is-step .tree-text { font-size: var(--text-base); }
  .tree-row:focus-visible { outline: 1px solid var(--color-primary); }

  .tree-text {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    border: 0;
    background: transparent;
    color: var(--color-text);
    font: inherit;
    text-align: left;
  }

  .tree-text.is-link:hover { color: var(--color-primary); }
  .tree-flag { display: inline-flex; align-items: center; gap: var(--space-1); color: var(--color-warning-fg); font-size: var(--text-sm); }

  .template-save, .template-save label {
    display: grid;
    gap: var(--space-2);
  }
  .template-save {
    padding: var(--space-2);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
  }

  .tree-select, .tree-input {
    flex: 1;
    min-width: 0;
    padding: var(--space-1) var(--space-2);
    min-height: var(--space-8);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-card);
    color: var(--color-text);
    font: inherit;
  }

  .graph-scroll { max-height: 320px; overflow: auto; }
  .graph-root, .graph-children { list-style: none; margin: 0; padding: 0; }
  .graph-root { width: max-content; min-width: 100%; }
  .graph-children { margin-left: var(--space-3); padding-left: var(--space-4); }
  .graph-children > li { position: relative; padding-top: var(--space-2); }
  .graph-children > li::before {
    content: '';
    position: absolute;
    left: calc(-1 * var(--space-4));
    top: 0;
    bottom: 0;
    border-left: 1px solid var(--color-border);
  }
  .graph-children > li:last-child::before { height: var(--space-6); }
  .graph-children > li::after {
    content: '';
    position: absolute;
    left: calc(-1 * var(--space-4));
    top: var(--space-6);
    width: var(--space-4);
    border-top: 1px solid var(--color-border);
  }

  .graph-node {
    display: grid;
    text-align: left;
    gap: var(--space-1);
    max-width: 210px;
    padding: var(--space-2) var(--space-3);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    background: var(--color-card);
    color: var(--color-text);
    overflow-wrap: anywhere;
  }

  .graph-node.is-root { border-color: var(--color-primary); opacity: 1; }
  .graph-node small { font-size: var(--text-sm); color: var(--color-text-2); }
</style>
