<script lang="ts">
  import './settings-shared.css';
  import { store } from '../../lib/store.svelte';
  import type { Priority, Settings } from '../../lib/types';

  // 任务与清单设置面板：字段默认值、分类 / 标签管理、行为开关。
  // draft 由父组件持有（未保存副本），这里只负责编辑；保存与 dirty 判定仍留在父组件。
  // 分类 / 标签的行内编辑状态（新名称输入、删除二次确认）只有本面板使用，因此跟着组件一起搬过来。
  let { draft = $bindable() }: { draft: Settings } = $props();

  let newCategoryName = $state('');
  let newTagName = $state('');
  let confirmDeleteCategory = $state<string | null>(null);
  let confirmDeleteTag = $state<string | null>(null);

  const priorities: { value: Priority; label: string }[] = [
    { value: 'high', label: '高' },
    { value: 'mid', label: '中' },
    { value: 'low', label: '低' }
  ];

  async function addCategory(): Promise<void> {
    const name = newCategoryName.trim();
    if (!name) return;
    if (await store.createList(name)) newCategoryName = '';
  }

  async function renameCategory(id: string, name: string): Promise<void> {
    const clean = name.trim();
    if (clean) await store.renameList(id, clean);
  }

  async function deleteCategory(id: string): Promise<void> {
    if (store.categoryTags.length <= 1) {
      store.showToast('至少保留一个分类', 'error');
      return;
    }
    if (confirmDeleteCategory !== id) {
      confirmDeleteCategory = id;
      return;
    }
    confirmDeleteCategory = null;
    await store.deleteList(id);
  }

  async function addTag(): Promise<void> {
    const name = newTagName.trim();
    if (!name) return;
    if (await store.createTag(name)) newTagName = '';
  }

  async function renameTag(id: string, name: string): Promise<void> {
    const clean = name.trim();
    if (clean) await store.renameTag(id, clean);
  }

  async function deleteTag(id: string): Promise<void> {
    if (confirmDeleteTag !== id) {
      confirmDeleteTag = id;
      return;
    }
    confirmDeleteTag = null;
    await store.deleteTag(id);
  }
</script>

