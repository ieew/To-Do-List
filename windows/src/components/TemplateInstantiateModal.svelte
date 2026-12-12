<script lang="ts">
  import { AlertTriangle, CheckSquare, Copy, GitBranch, Layers, Loader2, X } from 'lucide-svelte';
  import TemplateEditor from './TemplateEditor.svelte';
  import { ipc, isTauri } from '../lib/ipc';
  import { store } from '../lib/store.svelte';
  import { taskListOptions } from '../lib/task-options';
  import {
    templateErrorMessage,
    templatePreviewRows,
    templateRootTitle,
    templateSummaryLabel,
    validateTemplateForm
  } from '../lib/templates';
  import type { Priority, TemplateSummary } from '../lib/types';

  /**
   * 「从模板新建」对话框。
   *
   * 模板住在服务端：这里只负责选模板、填覆盖项（标题 / 清单 / 优先级 / 跳过节点），
   * 然后调用一条命令让服务端原子实例化整棵树；Rust 侧会随后拉取一次并刷新投影。
   * 组件本身不碰数据库与网络细节。
   */
  interface Props {
    onClose: () => void;
  }

  let { onClose }: Props = $props();

  let templates = $state<TemplateSummary[]>([]);
  let loading = $state(false);
  let submitting = $state(false);
  let errorText = $state<string | null>(null);
  let copying = $state(false);
  let selectedId = $state('');
  let listId = $state('');
  let title = $state('');
  let priority = $state<Priority | ''>('');
  let skipIds = $state<string[]>([]);
  let disabledIds = $state<string[]>([]);
  let enabledIds = $state<string[]>([]);
  let notes = $state('');
  let activate = $state(true);
  let editor = $state<{ source: TemplateSummary | null; copy: boolean } | null>(null);
  const canEditTemplates = $derived(isTauri && store.isSignedIn &&
    store.members.some((member) => member.id === store.currentUserId && member.role !== 'viewer'));

  const listOptions = $derived(taskListOptions(store.lists));
  const selected = $derived(templates.find((item) => item.id === selectedId) ?? null);
  const rootTitle = $derived(selected ? templateRootTitle(selected.definition) : '');
  const rows = $derived(templatePreviewRows(selected?.definition, skipIds, disabledIds, activate, enabledIds));
  const included = $derived(rows.filter((row) => !row.omitted));
  const taskCount = $derived(included.filter((row) => row.kind === 'task').length);

  // 只在打开时读一次模板列表：用非响应式的开关防止 effect 自身赋值造成的重入。
  let opened = false;
  $effect(() => {
    if (opened) return;
    opened = true;
    void load();
  });

  /**
   * 读取模板列表。
   *
   * `preferredId` 用于「复制 / 保存后选中新模板」：列表按修订号倒序，
   * 新模板的修订号是 1，不显式指定就会停在第 0 项，用户看不到刚建的副本。
   */
  async function load(preferredId?: string): Promise<void> {
    if (!isTauri) {
      errorText = '浏览器预览不连接服务端，从模板新建需要桌面端登录后使用。';
      return;
    }
    if (!store.isSignedIn) {
      errorText = '请先在设置中登录云端账户（auth_required）';
      return;
    }
    loading = true;
    errorText = null;
    try {
      const result = await ipc.templateList();
      templates = result.templates ?? [];
      // 优先选中调用方指定的模板；否则保留当前选择；都不在时退回第一项。
      selectedId = [preferredId, selectedId].find(
        (id) => !!id && templates.some((item) => item.id === id)
      ) ?? templates[0]?.id ?? '';
      // 默认落到当前工作清单：用户多半就是想在现在这个清单里生成。
      if (!listId) {
        listId =
          listOptions.find((list) => list.id === store.activeListId)?.id ?? listOptions[0]?.id ?? '';
      }
    } catch (error) {
      errorText = templateErrorMessage(error);
      templates = [];
    } finally {
      loading = false;
    }
  }

  /**
   * 复制当前模板：服务端原子复制定义与名称（**不**复制引用它的重演计划）。
   *
   * 复制只写服务端 op，没有任何本地投影变化，所以这里只重新读一次列表并
   * 选中新副本；覆盖项留在原处——副本的节点 ID 与源模板一致，仍然成立。
   */
  async function copySelected(): Promise<void> {
    if (!selected || copying) return;
    copying = true;
    errorText = null;
    try {
      const result = await ipc.templateCopy(selected.id);
      await load(result.templateId);
      const name = templates.find((item) => item.id === result.templateId)?.name;
      const label = name ? `「${name}」` : '副本';
      store.showToast(result.created ? `已复制为${label}` : `${label}已存在（重复提交）`);
    } catch (error) {
      errorText = templateErrorMessage(error);
    } finally {
      copying = false;
    }
  }

  /** 换模板时清掉与上一个模板绑定的覆盖项，避免把别处的节点 ID 发上去。 */
  function selectTemplate(event: Event): void {
    const value = (event.currentTarget as HTMLSelectElement).value;
    if (value === selectedId) return;
    selectedId = value;
    title = '';
    skipIds = [];
    disabledIds = [];
    enabledIds = [];
    priority = '';
    notes = '';
    activate = true;
  }

  function toggleSkip(nodeId: string, checked: boolean): void {
    skipIds = checked ? [...skipIds, nodeId] : skipIds.filter((id) => id !== nodeId);
  }

  function toggleDisabled(nodeId: string, checked: boolean): void {
    disabledIds = checked ? [...disabledIds, nodeId] : disabledIds.filter((id) => id !== nodeId);
  }

  function toggleEnabled(nodeId: string, checked: boolean): void {
    enabledIds = checked ? [...enabledIds, nodeId] : enabledIds.filter((id) => id !== nodeId);
  }

  function close(): void {
    if (submitting || editor) return;
    onClose();
  }

  async function submit(): Promise<void> {
    if (submitting) return;
    const form = {
      templateId: selectedId,
      listId,
      title,
      priority,
      skipNodeIds: skipIds,
      activate
    };
    const invalid = validateTemplateForm(form);
    if (invalid) {
      store.showToast(invalid, 'error');
      return;
    }
    submitting = true;
    errorText = null;
    try {
      const result = await ipc.templateInstantiate({
        templateId: selectedId,
        listId,
        title,
        // 留空表示沿用模板：传 null 而不是空串，覆盖项里就不会出现空标题。
        priority: priority || null,
        notes: notes.trim() || null,
        skipNodeIds: skipIds,
        deactivateNodeIds: disabledIds.filter((id) => included.some((row) => row.id === id)),
        activateNodeIds: enabledIds.filter((id) => included.some((row) => row.id === id)),
        activate
      });
      await store.refresh();
      const created = result.created ? `已生成 ${result.taskCount} 个任务` : '这棵树已存在（重复提交）';
      store.showToast(created);
      if (result.rootTaskId) store.openTask(result.rootTaskId);
      onClose();
    } catch (error) {
      errorText = templateErrorMessage(error);
    } finally {
      submitting = false;
    }
  }

