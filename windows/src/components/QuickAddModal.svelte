<script lang="ts">
  import { Plus, X } from 'lucide-svelte';
  import { errorMessage } from '../lib/ipc';
  import { stickyWindowDrag } from '../lib/sticky-drag';
  import { store } from '../lib/store.svelte';
  import { taskCategorySelection } from '../lib/task-options';
  import { creationParentOptions } from '../lib/task-tree';
  import type { Priority } from '../lib/types';
  import { defaultDueAt, defaultStartAt } from '../lib/utils';
  import { saveTaskAttachments, type LocalTaskAttachment } from '../lib/task-attachments';
  import TaskAttachments from './TaskAttachments.svelte';
  import DateTimePicker from './DateTimePicker.svelte';

  interface Props {
    onClose?: () => void | Promise<void>;
    transparentBackdrop?: boolean;
  }

  let { onClose, transparentBackdrop = false }: Props = $props();
  let title = $state('');
  /** 新建时直接挂到哪个复杂任务下；空串表示顶层任务。 */
  let parentTaskId = $state('');
  let notes = $state('');
  let listId = $state('');
  let categories = $state<string[]>([]);
  let tagIds = $state<string[]>([]);
  let priority = $state<Priority>('mid');
  let start = $state<string | null>(null);
  let due = $state<string | null>(null);
  let remind = $state<string | null>(null);
  let remindTouched = $state(false);
  let titleInput = $state<HTMLInputElement | null>(null);
  let lastOpen = false;
  let attachments = $state<LocalTaskAttachment[]>([]);
  let submitting = $state(false);
  let pasting = $state(false);
  let createdId = $state<string | null>(null);

  $effect(() => {
    if (store.quickAddOpen === lastOpen) return;
    lastOpen = store.quickAddOpen;
    if (store.quickAddOpen) {
      title = '';
      parentTaskId = '';
      attachments = [];
      createdId = null;
      notes = '';
      categories = taskCategorySelection(store.lists, [], store.activeListId);
      listId = categories[0] ?? '';
      tagIds = [];
      priority = store.settings.defaultPriority;
      start = defaultStartAt();
      due = defaultDueAt();
      remind = null;
      remindTouched = false;
      setTimeout(() => titleInput?.focus(), 30);
    }
  });

  const priorities: { value: Priority; label: string }[] = [
    { value: 'high', label: '高' },
    { value: 'mid', label: '中' },
    { value: 'low', label: '低' }
  ];

  function close(): void {
    if (submitting || pasting) return;
    store.quickAddOpen = false;
    void Promise.resolve(onClose?.()).catch((error) => {
      store.showToast(errorMessage(error), 'error');
    });
  }

  function setStart(iso: string | null): void {
    start = iso;
    syncRemindWithStart();
  }

  /** 勾选后默认用开始时间做提醒；取消勾选即清空。 */
  function toggleRemind(enabled: boolean): void {
    remind = enabled ? start ?? defaultStartAt() : null;
    remindTouched = false;
  }

  function setRemind(iso: string | null): void {
    remind = iso;
    remindTouched = true;
  }

  /** 用户手动改过提醒后，就不再跟着开始时间平移。 */
  function syncRemindWithStart(): void {
    if (remind != null && !remindTouched) remind = start ?? defaultStartAt();
  }

  async function submit(): Promise<void> {
    if (submitting || pasting) return;
    if (!createdId && !title.trim()) {
      store.showToast('先写一个任务标题', 'error');
      return;
    }
    submitting = true;
    try {
      if (!createdId) {
        const task = await store.createTask({
          title,
          notes: notes.trim(),
          priority,
          listId: categories[0] ?? listId,
          categoryIds: categories,
          tagIds,
          startAt: start,
          dueAt: due,
          remindAt: remind,
          parentTaskId: parentTaskId || null,
          source: 'human'
        });
        if (!task) return;
        createdId = task.id;
      }
      if (attachments.length) await saveTaskAttachments(createdId, attachments);
    } catch (error) {
      store.showToast(createdId ? `任务已创建，但附件保存失败，可重试：${errorMessage(error)}` : errorMessage(error), 'error');
      return;
    } finally {
      submitting = false;
    }
    store.showToast('已创建任务');
    close();
  }

  function addTag(event: Event): void {
    const select = event.currentTarget as HTMLSelectElement;
    if (select.value && !tagIds.includes(select.value)) {
      tagIds = [...tagIds, select.value];
    }
    select.value = '';
  }

  function removeTag(tagId: string): void {
    tagIds = tagIds.filter((id) => id !== tagId);
  }

  const unusedCategories = $derived(
    store.categoryTags.filter((category) => !categories.includes(category.id))
  );

  /** 新建入口的父任务候选：列出全部存活任务，用缩进表示层级。 */
  const parentOptions = $derived(creationParentOptions(store.tasks));

  function addCategory(event: Event): void {
    const select = event.currentTarget as HTMLSelectElement;
    if (select.value && !categories.includes(select.value)) {
      categories = [...categories, select.value];
    }
    select.value = '';
  }

  function removeCategory(categoryId: string): void {
    if (categories.length <= 1) {
      store.showToast('任务至少需要一个分类', 'error');
      return;
    }
    categories = categories.filter((id) => id !== categoryId);
  }

  function handleKeydown(event: KeyboardEvent): void {
    if (!store.quickAddOpen) return;
    // 备注是多行输入，回车换行不该触发创建
    if (event.isComposing || event.target instanceof HTMLTextAreaElement ||
        (event.target instanceof Element && event.target.closest('button, select, [data-task-attachments]'))) return;
    if (event.key === 'Enter' && !event.shiftKey) {
      event.preventDefault();
      submit();
    }
  }
