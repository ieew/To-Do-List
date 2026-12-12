<script lang="ts">
  import { AlertTriangle, KeyRound, Loader2, X } from 'lucide-svelte';
  import { invoke } from '@tauri-apps/api/core';
  import { store } from '../lib/store.svelte';

  /**
   * 「重新验证原账号」对话框。
   *
   * 登录过期后需要重新证明身份：输入密码恢复、逐条裁决冲突、或放弃本机数据改用云端。
   * 三条出路都要能走通——过期状态不是故障，不应该把账号锁在本机。
   * 弹窗自带全部状态，关闭即丢弃，不会在设置面板里残留密码。
   */
  interface Props {
    onClose: () => void;
  }

  let { onClose }: Props = $props();

  type Conflict = {
    id: string;
    version: string | number;
    entity_name?: string;
    entity_id: string;
    field: string;
    reason: string;
    can_keep_local: boolean;
    local_value?: unknown;
    cloud_value?: unknown;
  };

  const account = $derived(store.sync.account);
  const pendingCount = $derived(store.sync.pendingCount);

  let busy = $state(false);
  let password = $state('');
  let errorText = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let conflicts = $state<Conflict[]>([]);
  let decisions = $state<Record<string, 'local' | 'cloud'>>({});

  const conflictKey = (item: Conflict) => JSON.stringify([item.id, item.version]);
  const display = (value: unknown) => (value === undefined ? '不可查看或无值' : JSON.stringify(value));
  const canSubmitConflict = $derived(
    conflicts.length > 0 && conflicts.every((item) => decisions[conflictKey(item)])
  );

  async function recover(resolve: boolean): Promise<void> {
    if (busy) return;
    busy = true;
    errorText = null;
    notice = null;
    const plain = resolve ? null : password;
    if (!resolve) password = '';
    try {
      const result = await invoke<{
        conflicts?: Conflict[];
        recovered?: boolean;
        discarded?: { op_id: string; reason: string }[];
      }>('auth_recover', {
        password: plain,
        choices: resolve
          ? conflicts.map((item) => ({
              id: item.id,
              version: item.version,
              choice: decisions[conflictKey(item)]
            }))
          : null
      });
      if (result.conflicts) {
        const next: typeof decisions = {};
        for (const item of result.conflicts) {
          const key = conflictKey(item);
          if (decisions[key] === 'cloud' || (item.can_keep_local && decisions[key] === 'local')) {
            next[key] = decisions[key];
          }
        }
        conflicts = result.conflicts;
        decisions = next;
        notice = `发现 ${result.conflicts.length} 处本机与云端的修改冲突，请逐条选择后提交`;
      } else {
        await store.refresh();
        // 服务端逐条隔离了无法恢复的修改：登录要成功，但丢失必须说清楚。
        const lost = result.discarded ?? [];
        store.showToast(
          lost.length > 0
            ? `已恢复原账号登录；${lost.length} 条无法恢复的修改已丢弃`
            : '已恢复原账号登录'
        );
        onClose();
      }
    } catch (error) {
      errorText = String(error);
    } finally {
      busy = false;
    }
  }

  async function recoverCloud(): Promise<void> {
    if (busy) return;
    if (
      !window.confirm(
        '会放弃此账号全部未同步修改（包括没有冲突的修改），不会删除云端数据；安装前会备份旧库。确定继续？'
      )
    )
      return;
    busy = true;
    errorText = null;
    notice = null;
    const plain = password;
    password = '';
    try {
      const result = await invoke<{ backup_path: string }>('auth_recover_cloud', {
        password: plain || null
      });
      await store.refresh();
      store.showToast(`已使用云端数据；原库备份：${result.backup_path}`);
      onClose();
    } catch (error) {
      errorText = String(error);
    } finally {
      busy = false;
    }
  }
</script>

