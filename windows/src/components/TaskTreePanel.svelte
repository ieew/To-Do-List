<script lang="ts">
  import { ArrowUpRight, Ban, GitBranch, Trash2, Unlink } from 'lucide-svelte';
  import { store } from '../lib/store.svelte';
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
   * 组件本身不碰数据库与网络。父级传入草稿任务，命令执行后回调 `onrefresh`
   * 让抽屉重新克隆草稿，避免界面继续显示旧的步骤/子任务列表。
   */
  interface Props {
    task: Task;
    /** 命令完成后的回调：抽屉据此刷新草稿副本。 */
    onrefresh: () => void;
  }

  let { task, onrefresh }: Props = $props();

  let newChildTitle = $state('');
  let newStepText = $state('');
  let confirmDelete = $state(false);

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
  const ownEnabled = $derived(live.branch_enabled !== false);
  const effectiveEnabled = $derived(live.effective_enabled !== false);
  const childCount = $derived(store.childTaskCount(task.id));
  /** 视图：上次使用（本机）> 任务默认 > 全局默认。 */
  const view = $derived(store.branchViewFor(task.id));

  function switchView(mode: BranchViewMode): void {
    store.rememberBranchView(task.id, mode);
  }

  async function toggleBranch(enabled: boolean): Promise<void> {
    await store.setBranchEnabled(task.id, enabled);
    onrefresh();
  }

  async function unbindParent(): Promise<void> {
    await store.setTaskParent(task.id, null);
    onrefresh();
  }

  async function bindParent(event: Event): Promise<void> {
    const select = event.currentTarget as HTMLSelectElement;
    const parentId = select.value;
    select.value = '';
    if (!parentId) return;
    await store.setTaskParent(task.id, parentId);
    onrefresh();
  }

  async function promoteStep(row: BranchChild): Promise<void> {
    if (!row.subtask) return;
    await store.promoteChecklistStep(row.ownerId, row.id, row.text);
    onrefresh();
  }

  async function toggleStep(row: BranchChild): Promise<void> {
    await store.toggleSubtask(row.ownerId, row.id);
    onrefresh();
  }

  async function removeStep(row: BranchChild): Promise<void> {
    await store.removeSubtask(row.ownerId, row.id);
    onrefresh();
  }

  async function toggleChild(row: BranchChild): Promise<void> {
    if (!row.task) return;
    await store.toggleTask(row.id);
    onrefresh();
  }

  async function toggleChildBranch(row: BranchChild): Promise<void> {
    if (!row.task) return;
    await store.setBranchEnabled(row.id, row.task.branch_enabled === false);
    onrefresh();
  }

  async function unbindChild(row: BranchChild): Promise<void> {
    await store.setTaskParent(row.id, null);
    onrefresh();
  }

  async function createChildTask(): Promise<void> {
    const title = newChildTitle.trim();
    if (!title) return;
    const created = await store.createTask({
      title,
      listId: live.listId,
      categoryIds: [...live.categoryIds],
      startAt: new Date().toISOString(),
      // 创建即挂载：父子归属与位置随创建同一次写入，不再「先建任务、后绑定」。
      parentTaskId: task.id
    });
    if (!created) return;
    newChildTitle = '';
    onrefresh();
  }

  async function createStep(): Promise<void> {
    const text = newStepText.trim();
    if (!text) return;
    await store.addSubtask(task.id, text);
    newStepText = '';
    onrefresh();
  }

  async function deleteBranch(mode: 'promote' | 'cascade'): Promise<void> {
    const ok = await store.deleteTaskBranch(task.id, mode);
    confirmDelete = false;
    if (ok) onrefresh();
  }

  async function markDefaultView(): Promise<void> {
    await store.setTaskViewDefault(task.id, view);
    onrefresh();
  }

  /**
   * 调整同一父任务下直接子项的位置：完整子任务与清单步骤共用一条序列。
   *
   * 只传目标下标，位置值（相邻中间值或批量等距重排）由 Rust 计算；
   * 浏览器演示模式由 store 在本地等距重写。
   */
  async function moveRow(parentId: string, childId: string, targetIndex: number): Promise<void> {
    await store.moveBranchChild(parentId, childId, targetIndex);
    onrefresh();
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
    <div
      class="tree-row"
      class:is-step={row.kind === 'step'}
      class:is-disabled={row.disabled}
      class:is-done={row.done}
      class:is-dragging={dragging?.childId === row.id}
      class:is-drop-target={dropTarget === row.id}
      style="--tree-depth:{depth}"
      role="treeitem"
      aria-selected="false"
      tabindex="0"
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
      onkeydown={(event) => rowKeydown(event, row, index, items.length)}
    >
      {#if depth > 0}
        <span class="tree-branch" aria-hidden="true">└</span>
      {/if}
      <button
        class="mini-check"
        class:is-checked={row.done}
        role="checkbox"
        aria-checked={row.done}
        aria-label={row.done ? `标记「${row.text}」为未完成` : `完成「${row.text}」`}
        onclick={() => (row.kind === 'step' ? toggleStep(row) : toggleChild(row))}
      ></button>

      {#if row.kind === 'step'}
        <span class="tree-text">{row.text}</span>
        <span class="tree-kind">清单步骤</span>
        <button class="tree-action" title="提升为完整子任务" onclick={() => promoteStep(row)}>
          <ArrowUpRight size="12" />
          提升
        </button>
        <button class="tree-action" title="删除该清单步骤" onclick={() => removeStep(row)}>
          <Trash2 size="12" />
        </button>
      {:else}
        <button class="tree-text is-link" title="打开该子任务详情" onclick={() => store.openTask(row.id)}>
          {row.text}
        </button>
        {#if row.task}
          <span class="tree-progress" title="启用的直接子项进度">
            {row.task.progress_done ?? 0}/{row.task.progress_total ?? 0}
          </span>
          {#if row.task.branch_enabled === false}
            <span class="tree-flag">已关闭</span>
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

    {#if view === 'graph' && row.kind === 'task' && store.branchChildrenOf(row.id).length > 0}
      {@render tree(store.branchChildrenOf(row.id), depth + 1)}
    {/if}
  {/each}
{/snippet}

<div class="tree-panel">
  <div class="tree-head">
    <span class="tree-title">子任务树 · {progress.done}/{progress.total}</span>
    <div class="tree-head-actions">
      <button
        class="tree-toggle"
        class:is-active={view === 'list'}
        title="列表视图"
        onclick={() => switchView('list')}
      >
        列表
      </button>
      <button
        class="tree-toggle"
        class:is-active={view === 'graph'}
        title="图形视图：缩进 + 连线展示层级"
        onclick={() => switchView('graph')}
      >
        图形
      </button>
      <button
        class="tree-default"
        title="把当前视图设为该任务的默认视图（其它成员打开时也用它）"
        onclick={markDefaultView}
      >
        设为默认
      </button>
    </div>
  </div>

  <div class="tree-progressbar" role="progressbar" aria-valuenow={progress.pct} aria-valuemin={0} aria-valuemax={100} aria-label="分支进度">
    <span style="width:{progress.pct}%"></span>
  </div>

  <div class="tree-parent">
    <span class="tree-label">所属任务</span>
    {#if parentPath.length > 0}
      <span class="tree-parent-path" title={parentPathText}>{parentPathText}</span>
      <button class="tree-action" title="解除归属，任务与原清单、日期、历史都保留" onclick={unbindParent}>
        <Unlink size="12" />
        解除
      </button>
    {:else}
      <span class="tree-parent-path is-root">顶层任务</span>
    {/if}
    <select class="tree-select" value="" onchange={bindParent} aria-label="选择所属任务">
      <option value="">挂到已有任务…</option>
      {#each candidates as candidate (candidate.id)}
        <option value={candidate.id}>{candidate.title}</option>
      {/each}
    </select>
  </div>

  <label class="tree-switch">
    <input
      type="checkbox"
      checked={ownEnabled}
      aria-label="启用该分支"
      onchange={(event) => toggleBranch(event.currentTarget.checked)}
    />
    启用该分支
    {#if !effectiveEnabled}
      <span class="tree-flag" title="自身或祖先被关闭：退出活动待办、进度统计与提醒">
        <Ban size="11" />
        当前不生效
      </span>
    {/if}
  </label>

  {#if rows.length === 0}
    <p class="tree-empty">还没有子项。可以加一个清单步骤，或新建完整子任务；两种子项可以混排。</p>
  {:else}
    <div class="tree-list" class:is-graph={view === 'graph'}>
      {@render tree(rows, 0)}
    </div>
  {/if}

  <div class="tree-add">
    <input
      class="tree-input"
      placeholder="新建完整子任务，回车确认"
      bind:value={newChildTitle}
      onkeydown={(event) => {
        if (event.key === 'Enter') {
          event.preventDefault();
          createChildTask();
        }
      }}
    />
    <button class="tree-add-btn" onclick={createChildTask}>＋ 完整子任务</button>
  </div>
  <div class="tree-add">
    <input
      class="tree-input"
      placeholder="新建清单步骤，回车确认"
      bind:value={newStepText}
      onkeydown={(event) => {
        if (event.key === 'Enter') {
          event.preventDefault();
          createStep();
        }
      }}
    />
    <button class="tree-add-btn" onclick={createStep}>＋ 清单步骤</button>
  </div>

  <div class="tree-delete">
    {#if !confirmDelete}
      <button class="tree-delete-btn" onclick={() => (confirmDelete = true)}>
        <Trash2 size="12" />
        删除分支…
      </button>
    {:else}
      <div class="tree-confirm">
        <span class="tree-confirm-title">
          删除「{live.title}」？直属完整子任务 {childCount} 个。
        </span>
        <button class="tree-confirm-btn" onclick={() => deleteBranch('promote')}>
          只删当前任务，提升直属子任务
        </button>
        <button class="tree-confirm-btn is-danger" onclick={() => deleteBranch('cascade')}>
          删除整个分支
        </button>
        <button class="tree-confirm-btn is-plain" onclick={() => (confirmDelete = false)}>取消</button>
      </div>
    {/if}
  </div>
</div>

<style>
  .tree-panel {
    display: flex;
    flex-direction: column;
    gap: var(--space-2);
    padding: var(--space-3) 0 0;
    border-top: 1px solid var(--color-border-2);
  }

  .tree-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: var(--space-2);
  }

  .tree-title {
    font-size: var(--text-sm);
    font-weight: var(--weight-medium);
    color: var(--color-text-2);
  }

  .tree-head-actions {
    display: flex;
    align-items: center;
    gap: 4px;
  }

  .tree-toggle,
  .tree-default {
    height: 22px;
    padding: 0 8px;
    border: 1px solid var(--color-border-2);
    border-radius: 5px;
    background: transparent;
    color: var(--color-text-3);
    font-size: var(--text-sm);
  }

  .tree-toggle.is-active {
    border-color: var(--color-primary);
    color: var(--color-primary);
  }

  .tree-default:hover,
  .tree-toggle:hover {
    color: var(--color-text-2);
    border-color: var(--color-border);
  }

  .tree-progressbar {
    height: 4px;
    border-radius: 999px;
    background: var(--color-border-2);
    overflow: hidden;
  }

  .tree-progressbar span {
    display: block;
    height: 100%;
    background: var(--color-primary);
    transition: width var(--duration-fast) var(--ease-out);
  }

  .tree-parent {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    flex-wrap: wrap;
    font-size: var(--text-sm);
  }

  .tree-label {
    color: var(--color-text-3);
    flex-shrink: 0;
  }

  .tree-parent-path {
    max-width: 46%;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    color: var(--color-text-2);
  }

  .tree-parent-path.is-root {
    color: var(--color-text-3);
  }

  .tree-select {
    height: 24px;
    max-width: 40%;
    border: 1px solid var(--color-border-2);
    border-radius: 5px;
    background: transparent;
    color: var(--color-text-2);
    font-size: var(--text-sm);
  }

  .tree-switch {
    display: flex;
    align-items: center;
    gap: 6px;
    font-size: var(--text-sm);
    color: var(--color-text-2);
  }

  .tree-list {
    display: flex;
    flex-direction: column;
    gap: 2px;
  }

  /* 图形视图：靠缩进 + 连线表达父子归属，不引入新依赖。 */
  .tree-list.is-graph .tree-row {
    border-left: 1px dashed var(--color-border);
    border-radius: 0 var(--radius-sm) var(--radius-sm) 0;
  }

  .tree-row {
    display: flex;
    align-items: center;
    gap: 6px;
    padding: 4px var(--space-2);
    padding-left: calc(var(--space-2) + var(--tree-depth, 0) * 14px);
    border-radius: var(--radius-sm);
    font-size: var(--text-base);
  }

  .tree-row:hover {
    background: var(--color-bg);
  }

  .tree-row.is-step .tree-text {
    color: var(--color-text-2);
  }

  .tree-row.is-done .tree-text {
    text-decoration: line-through;
    color: var(--color-text-3);
  }

  .tree-row.is-disabled {
    opacity: 0.6;
  }

  .tree-branch {
    color: var(--color-border);
    font-size: var(--text-sm);
  }

  .tree-text {
    flex: 1;
    min-width: 0;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    border: none;
    background: transparent;
    color: inherit;
    font: inherit;
    text-align: left;
  }

  .tree-text.is-link {
    cursor: pointer;
  }

  .tree-text.is-link:hover {
    color: var(--color-primary);
  }

  .tree-kind,
  .tree-progress,
  .tree-flag {
    flex-shrink: 0;
    font-size: var(--text-sm);
    color: var(--color-text-3);
  }

  .tree-flag {
    display: inline-flex;
    align-items: center;
    gap: 3px;
    color: var(--color-warn, #b45309);
  }

  .tree-action {
    flex-shrink: 0;
    display: inline-flex;
    align-items: center;
    gap: 3px;
    padding: 2px 6px;
    border: none;
    border-radius: 4px;
    background: transparent;
    color: var(--color-text-3);
    font-size: var(--text-sm);
    opacity: 0;
    transition: opacity var(--duration-fast) var(--ease-out);
  }

  .tree-row:hover .tree-action,
  .tree-action:focus-visible {
    opacity: 1;
  }

  .tree-action:hover {
    background: var(--color-border-2);
    color: var(--color-text-2);
  }

  /* 排序用拖拽表达：抽屉只有 320px 宽，行内再塞按钮会把标题压得看不见。 */
  .tree-row.is-dragging {
    opacity: 0.45;
  }

  .tree-row.is-drop-target {
    outline: 1px dashed var(--color-primary);
    outline-offset: -1px;
  }

  .tree-row:focus-visible {
    outline: 1px solid var(--color-primary);
    outline-offset: -1px;
  }

  .tree-empty {
    margin: 0;
    padding: var(--space-2) 0;
    color: var(--color-text-3);
    font-size: var(--text-sm);
  }

  .tree-add {
    display: flex;
    align-items: center;
    gap: var(--space-2);
  }

  .tree-input {
    flex: 1;
    min-width: 0;
    height: 26px;
    padding: 0 var(--space-2);
    border: 1px solid transparent;
    border-radius: var(--radius-sm);
    background: var(--color-border-2);
    color: var(--color-text);
    font-size: var(--text-sm);
  }

  .tree-input:focus {
    outline: none;
    border-color: var(--color-primary);
    background: var(--color-card);
  }

  .tree-add-btn {
    flex-shrink: 0;
    height: 26px;
    padding: 0 8px;
    border: none;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text-3);
    font-size: var(--text-sm);
  }

  .tree-add-btn:hover {
    background: var(--color-border-2);
    color: var(--color-text-2);
  }

  .tree-delete {
    display: flex;
    justify-content: flex-start;
  }

  .tree-delete-btn {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    padding: 4px 8px;
    border: none;
    border-radius: 4px;
    background: transparent;
    color: var(--color-text-3);
    font-size: var(--text-sm);
  }

  .tree-delete-btn:hover {
    color: var(--color-danger, #dc2626);
    background: var(--color-border-2);
  }

  .tree-confirm {
    display: flex;
    flex-direction: column;
    gap: 6px;
    width: 100%;
    padding: var(--space-2);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-bg);
  }

  .tree-confirm-title {
    font-size: var(--text-sm);
    color: var(--color-text-2);
  }

  .tree-confirm-btn {
    text-align: left;
    padding: 5px 8px;
    border: 1px solid var(--color-border-2);
    border-radius: 5px;
    background: var(--color-card);
    color: var(--color-text-2);
    font-size: var(--text-sm);
  }

  .tree-confirm-btn:hover {
    border-color: var(--color-border);
  }

  .tree-confirm-btn.is-danger {
    color: var(--color-danger, #dc2626);
    border-color: var(--color-danger, #dc2626);
  }

  .tree-confirm-btn.is-plain {
    border-color: transparent;
    color: var(--color-text-3);
  }
</style>
