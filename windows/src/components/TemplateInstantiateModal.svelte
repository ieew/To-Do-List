<script lang="ts">
  import { AlertTriangle, Layers, Loader2, X } from 'lucide-svelte';
  import { ipc, isTauri } from '../lib/ipc';
  import { store } from '../lib/store.svelte';
  import { taskListOptions } from '../lib/task-options';
  import {
    skippableNodeOptions,
    templateErrorMessage,
    templateOverrides,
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
  let selectedId = $state('');
  let listId = $state('');
  let title = $state('');
  let priority = $state<Priority | ''>('');
  let skipIds = $state<string[]>([]);
  let activate = $state(true);

  const listOptions = $derived(taskListOptions(store.lists));
  const selected = $derived(templates.find((item) => item.id === selectedId) ?? null);
  const rootTitle = $derived(selected ? templateRootTitle(selected.definition) : '');
  const nodeOptions = $derived(selected ? skippableNodeOptions(selected.definition) : []);

  // 只在打开时读一次模板列表：用非响应式的开关防止 effect 自身赋值造成的重入。
  let opened = false;
  $effect(() => {
    if (opened) return;
    opened = true;
    void load();
  });

  async function load(): Promise<void> {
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
      if (templates.length > 0 && !templates.some((item) => item.id === selectedId)) {
        selectedId = templates[0].id;
      }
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

  /** 换模板时清掉与上一个模板绑定的覆盖项，避免把别处的节点 ID 发上去。 */
  function selectTemplate(event: Event): void {
    const value = (event.currentTarget as HTMLSelectElement).value;
    if (value === selectedId) return;
    selectedId = value;
    title = '';
    skipIds = [];
  }

  function toggleSkip(nodeId: string, checked: boolean): void {
    skipIds = checked ? [...skipIds, nodeId] : skipIds.filter((id) => id !== nodeId);
  }

  function close(): void {
    if (submitting) return;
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
        skipNodeIds: skipIds,
        activate
      });
      await store.refresh();
      const created = result.created ? `已生成 ${result.taskCount} 个任务` : '这棵树已存在（重复提交）';
      store.showToast(created);
      if (result.rootTaskId) store.openTask(result.rootTaskId);
      onClose();
    } catch (error) {
      errorText = templateErrorMessage(error);
      store.showToast(errorText, 'error');
    } finally {
      submitting = false;
    }
  }

  /** 覆盖项预览：让用户看到这次实例化真正会发出去的覆盖参数。 */
  const overridesPreview = $derived(
    templateOverrides({ templateId: selectedId, listId, title, priority, skipNodeIds: skipIds, activate })
  );
</script>

<div
  class="modal-backdrop"
  role="presentation"
  onclick={(event) => event.target === event.currentTarget && close()}
>
  <div class="modal" role="dialog" aria-modal="true" aria-labelledby="template-title">
    <div class="modal-head">
      <div class="modal-title">
        <span class="modal-icon"><Layers size="14" /></span>
        <h3 id="template-title">从模板新建</h3>
      </div>
      <button class="icon-button" aria-label="关闭" onclick={close}><X size="15" /></button>
    </div>

    <div class="modal-body">
      {#if loading}
        <div class="notice"><Loader2 size={13} /> 正在读取模板…</div>
      {/if}

      {#if errorText}
        <div class="notice error"><AlertTriangle size={13} /> {errorText}</div>
      {/if}

      {#if templates.length > 0}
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

        <label class="form-row inline-row">
          <input type="checkbox" bind:checked={activate} />
          <span>生成时直接启用分支（取消勾选则整棵树的完整子任务先关闭）</span>
        </label>

        {#if nodeOptions.length > 0}
          <div class="form-row">
            <span class="form-label">本次不生成的节点（连同其子树）</span>
            <div class="node-list">
              {#each nodeOptions as node (node.id)}
                <label class="node-row" title={node.title}>
                  <input
                    type="checkbox"
                    checked={skipIds.includes(node.id)}
                    onchange={(event) => toggleSkip(node.id, (event.currentTarget as HTMLInputElement).checked)}
                  />
                  <span class="node-title">{'\u3000'.repeat(Math.max(0, node.depth - 1))}{node.title}</span>
                </label>
              {/each}
            </div>
          </div>
        {/if}

        <div class="preview mono">
          覆盖项：{JSON.stringify(overridesPreview)}
        </div>
      {/if}
    </div>

    <div class="modal-foot">
      <button class="btn" onclick={close} disabled={submitting}>取消</button>
      <button
        class="btn btn-primary"
        onclick={submit}
        disabled={submitting || loading || !selectedId || !listId}
      >
        {#if submitting}<Loader2 size={13} /> 正在生成…{:else}<Layers size={13} /> 新建任务树{/if}
      </button>
    </div>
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

  .node-row {
    display: flex;
    align-items: center;
    gap: 6px;
    font-size: var(--text-sm);
    color: var(--color-text-2);
  }

  .node-title {
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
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

  .preview {
    font-size: var(--text-sm);
    color: var(--color-text-3);
    word-break: break-all;
  }

  .mono {
    font-family: var(--font-mono, ui-monospace, SFMono-Regular, Menlo, monospace);
  }
</style>
