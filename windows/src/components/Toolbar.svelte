<script lang="ts">
  import { Layers, Search, Plus, X } from 'lucide-svelte';
  import { isTauri } from '../lib/ipc';
  import { store } from '../lib/store.svelte';
</script>

<div class="main-toolbar">
  <label class="search-box" class:has-value={!!store.search}>
    <Search size="14" class="search-icon" />
    <input id="search-input" placeholder="搜索任务…" bind:value={store.search} spellcheck="false" />
    {#if store.search}
      <button class="clear-btn" aria-label="清除搜索" onclick={() => (store.search = '')}>
        <X size="12" />
      </button>
    {:else}
      <span class="search-hint">Ctrl F</span>
    {/if}
  </label>

  <button class="btn btn-primary" title="新建任务 (Ctrl+N)" onclick={() => store.openQuickAddWindow()}>
    <Plus size="15" />
    <span>新建</span>
  </button>

  {#if isTauri}
    <button class="btn" title="从模板新建一棵任务树" onclick={() => (store.templateModalOpen = true)}>
      <Layers size="15" />
      <span>从模板新建</span>
    </button>
  {/if}

  {#if store.view === 'today'}
    <div class="segmented branch-toggle" role="tablist" aria-label="分支视图（列表 / 图形）">
      <button
        class:is-active={store.branchView === 'list'}
        role="tab"
        aria-selected={store.branchView === 'list'}
        title="列表视图：扁平列出任务"
        onclick={() => store.rememberBranchView(store.selectedTaskId, 'list')}
      >
        列表
      </button>
      <button
        class:is-active={store.branchView === 'graph'}
        role="tab"
        aria-selected={store.branchView === 'graph'}
        title="图形视图：按父子归属缩进 + 连线"
        onclick={() => store.rememberBranchView(store.selectedTaskId, 'graph')}
      >
        图形
      </button>
    </div>
    {#if store.showDisabledBranches}
      <button class="branch-flag is-on" title="收起被关闭分支里的任务" onclick={() => (store.showDisabledBranches = false)}>
        已显示关闭
      </button>
    {:else if store.hiddenBranchTaskCount > 0}
      <button class="branch-flag" title="关闭的分支默认不进活动列表" onclick={() => (store.showDisabledBranches = true)}>
        显示已关闭 {store.hiddenBranchTaskCount}
      </button>
    {/if}
  {/if}

  <div class="segmented view-toggle" role="tablist" aria-label="视图切换">
    <button class:is-active={store.view === 'today'} role="tab" aria-selected={store.view === 'today'} onclick={() => (store.view = 'today')}>
      今天
    </button>
    <button class:is-active={store.view === 'calendar'} role="tab" aria-selected={store.view === 'calendar'} onclick={() => (store.view = 'calendar')}>
      日历
    </button>
    <button class:is-active={store.view === 'stats'} role="tab" aria-selected={store.view === 'stats'} onclick={() => (store.view = 'stats')}>
      统计
    </button>
    <button
      class:is-active={store.view === 'recurrence'}
      role="tab"
      aria-selected={store.view === 'recurrence'}
      title="重演计划：管理计划、额度与执行方"
      onclick={() => (store.view = 'recurrence')}
    >
      重演
    </button>
  </div>
</div>

<style>
  .main-toolbar {
    flex-shrink: 0;
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 14px var(--space-5);
    border-bottom: 1px solid var(--color-border-2);
    background: var(--color-card);
  }

  .search-box {
    flex: 1;
    min-width: 60px;
    display: flex;
    align-items: center;
    gap: var(--space-2);
    height: 32px;
    padding: 0 var(--space-3);
    border: 1px solid transparent;
    border-radius: var(--radius-sm);
    background: var(--color-border-2);
    color: var(--color-text-3);
    transition:
      border-color var(--duration-fast) var(--ease-out),
      box-shadow var(--duration-fast) var(--ease-out),
      background var(--duration-fast) var(--ease-out);
  }

  .search-box:focus-within {
    border-color: var(--color-primary);
    background: var(--color-card);
    box-shadow: 0 0 0 3px var(--color-primary-50);
  }

  .search-box input {
    flex: 1;
    min-width: 0;
    border: none;
    outline: none;
    background: transparent;
    color: var(--color-text);
    font-size: var(--text-base);
  }

  .search-box input::placeholder {
    color: var(--color-text-3);
  }

  .search-hint {
    flex-shrink: 0;
    font-family: var(--font-mono);
    font-size: 9.5px;
    color: var(--color-text-3);
    border: 1px solid var(--color-border);
    border-radius: 4px;
    padding: 0 4px;
    line-height: 15px;
    opacity: 0.9;
  }

  .clear-btn {
    flex-shrink: 0;
    width: 20px;
    height: 20px;
    padding: 0;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    border: none;
    border-radius: 50%;
    background: var(--color-border);
    color: var(--color-text-2);
  }

  .clear-btn:hover {
    background: var(--color-text-3);
    color: #fff;
  }

  .view-toggle,
  .branch-toggle {
    flex-shrink: 0;
  }

  .branch-flag {
    flex-shrink: 0;
    height: 28px;
    padding: 0 10px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text-3);
    font-size: var(--text-sm);
    white-space: nowrap;
  }

  .branch-flag:hover {
    border-color: var(--color-text-3);
    color: var(--color-text-2);
  }

  .branch-flag.is-on {
    border-color: var(--color-primary);
    color: var(--color-primary);
  }

  @media (max-width: 1040px) {
    .search-hint {
      display: none;
    }
  }
</style>