</script>

<div
  class="modal-backdrop"
  role="presentation"
  onclick={(event) => event.target === event.currentTarget && close()}
>
  <div class="modal" class:editing={!!editor} role="dialog" aria-modal="true" aria-labelledby="template-title">
    <div class="modal-head">
      <div class="modal-title">
        <span class="modal-icon"><Layers size="14" /></span>
        <h3 id="template-title">{editor ? (editor.source && !editor.copy ? '编辑模板' : '新建模板') : '从模板新建'}</h3>
      </div>
      <button class="icon-button" aria-label="关闭" onclick={close} disabled={!!editor || submitting}><X size="15" /></button>
    </div>

    <div class="modal-body">
      {#if editor}
        <TemplateEditor workspaceId={store.activeWorkspaceId} source={editor.source} copy={editor.copy}
          onCancel={() => { editor = null; void load(); }}
          onSaved={(id) => {
            editor = null;
            selectedId = id;
            title = '';
            priority = '';
            notes = '';
            skipIds = [];
            enabledIds = [];
            disabledIds = [];
            activate = true;
            store.showToast('已保存模板');
            void load();
          }} />
      {:else}
      {#if canEditTemplates}
        <div class="template-actions">
          <button class="btn" onclick={() => (editor = { source: null, copy: false })}>新建模板</button>
          {#if selected}
            <button class="btn" onclick={() => (editor = { source: selected, copy: false })}>编辑模板</button>
            <button
              class="btn"
              title="在服务端直接复制模板定义与名称；引用它的重演计划不会被复制"
              disabled={copying || submitting}
              onclick={copySelected}
            >
              {#if copying}<Loader2 size={13} /> 正在复制…{:else}<Copy size={13} /> 复制此模板{/if}
            </button>
            <button
              class="btn"
              title="打开编辑器并预填当前模板内容，保存后另存为新模板"
              onclick={() => (editor = { source: selected, copy: true })}
            >
              以此为基础新建
            </button>
          {/if}
        </div>
      {/if}
      {#if loading}
        <div class="notice" role="status"><Loader2 size={13} /> 正在读取模板…</div>
      {/if}

      {#if errorText}
        <div class="notice error" role="alert"><AlertTriangle size={13} /> {errorText}</div>
      {/if}

      {#if !loading && !templates.length && isTauri && store.isSignedIn}
        {#if !errorText}<div class="notice">此工作区还没有任务模板。</div>{/if}
        <button class="btn" onclick={() => void load()}>重新读取</button>
      {/if}

      {#if templates.length > 0}
      <fieldset disabled={submitting}>
        <label class="form-row">
          <span class="form-label">模板</span>
          <select class="field-select" value={selectedId} onchange={selectTemplate} aria-label="模板">
            {#each templates as template (template.id)}
              <option value={template.id}>{templateSummaryLabel(template)}</option>
            {/each}
          </select>
        </label>

        <label class="form-row">
          <span class="form-label">标题（留空沿用模板）</span>
          <input
            class="field-input"
            placeholder={rootTitle || '根任务标题'}
            bind:value={title}
          />
        </label>

        <div class="form-grid">
          <label class="form-row">
            <span class="form-label">放入清单</span>
            <select class="field-select" bind:value={listId} aria-label="放入清单">
              {#each listOptions as list (list.id)}
                <option value={list.id}>{list.name}</option>
              {/each}
            </select>
          </label>

          <label class="form-row">
            <span class="form-label">优先级（留空沿用模板）</span>
            <select class="field-select" bind:value={priority} aria-label="优先级">
              <option value="">沿用模板</option>
              <option value="high">高</option>
              <option value="mid">中</option>
              <option value="low">低</option>
            </select>
          </label>
        </div>

        <label class="form-row">
          <span class="form-label">备注</span>
          <textarea class="field-input" rows={2} maxlength={20000}
            placeholder="留空沿用模板备注" bind:value={notes}></textarea>
        </label>

        <div class="preview-heading">
          <strong>任务树预览</strong>
          <span>{taskCount} 项任务 · {included.length - taskCount} 个步骤</span>
        </div>
        <div class="node-list">
          {#each rows as row (row.id)}
            <div class="node-row" class:is-omitted={row.omitted}
              style="--node-depth:{Math.min(row.depth, 4)}">
              <div class="node-heading">
                {#if row.kind === 'task'}<GitBranch size={14} />{:else}<CheckSquare size={14} />{/if}
                <span class="node-title">{row.depth === 0 && title.trim() ? title.trim() : row.title}</span>
                {#if row.omitted}
                  <span class="node-state">{row.parentOmitted ? '随上级省略' : '不生成'}</span>
                {:else if row.kind === 'task' && row.ownInactive}
                  <span class="node-state">生成后关闭</span>
                {:else if row.parentInactive}
                  <span class="node-state">随上级暂停</span>
                {/if}
              </div>
              {#if row.depth > 0 && !row.parentOmitted}
                <div class="node-options">
                  <label>
                    <input type="checkbox" checked={!row.omitted}
                      aria-label={`生成「${row.title}」`}
                      onchange={(event) => toggleSkip(row.id, !event.currentTarget.checked)} /> 生成
                  </label>
                  {#if row.kind === 'task' && row.enabled && !row.omitted && activate}
                    <label>
                      <input type="checkbox" checked={disabledIds.includes(row.id)}
                        aria-label={`先关闭「${row.title}」`}
                        onchange={(event) => toggleDisabled(row.id, event.currentTarget.checked)} /> 先关闭
                    </label>
                  {:else if row.kind === 'task' && !row.omitted && activate}
                    <label>
                      <input type="checkbox" checked={enabledIds.includes(row.id)}
                        aria-label={`启用「${row.title}」`}
                        onchange={(event) => toggleEnabled(row.id, event.currentTarget.checked)} /> 启用
                    </label>
                  {/if}
                </div>
              {/if}
            </div>
          {/each}
        </div>
        <label class="form-row inline-row">
          <input type="checkbox" bind:checked={activate} />
          <span>应用分支启停设置</span>
        </label>
      </fieldset>
      {/if}
      {/if}
    </div>

    {#if !editor}
    <div class="modal-foot">
      <button class="btn" onclick={close} disabled={submitting}>取消</button>
      <button
        class="btn btn-primary"
        onclick={submit}
        disabled={submitting || loading || !selectedId || !listId || taskCount === 0}
      >
        {#if submitting}<Loader2 size={13} /> 正在生成…{:else}<Layers size={13} /> 生成任务{/if}
      </button>
    </div>
    {/if}
  </div>
</div>

<style>
  .modal-backdrop {
    position: absolute;
    inset: 0;
    z-index: var(--z-modal);
    display: flex;
    align-items: center;
    justify-content: center;
    padding: var(--space-6);
    background: rgba(15, 23, 42, 0.42);
    backdrop-filter: blur(2px);
  }

  .modal {
    display: flex;
    flex-direction: column;
    width: 480px;
    max-width: 100%;
    max-height: 100%;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    background: var(--color-card);
    box-shadow: var(--shadow-xl);
    overflow: hidden;
  }

  .modal.editing { width: 760px; }
  .template-actions {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space-2);
  }

  .modal-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: var(--space-2);
    padding: var(--space-4) var(--space-5) 0;
  }

  .modal-title {
    display: flex;
    align-items: center;
    gap: var(--space-2);
  }

  .modal-title h3 {
    margin: 0;
    font-size: var(--text-base);
  }

  .modal-icon {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: 22px;
    height: 22px;
    border-radius: var(--radius-sm);
    background: var(--color-primary-50);
    color: var(--color-primary);
  }

  .modal-body {
    display: flex;
    flex-direction: column;
    gap: var(--space-3);
    padding: var(--space-4) var(--space-5);
    overflow-y: auto;
  }

  .modal-foot {
    display: flex;
    justify-content: flex-end;
    gap: var(--space-2);
    padding: var(--space-3) var(--space-5) var(--space-4);
    border-top: 1px solid var(--color-border);
  }

  .form-row {
    display: flex;
    flex-direction: column;
    gap: 5px;
    min-width: 0;
  }

  .inline-row {
    flex-direction: row;
    align-items: center;
    gap: var(--space-2);
    font-size: var(--text-sm);
    color: var(--color-text-2);
  }

  .form-label {
    font-size: var(--text-sm);
    font-weight: var(--weight-medium);
    color: var(--color-text-3);
  }

  .form-grid {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: var(--space-3);
  }

  .node-list {
    display: flex;
    flex-direction: column;
    gap: 4px;
    max-height: 180px;
    overflow-y: auto;
    padding: 6px 8px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
  }

  .notice {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    padding: 6px 9px;
    border-radius: var(--radius-sm);
    background: var(--color-border-2);
    color: var(--color-text-2);
    font-size: var(--text-sm);
  }

  .notice.error {
    background: color-mix(in srgb, var(--color-danger) 12%, transparent);
    color: var(--color-danger);
  }

  fieldset {
    display: grid;
    gap: var(--space-3);
    border: 0;
    padding: 0;
    margin: 0;
    min-width: 0;
  }

  textarea.field-input { height: auto; resize: vertical; }
  .preview-heading, .node-heading, .node-options, .node-options label {
    display: flex;
    align-items: center;
    gap: var(--space-2);
  }

  .preview-heading { justify-content: space-between; }
  .preview-heading span, .node-state, .node-options {
    font-size: var(--text-sm);
    color: var(--color-text-2);
  }

  .node-row {
    display: grid;
    gap: var(--space-1);
    padding-block: var(--space-2);
    padding-left: calc(var(--space-2) * var(--node-depth));
  }

  .node-title { min-width: 0; overflow-wrap: anywhere; flex: 1; }
  .node-state { flex-shrink: 0; }
  .node-options { padding-left: var(--space-4); }
  .is-omitted .node-title { text-decoration: line-through; color: var(--color-text-2); }
</style>