</script>

<svelte:window onkeydown={handleKeydown} />

{#if store.quickAddOpen}
  <div
    class="modal-backdrop"
    class:transparent={transparentBackdrop}
    role="presentation"
    onclick={(event) => event.target === event.currentTarget && close()}
  >
    <div
      class="modal"
      class:window-sized={transparentBackdrop}
      role="dialog"
      aria-modal="true"
      aria-labelledby="quick-add-title"
    >
      <div class="modal-head" use:stickyWindowDrag={transparentBackdrop}>
        <div class="modal-title">
          <span class="modal-icon"><Plus size="14" /></span>
          <h3 id="quick-add-title">新建任务</h3>
        </div>
        <button class="icon-button" aria-label="关闭" onclick={close}><X size="15" /></button>
      </div>

      <div class="modal-body">
        <label class="form-row">
          <span class="form-label">标题</span>
          <input
            class="field-input"
            placeholder="要做什么？"
            bind:value={title}
            bind:this={titleInput}
          />
        </label>

        <label class="form-row">
          <span class="form-label">所属任务</span>
          <select class="field-select" bind:value={parentTaskId} aria-label="所属任务">
            <option value="">顶层任务</option>
            {#each parentOptions as option (option.id)}
              <option value={option.id}>{option.label}</option>
            {/each}
          </select>
        </label>

        <div class="form-grid">
          <div class="form-row category-row">
            <span class="form-label">分类</span>
            <div class="category-picker">
              {#each categories as categoryId (categoryId)}
                <span class="category-chip">
                  <span
                    class="category-dot"
                    style="background:{store.tagById(categoryId)?.color ?? '#3B82F6'}"
                  ></span>
                  {store.tagName(categoryId)}
                  <button
                    class="chip-remove"
                    type="button"
                    aria-label="移除分类 {store.tagName(categoryId)}"
                    onclick={() => removeCategory(categoryId)}
                  >
                    <X size="9" />
                  </button>
                </span>
              {/each}
              {#if unusedCategories.length}
                <select class="chip-add" value="" onchange={addCategory} aria-label="添加分类">
                  <option value="">＋ 分类</option>
                  {#each unusedCategories as category (category.id)}
                    <option value={category.id}>{category.name}</option>
                  {/each}
                </select>
              {/if}
            </div>
          </div>

          <div class="form-row">
            <span class="form-label">开始</span>
            <DateTimePicker value={start} onchange={setStart} />
          </div>

          <div class="form-row">
            <span class="form-label">截止</span>
            <DateTimePicker value={due} onchange={(iso) => (due = iso)} />
          </div>

          <div class="form-row">
            <span class="form-label">提醒</span>
            <div class="remind-field">
              <DateTimePicker
                value={remind}
                onchange={setRemind}
                placeholder="不提醒"
                allowClear={false}
              />
              <input
                class="remind-checkbox"
                type="checkbox"
                checked={remind != null}
                aria-label="设置提醒"
                onchange={(event) => toggleRemind(event.currentTarget.checked)}
              />
            </div>
          </div>
        </div>

        <div class="form-grid preference-grid">
          <div class="form-row">
            <span class="form-label">优先级</span>
            <div class="segmented">
              {#each priorities as item (item.value)}
                <button class:is-active={priority === item.value} onclick={() => (priority = item.value)}>
                  <span class="priority-dot {item.value}"></span>
                  {item.label}
                </button>
              {/each}
            </div>
          </div>

          <div class="form-row">
            <span class="form-label">标签</span>
            <div class="tag-picker">
              {#each tagIds as tagId (tagId)}
                {@const tag = store.userTags.find((item) => item.id === tagId)}
                {#if tag}
                  <span class="tag-chip" style="--tag-bg:{tag.bg};--tag-fg:{tag.fg}">
                    <span class="tag-dot"></span>
                    {tag.name}
                    <button
                      class="tag-remove"
                      aria-label="移除标签 {tag.name}"
                      onclick={() => removeTag(tagId)}
                    ><X size="9" /></button>
                  </span>
                {/if}
              {/each}
              {#if store.userTags.some((tag) => !tagIds.includes(tag.id))}
                <select class="field-select tag-add-select" value="" onchange={addTag} aria-label="添加标签">
                  <option value="">＋ 添加标签</option>
                  {#each store.userTags.filter((tag) => !tagIds.includes(tag.id)) as tag (tag.id)}
                    <option value={tag.id}>{tag.name}</option>
                  {/each}
                </select>
              {:else if tagIds.length === 0}
                <span class="no-tags">暂无可用标签</span>
              {/if}
            </div>
          </div>
        </div>

        <label class="form-row notes-row">
          <span class="form-label">备注</span>
          <textarea
            class="field-textarea"
            placeholder="补充说明（可选）"
            bind:value={notes}
          ></textarea>
        </label>
        <TaskAttachments bind:items={attachments} bind:pasting disabled={submitting} />
      </div>

      <div class="modal-actions">
        <button class="btn" onclick={close}>取消</button>
        <button class="btn btn-primary" disabled={submitting || pasting} onclick={submit}>
          <Plus size="14" />
          {createdId ? '重试保存附件' : '创建任务'}
        </button>
      </div>
    </div>
  </div>
{/if}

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
    animation: fade-in var(--duration-base) var(--ease-standard);
  }

  .modal-backdrop.transparent {
    background: transparent;
    backdrop-filter: none;
    animation: none;
    padding: 0;
  }

  .modal {
    display: flex;
    flex-direction: column;
    max-height: 100%;
    width: 440px;
    max-width: 100%;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    background: var(--color-card);
    box-shadow: var(--shadow-xl);
    overflow: hidden;
    animation: pop-in var(--duration-base) var(--ease-standard);
  }

  .modal.window-sized {
    display: flex;
    flex-direction: column;
    width: 100%;
    height: 100%;
    max-width: none;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    box-shadow: none;
  }

  .modal-body {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
  }

  .modal-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: var(--space-2);
    padding: var(--space-4) var(--space-5) 0;
  }

  .modal.window-sized .modal-head {
    cursor: grab;
    user-select: none;
  }

  .modal.window-sized .modal-head:active {
    cursor: grabbing;
  }

  .modal-title {
    display: flex;
    align-items: center;
    gap: var(--space-2);
  }

  .modal-icon {
    width: 26px;
    height: 26px;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    border-radius: var(--radius-sm);
    background: var(--color-primary-50);
    color: var(--color-primary);
  }

  .modal-title h3 {
    margin: 0;
    font-size: var(--text-lg);
    font-weight: var(--weight-semibold);
  }

  .modal-body {
    display: flex;
    flex-direction: column;
    gap: var(--space-3);
    padding: var(--space-4) var(--space-5) var(--space-5);
  }

  .form-row {
    display: flex;
    flex-direction: column;
    gap: 5px;
    min-width: 0;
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

  /* 分类：系统级分类标签（由清单派生），可多选但至少保留一个 */
  .category-row {
    grid-column: 1 / -1;
  }

  .category-picker {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 6px;
    min-height: 34px;
    padding: 6px 8px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-card);
  }

  .category-chip {
    display: inline-flex;
    align-items: center;
    gap: 5px;
    height: 22px;
    padding: 0 8px;
    border-radius: var(--radius-full);
    background: var(--color-primary-50);
    color: var(--color-primary);
    font-size: var(--text-sm);
    white-space: nowrap;
  }

  .category-dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
  }

  .chip-remove {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: 14px;
    height: 14px;
    padding: 0;
    border: none;
    border-radius: 50%;
    background: transparent;
    color: currentColor;
    opacity: 0.7;
  }

  .chip-remove:hover {
    background: rgba(37, 99, 235, 0.14);
    opacity: 1;
  }

  .chip-add {
    height: 22px;
    padding: 0 8px;
    border: 1px dashed var(--color-border);
    border-radius: var(--radius-full);
    background: transparent;
    color: var(--color-text-3);
    font-size: var(--text-sm);
    cursor: pointer;
  }

  /* 提醒：时间框内右侧留出复选框的位置，勾选状态就是「是否提醒」 */
  .remind-field {
    position: relative;
    min-width: 0;
  }

  .remind-field :global(.trigger),
  .remind-field :global(.trigger.is-small) {
    width: 100%;
    padding: 6px 8px;
    padding-right: 30px;
  }

  /* 提醒列只有半宽，不显示农历副标题，保证日期时间不折行 */
  .remind-field :global(.trigger-sub) {
    display: none;
  }

  .remind-checkbox {
    position: absolute;
    top: 50%;
    right: 9px;
    transform: translateY(-50%);
    width: 15px;
    height: 15px;
    margin: 0;
    accent-color: var(--color-primary);
    cursor: pointer;
    z-index: 2;
  }

  .preference-grid {
    grid-template-columns: minmax(0, 1fr) minmax(0, 1.1fr);
    align-items: start;
  }

  .segmented {
    align-self: flex-start;
  }

  .segmented button {
    display: inline-flex;
    align-items: center;
    gap: 5px;
  }

  .tag-picker {
    display: flex;
    align-items: center;
    flex-wrap: wrap;
    min-width: 0;
    gap: 6px;
  }

  .tag-chip {
    max-width: none;
    height: 24px;
    padding-right: 4px;
  }

  .tag-remove {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: 16px;
    height: 16px;
    padding: 0;
    border: 0;
    border-radius: 50%;
    background: transparent;
    color: inherit;
  }

  .tag-remove:hover {
    background: rgb(15 23 42 / 10%);
  }

  .tag-add-select {
    width: auto;
    min-width: min(116px, 100%);
    height: 26px;
    padding-top: 3px;
    padding-bottom: 3px;
    font-size: var(--text-sm);
  }

  .no-tags {
    color: var(--color-text-3);
    font-size: var(--text-sm);
  }

  /* 备注可填充剩余空间，但不能缩到让输入框溢出并盖住附件。 */
  .notes-row {
    flex: 1 0 auto;
  }

  .notes-row .field-textarea {
    flex: 1;
    min-height: 76px;
    resize: none;
  }

  .modal-actions {
    display: flex;
    justify-content: flex-end;
    gap: var(--space-2);
    padding: 0 var(--space-5) var(--space-4);
  }

  @keyframes fade-in {
    from {
      opacity: 0;
    }
    to {
      opacity: 1;
    }
  }

  @keyframes pop-in {
    from {
      opacity: 0;
      transform: scale(0.97) translateY(4px);
    }
    to {
      opacity: 1;
      transform: scale(1) translateY(0);
    }
  }
</style>