<div class="settings-panel">
  <p class="panel-desc">任务字段与 op 管道保持一致；勾选、编辑都通过命令写入，不在前端直接改投影。</p>

  <div class="setting-group">
    <div class="setting-group-title">默认值</div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">新任务默认优先级</div>
        <div class="setting-desc">快速添加时预选，可在创建前修改。</div>
      </div>
      <div class="setting-control">
        <div class="segmented">
          {#each priorities as item (item.value)}
            <button class:is-active={draft.defaultPriority === item.value} onclick={() => (draft.defaultPriority = item.value)}>
              <span class="priority-dot {item.value}"></span>
              {item.label}
            </button>
          {/each}
        </div>
      </div>
    </div>
  </div>

  <div class="setting-group">
    <div class="setting-group-title">分类（系统级）</div>
    <p class="panel-desc">
      分类由清单派生，任务至少需要一个分类；它会直接显示在任务列表里，附加标签只能引用不能改动。
    </p>
    <div class="manage-list">
      {#each store.categoryTags as category (category.id)}
        {@const isSmart = store.listById(category.id)?.smart === true}
        <div class="manage-row">
          <span class="manage-dot" style="background:{category.color ?? '#3B82F6'}"></span>
          <input
            class="field-input field-input-sm manage-name"
            value={category.name}
            disabled={isSmart}
            aria-label="分类名称 {category.name}"
            onchange={(event) => renameCategory(category.id, event.currentTarget.value)}
          />
          {#if isSmart}
            <span class="manage-hint">系统</span>
          {:else}
            <button
              class="manage-action"
              class:danger={confirmDeleteCategory === category.id}
              onclick={() => deleteCategory(category.id)}
            >
              {confirmDeleteCategory === category.id ? '确认删除' : '删除'}
            </button>
          {/if}
        </div>
      {/each}
    </div>
    <div class="manage-add">
      <input
        class="field-input field-input-sm"
        placeholder="新分类名称"
        bind:value={newCategoryName}
        onkeydown={(event) => event.key === 'Enter' && addCategory()}
      />
      <button class="button-secondary" onclick={addCategory}>添加分类</button>
    </div>
  </div>

  <div class="setting-group">
    <div class="setting-group-title">标签（附加）</div>
    <p class="panel-desc">附加标签可以自由增删改；这里的「分类」只读，编辑请到上方分类区。</p>
    <div class="manage-list">
      {#each store.userTags as tag (tag.id)}
        <div class="manage-row">
          <span class="manage-dot" style="background:{tag.color ?? tag.fg}"></span>
          <input
            class="field-input field-input-sm manage-name"
            value={tag.name}
            aria-label="标签名称 {tag.name}"
            onchange={(event) => renameTag(tag.id, event.currentTarget.value)}
          />
          <label class="manage-toggle" title="显示在侧栏">
            <input
              type="checkbox"
              checked={tag.showInSidebar === true}
              onchange={(event) => store.setTagSidebar(tag.id, event.currentTarget.checked)}
            />
            侧栏
          </label>
          <button
            class="manage-action"
            class:danger={confirmDeleteTag === tag.id}
            onclick={() => deleteTag(tag.id)}
          >
            {confirmDeleteTag === tag.id ? '确认删除' : '删除'}
          </button>
        </div>
      {/each}
    </div>
    <div class="manage-add">
      <input
        class="field-input field-input-sm"
        placeholder="新标签名称"
        bind:value={newTagName}
        onkeydown={(event) => event.key === 'Enter' && addTag()}
      />
      <button class="button-secondary" onclick={addTag}>添加标签</button>
    </div>
  </div>

  <div class="setting-group">
    <div class="setting-group-title">行为</div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">删除前确认</div>
        <div class="setting-desc">详情抽屉中第一次点击删除会进入确认态。</div>
      </div>
      <div class="setting-control">
        <label class="toggle">
          <input type="checkbox" bind:checked={draft.confirmDelete} />
          <span class="toggle-track"><span class="toggle-thumb"></span></span>
        </label>
      </div>
    </div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">自动归档已完成任务</div>
        <div class="setting-desc">完成超过 30 天的任务移入归档，仍可通过历史恢复。</div>
      </div>
      <div class="setting-control">
        <label class="toggle">
          <input type="checkbox" bind:checked={draft.autoArchive} />
          <span class="toggle-track"><span class="toggle-thumb"></span></span>
        </label>
      </div>
    </div>
  </div>
</div>

<style>
  /* 面板专属样式：.manage-* 只用于分类 / 标签管理区，随组件一起搬出父组件。
     共享结构类（settings-panel / setting-group / setting-row 等）来自 settings-shared.css。 */
  .manage-list {
    display: flex;
    flex-direction: column;
    gap: 6px;
    padding: 4px 14px 10px;
  }

  .manage-row {
    display: flex;
    align-items: center;
    gap: 8px;
  }

  .manage-dot {
    flex-shrink: 0;
    width: 8px;
    height: 8px;
    border-radius: 50%;
  }

  .manage-name {
    flex: 1;
    min-width: 0;
  }

  .manage-hint {
    flex-shrink: 0;
    padding: 0 6px;
    border-radius: var(--radius-full);
    background: var(--color-sidebar);
    color: var(--color-text-3);
    font-size: var(--text-sm);
    line-height: 18px;
  }

  .manage-toggle {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    color: var(--color-text-3);
    font-size: var(--text-sm);
    white-space: nowrap;
  }

  .manage-action {
    flex-shrink: 0;
    padding: 2px 8px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text-2);
    font-size: var(--text-sm);
  }

  .manage-action:hover {
    border-color: var(--color-danger);
    color: var(--color-danger);
  }

  .manage-action.danger {
    border-color: var(--color-danger);
    background: #fef2f2;
    color: var(--color-danger);
  }

  .manage-add {
    display: flex;
    gap: 8px;
    padding: 0 14px 14px;
  }

  .manage-add .field-input {
    flex: 1;
  }

  /* app.css 已有 .segmented 的外壳与按钮底色，这里只补本面板按钮的内部排版（圆点 + 文字）。 */
  .segmented button {
    display: inline-flex;
    align-items: center;
    gap: 5px;
  }
</style>
