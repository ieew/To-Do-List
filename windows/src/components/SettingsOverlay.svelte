<script lang="ts">
  import {
    Bell,
    BellRing,
    ChevronLeft,
    Eye,
    EyeOff,
    Info,
    Keyboard,
    ListTodo,
    Palette,
    RefreshCw,
    Sparkles,
    Users
  } from 'lucide-svelte';
  import { store } from '../lib/store.svelte';
  import { formatSyncTime } from '../lib/utils';
  import AboutPanel from './settings/AboutPanel.svelte';
  import TasksPanel from './settings/TasksPanel.svelte';
  import RemindersPanel from './settings/RemindersPanel.svelte';
  import DshPanel from './settings/DshPanel.svelte';
  import AiPanel from './settings/AiPanel.svelte';
  import SyncPanel from './settings/SyncPanel.svelte';
  import MembersPanel from './settings/MembersPanel.svelte';
  import ShortcutsPanel from './settings/ShortcutsPanel.svelte';
  import AppearancePanel from './settings/AppearancePanel.svelte';
  import type { Settings } from '../lib/types';

  type SectionId =
    | 'appearance'
    | 'tasks'
    | 'reminders'
    | 'dsh'
    | 'ai'
    | 'sync'
    | 'members'
    | 'shortcuts'
    | 'about';

  const sections: { id: SectionId; label: string; icon: typeof Palette }[] = [
    { id: 'appearance', label: '外观', icon: Palette },
    { id: 'tasks', label: '任务与清单', icon: ListTodo },
    { id: 'reminders', label: '提醒', icon: Bell },
    { id: 'dsh', label: '推送与剪贴板', icon: BellRing },
    { id: 'ai', label: 'AI 助手', icon: Sparkles },
    { id: 'sync', label: '同步与数据', icon: RefreshCw },
    { id: 'members', label: '成员', icon: Users },
    { id: 'shortcuts', label: '快捷键', icon: Keyboard },
    { id: 'about', label: '关于', icon: Info }
  ];

  let active = $state<SectionId>('appearance');
  let draft = $state<Settings>({ ...store.settings });
  let sidebarDraft = $state(store.sidebarWidth);
  let lastOpen = false;

  let apiKeyInput = $state('');
  let showKey = $state(false);
  let keySaving = $state(false);
  let confirmClearKey = $state(false);



  const dirty = $derived(
    JSON.stringify(draft) !== JSON.stringify(store.settings) ||
      sidebarDraft !== store.sidebarWidth
  );

  $effect(() => {
    if (store.settingsOpen === lastOpen) return;
    lastOpen = store.settingsOpen;
    if (store.settingsOpen) {
      draft = { ...store.settings };
      sidebarDraft = store.sidebarWidth;
      active = (store.settingsSection as SectionId) || 'appearance';
      apiKeyInput = '';
      showKey = false;
      confirmClearKey = false;
    } else {
      store.previewTheme(null);
    }
  });

  $effect(() => {
    if (store.settingsOpen) {
      store.previewTheme(draft.theme);
    }
  });

  function close(): void {
    store.previewTheme(null);
    store.settingsOpen = false;
  }


  async function save(): Promise<void> {
    await store.saveSettings({ ...draft });
    store.sidebarWidth = Math.min(300, Math.max(150, sidebarDraft));
    store.previewTheme(null);
  }

  function cancel(): void {
    draft = { ...store.settings };
    sidebarDraft = store.sidebarWidth;
    close();
  }

  async function saveKey(): Promise<void> {
    if (!apiKeyInput.trim() || keySaving) return;
    keySaving = true;
    const ok = await store.setAiKey(apiKeyInput);
    if (ok) {
      apiKeyInput = '';
      showKey = false;
      confirmClearKey = false;
    }
    keySaving = false;
  }

  async function clearKey(): Promise<void> {
    if (!confirmClearKey) {
      confirmClearKey = true;
      return;
    }
    await store.clearAiKey();
    confirmClearKey = false;
    apiKeyInput = '';
  }



</script>

<svelte:window
  onkeydown={(event) => {
    if (!store.settingsOpen) return;
    if ((event.ctrlKey || event.metaKey) && event.key === 's') {
      event.preventDefault();
      save();
    }
  }}
/>