<!-- 遮罩点击不关闭：避免填了一半的密码被误触清空；用右上角关闭或取消按钮退出。 -->
<div class="reauth-backdrop">
  <div class="reauth-card" role="dialog" aria-modal="true" aria-labelledby="reauth-title">
    <div class="reauth-head">
      <span class="reauth-icon"><KeyRound size="14" /></span>
      <div class="reauth-titles">
        <h3 id="reauth-title">重新验证原账号</h3>
        <p class="reauth-sub">
          {#if account}
            @{account.username} · 登录已过期
          {:else}
            登录已过期
          {/if}
        </p>
      </div>
      <button class="reauth-close" title="关闭" disabled={busy} onclick={onClose}>
        <X size="14" />
      </button>
    </div>

    <div class="reauth-body">
      {#if pendingCount > 0}
        <div class="reauth-hint">
          本机有 {pendingCount} 条修改等待与云端确认；验证通过后会按你的选择合并。
        </div>
      {/if}

      <label class="reauth-field">
        <span>原账号密码</span>
        <input
          class="field-input"
          type="password"
          autocomplete="current-password"
          placeholder="输入原账号密码"
          bind:value={password}
          disabled={busy}
        />
      </label>

      {#each conflicts as item (conflictKey(item))}
        <div class="reauth-conflict">
          <div class="reauth-conflict-title">{item.entity_name ?? item.entity_id} · {item.field}</div>
          <div class="reauth-conflict-desc">
            {item.reason} · 本机：{display(item.local_value)} · 云端：{display(item.cloud_value)}
          </div>
          <div class="reauth-conflict-actions">
            <button
              class="btn"
              aria-pressed={decisions[conflictKey(item)] === 'local'}
              disabled={!item.can_keep_local || busy}
              onclick={() => (decisions[conflictKey(item)] = 'local')}>保留本机</button
            >
            <button
              class="btn"
              aria-pressed={decisions[conflictKey(item)] === 'cloud'}
              disabled={busy}
              onclick={() => (decisions[conflictKey(item)] = 'cloud')}>使用云端</button
            >
          </div>
        </div>
      {/each}

      {#if notice}
        <div class="reauth-note">{notice}</div>
      {/if}
      {#if errorText}
        <div class="reauth-error" role="alert">
          <AlertTriangle size="13" />
          <span>{errorText}</span>
        </div>
      {/if}
    </div>

    <div class="reauth-foot">
      <button class="btn danger-outline" disabled={busy} onclick={recoverCloud}>
        放弃本机数据，使用云端
      </button>
      <span class="reauth-spacer"></span>
      <button class="btn" disabled={busy} onclick={onClose}>取消</button>
      {#if conflicts.length > 0}
        <button class="btn primary" disabled={busy || !canSubmitConflict} onclick={() => recover(true)}>
          {#if busy}<Loader2 size="13" class="spin" />{/if}提交冲突选择
        </button>
      {:else}
        <button class="btn primary" disabled={busy || password.length === 0} onclick={() => recover(false)}>
          {#if busy}<Loader2 size="13" class="spin" />{/if}验证并恢复
        </button>
      {/if}
    </div>
  </div>
</div>

<style>
  .reauth-backdrop {
    position: fixed;
    inset: 0;
    z-index: calc(var(--z-modal) + 10);
    display: flex;
    align-items: center;
    justify-content: center;
    padding: var(--space-6);
    background: rgba(15, 23, 42, 0.46);
    backdrop-filter: blur(2px);
  }

  .reauth-card {
    display: flex;
    flex-direction: column;
    width: 460px;
    max-width: 100%;
    max-height: 86vh;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    background: var(--color-card);
    box-shadow: var(--shadow-xl);
    overflow: hidden;
  }

  .reauth-head {
    display: flex;
    align-items: flex-start;
    gap: var(--space-2);
    padding: var(--space-4) var(--space-5) 0;
  }

  .reauth-icon {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: 22px;
    height: 22px;
    flex: none;
    border-radius: var(--radius-sm);
    background: var(--color-primary-50);
    color: var(--color-primary);
  }

  .reauth-titles {
    flex: 1;
    min-width: 0;
  }

  .reauth-titles h3 {
    margin: 0;
    font-size: var(--text-base);
  }

  .reauth-sub {
    margin: 2px 0 0;
    color: var(--color-text-3);
    font-size: var(--text-xs);
  }

  .reauth-close {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: 24px;
    height: 24px;
    border: none;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text-3);
    cursor: pointer;
  }

  .reauth-close:hover {
    background: var(--color-surface-2);
  }

  .reauth-body {
    display: flex;
    flex-direction: column;
    gap: var(--space-3);
    padding: var(--space-4) var(--space-5);
    overflow-y: auto;
  }

  .reauth-hint {
    padding: var(--space-2) var(--space-3);
    border-radius: var(--radius-sm);
    background: var(--color-surface-2);
    color: var(--color-text-2);
    font-size: var(--text-xs);
    line-height: 1.5;
  }

  .reauth-field {
    display: flex;
    flex-direction: column;
    gap: var(--space-1);
    font-size: var(--text-xs);
    color: var(--color-text-2);
  }

  .reauth-conflict {
    display: flex;
    flex-direction: column;
    gap: var(--space-1);
    padding: var(--space-2) var(--space-3);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
  }

  .reauth-conflict-title {
    font-size: var(--text-xs);
    font-weight: 600;
  }

  .reauth-conflict-desc {
    color: var(--color-text-3);
    font-size: var(--text-xs);
    word-break: break-all;
  }

  .reauth-conflict-actions {
    display: flex;
    gap: var(--space-2);
  }

  .reauth-conflict-actions :global(button[aria-pressed='true']) {
    border-color: var(--color-primary);
    color: var(--color-primary);
  }

  .reauth-note {
    color: var(--color-text-2);
    font-size: var(--text-xs);
    line-height: 1.5;
  }

  .reauth-error {
    display: flex;
    align-items: flex-start;
    gap: var(--space-1);
    padding: var(--space-2) var(--space-3);
    border-radius: var(--radius-sm);
    background: var(--color-danger-50, #fef2f2);
    color: var(--color-danger, #b91c1c);
    font-size: var(--text-xs);
    line-height: 1.5;
    word-break: break-all;
  }

  .reauth-foot {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    padding: var(--space-3) var(--space-5) var(--space-4);
    border-top: 1px solid var(--color-border);
  }

  .reauth-spacer {
    flex: 1;
  }

  /* Loader2 是组件，class 不会命中 scoped 样式，需要用 :global。 */
  :global(.spin) {
    animation: reauth-spin 0.9s linear infinite;
  }

  @keyframes reauth-spin {
    to {
      transform: rotate(360deg);
    }
  }
</style>