<div class="settings-overlay" class:open={store.settingsOpen} aria-hidden={!store.settingsOpen} inert={!store.settingsOpen}>
  <aside class="settings-nav">
    <div class="settings-nav-head">
      <button class="settings-back" onclick={close}>
        <ChevronLeft size="16" />
        <span>返回</span>
      </button>
    </div>
    <nav class="settings-nav-items" aria-label="设置分类">
      {#each sections as section (section.id)}
        {@const Icon = section.icon}
        <button class="settings-nav-item" class:is-active={active === section.id} onclick={() => (active = section.id)}>
          <Icon size="14" class="nav-icon" />
          <span>{section.label}</span>
        </button>
      {/each}
    </nav>
    <div class="settings-nav-foot">本地优先 · 业务数据存于 SQLite</div>
  </aside>

  <section class="settings-main">
    <header class="settings-header">
      <div class="settings-header-left">
        <h2>{sections.find((section) => section.id === active)?.label}</h2>
        {#if dirty}
          <span class="dirty-badge">未保存</span>
        {/if}
      </div>
      <div class="settings-actions">
        <button class="btn" onclick={cancel}>放弃</button>
        <button class="btn btn-primary" disabled={!dirty} onclick={save}>保存</button>
      </div>
    </header>

    <div class="settings-content">
      {#if active === 'appearance'}
        <AppearancePanel bind:draft bind:sidebarDraft />
      {:else if active === 'tasks'}
        <TasksPanel bind:draft />
      {:else if active === 'reminders'}
        <RemindersPanel bind:draft />
      {:else if active === 'dsh'}
        <DshPanel bind:draft />
      {:else if active === 'ai'}
        <AiPanel
          bind:draft
          bind:apiKeyInput
          bind:showKey
          bind:keySaving
          bind:confirmClearKey
          onSaveKey={saveKey}
          onClearKey={clearKey}
        />
      {:else if active === 'sync'}
        <SyncPanel bind:draft />
      {:else if active === 'members'}
        <MembersPanel />
      {:else if active === 'shortcuts'}
        <ShortcutsPanel />
      {:else}
        <AboutPanel />
      {/if}
    </div>
  </section>
</div>

<style>
  .settings-overlay {
    position: absolute;
    inset: 0;
    z-index: var(--z-modal);
    display: flex;
    background: var(--color-bg);
    transform: translateX(100%);
    transition: transform var(--duration-slow) var(--ease-standard);
    pointer-events: none;
  }

  .settings-overlay.open {
    transform: translateX(0);
    pointer-events: auto;
  }

  .settings-nav {
    width: 200px;
    flex-shrink: 0;
    display: flex;
    flex-direction: column;
    padding: var(--space-3) 10px;
    background: var(--color-sidebar);
    border-right: 1px solid var(--color-border);
    overflow-y: auto;
  }

  .settings-nav-head {
    padding: 4px 6px var(--space-3);
    margin-bottom: var(--space-2);
    border-bottom: 1px solid var(--color-border-2);
  }

  .settings-back {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    padding: 6px 8px;
    border: none;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text-2);
    font-size: var(--text-base);
    font-weight: var(--weight-medium);
  }

  .settings-back:hover {
    background: #eef2f7;
    color: var(--color-text);
  }

  .settings-nav-items {
    display: flex;
    flex-direction: column;
    gap: 1px;
  }

  .settings-nav-item {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    padding: 8px 10px;
    border: none;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text-2);
    font-size: var(--text-base);
    text-align: left;
    white-space: nowrap;
  }

  .settings-nav-item:hover {
    background: #eef2f7;
  }

  .settings-nav-item.is-active {
    background: var(--color-primary-50);
    color: var(--color-primary);
    font-weight: var(--weight-semibold);
  }

  /*
   * 用 :global 是有原因的：这里是 <Icon class="nav-icon"> 动态组件
   * （{@const Icon = section.icon}），Svelte 无法静态追踪 class 会落到哪个
   * DOM 元素上，普通写法会被报「Unused CSS selector」而样式其实生效。
   * 限定在 .settings-nav-item 内，避免影响其它图标。
   */
  .settings-nav-item :global(.nav-icon) {
    flex-shrink: 0;
  }

  .settings-nav-foot {
    margin-top: auto;
    padding: var(--space-3) 8px 4px;
    color: var(--color-text-3);
    font-size: 9.5px;
    line-height: 1.5;
  }

  .settings-main {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    background: var(--color-bg);
  }

  .settings-header {
    flex-shrink: 0;
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: var(--space-3);
    padding: 14px var(--space-5);
    border-bottom: 1px solid var(--color-border);
    background: var(--color-card);
  }

  .settings-header-left {
    display: flex;
    align-items: center;
    gap: 10px;
    min-width: 0;
  }

  .settings-header h2 {
    margin: 0;
    font-size: var(--text-lg);
    font-weight: var(--weight-bold);
    letter-spacing: -0.01em;
  }

  .dirty-badge {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    padding: 2px 8px;
    border-radius: var(--radius-full);
    background: #fef3c7;
    color: var(--color-warning);
    font-size: 10.5px;
    font-weight: var(--weight-medium);
  }

  .dirty-badge::before {
    content: '';
    width: 5px;
    height: 5px;
    border-radius: 50%;
    background: var(--color-warning);
  }

  .settings-actions {
    display: flex;
    gap: var(--space-2);
    flex-shrink: 0;
  }

  .settings-content {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    padding: var(--space-5);
  }

  @keyframes fade-in {
    from {
      opacity: 0;
      transform: translateY(6px);
    }
    to {
      opacity: 1;
      transform: translateY(0);
    }
  }

  :global(html[data-theme='dark']) .settings-back:hover,
  :global(html[data-theme='dark']) .settings-nav-item:hover {
    background: var(--color-card);
    color: var(--color-text);
  }

  :global(html[data-theme='dark']) .dirty-badge {
    background: rgba(245, 158, 11, 0.16);
    color: #fcd34d;
  }
</style>
