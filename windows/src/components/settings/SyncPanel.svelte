<script lang="ts">
  import { Info, LogIn, LogOut, RefreshCw } from 'lucide-svelte';
  import { invoke } from '@tauri-apps/api/core';
  import { ipc, isTauri } from '../../lib/ipc';
  import { store } from '../../lib/store.svelte';
  import { formatSyncTime } from '../../lib/utils';
  import type { Settings, SyncPreflight } from '../../lib/types';
  // 面板结构样式（settings-panel / setting-group / setting-row 等）来自共享文件：
  // 它们被多个面板共用，父组件的 scoped 样式穿不过组件边界。
  import './settings-shared.css';

  // 同步与数据面板：云端账户 / 登录注册 / 重新验证与冲突裁决 / 同步间隔 / 本地数据。
  //
  // draft 是父组件持有的未保存副本，这里只负责编辑 serverUrl 与 syncInterval；
  // dirty 判定与 store.saveSettings 仍留在父组件一处。
  //
  // 登录/注册/恢复相关的状态与函数已全部下放：grep 确认它们只在 sync 分支出现，
  // 父组件的顶栏与 Ctrl+S 快捷键只调用 save()/close()，不触碰这些状态。
  // 副作用是每次切到本面板都会重建一次表单状态——比原先「只在打开设置时重置」更彻底，
  // 密码不会在面板间来回切换时残留。
  let { draft = $bindable() }: { draft: Settings } = $props();

  type Conflict = { id: string; version: string | number; entity_name?: string; entity_id: string; field: string; reason: string; can_keep_local: boolean; local_value?: unknown; cloud_value?: unknown };
  let recovering = $state(false);
  let recoveryBusy = $state(false);
  let recoveryPassword = $state('');
  let recoveryError = $state('');
  let conflicts = $state<Conflict[]>([]);
  let decisions = $state<Record<string, 'local' | 'cloud'>>({});
  const conflictKey = (item: Conflict) => JSON.stringify([item.id, item.version]);
  const displayConflictValue = (value: unknown) => value === undefined ? '不可查看或无值' : JSON.stringify(value);

  let authMode = $state<'login' | 'register'>('login');
  let authUsername = $state('');
  let authPassword = $state('');
  let authEmail = $state('');
  let authDisplayName = $state('');
  let authWorkspaceName = $state('');
  let authInviteCode = $state('');
  let authBusy = $state(false);
  let authPreflight = $state<SyncPreflight | null>(null);

  const syncStatusLabels: Record<string, string> = {
    signed_out: '未登录',
    syncing: '同步中',
    synced: '已同步',
    offline: '离线',
    retrying: '重试中',
    auth_required: '登录失效'
  };

  function closeRecovery() {
    recovering = false;
    recoveryPassword = '';
    recoveryError = '';
    conflicts = [];
    decisions = {};
  }

  async function recoverCloud() {
    if (recoveryBusy || !window.confirm('会放弃此账号全部未同步修改，包括没有冲突的修改，不会删除云端数据。安装前会备份旧库。确定继续？')) return;
    recoveryBusy = true;
    recoveryError = '';
    const password = recoveryPassword || null;
    recoveryPassword = '';
    try {
      const result = await invoke<{ backup_path: string }>('auth_recover_cloud', { password });
      closeRecovery();
      store.showToast(`已使用云端数据；原库备份：${result.backup_path}`);
    } catch (error) {
      recoveryError = String(error);
    } finally {
      recoveryBusy = false;
    }
  }

  async function recover(resolve: boolean) {
    if (recoveryBusy) return;
    recoveryBusy = true;
    recoveryError = '';
    const password = resolve ? null : recoveryPassword;
    recoveryPassword = '';
    try {
      const result = await invoke<{ conflicts?: Conflict[]; auth?: unknown }>('auth_recover', {
        password,
        choices: resolve ? conflicts.map((item) => ({ id: item.id, version: item.version, choice: decisions[conflictKey(item)] })) : null
      });
      if (result.conflicts) {
        const next: typeof decisions = {};
        for (const item of result.conflicts) {
          const key = conflictKey(item);
          if (decisions[key] === 'cloud' || (item.can_keep_local && decisions[key] === 'local')) next[key] = decisions[key];
        }
        conflicts = result.conflicts;
        decisions = next;
      } else {
        closeRecovery();
        store.showToast('已恢复原账号登录');
      }
    } catch (error) {
      recoveryError = String(error);
    } finally {
      recoveryBusy = false;
    }
  }

  async function submitAuth(): Promise<void> {
    if (authBusy) return;
    if (authUsername.trim().length === 0 || authPassword.length === 0) {
      store.showToast('请填写用户名和密码', 'error');
      return;
    }
    if (!authPreflight && isTauri) {
      try {
        const preflight = await ipc.syncPreflight();
        if (preflight.localOpCount > 0) {
          authPreflight = preflight;
          return;
        }
      } catch {
        // 预检失败不阻塞登录，后端仍会备份并清库。
      }
    }

    authBusy = true;
    const serverUrl = draft.serverUrl;
    const ok =
      authMode === 'login'
        ? await store.login(serverUrl, authUsername, authPassword)
        : await store.register({
            serverUrl,
            username: authUsername,
            password: authPassword,
            email: authEmail,
            displayName: authDisplayName,
            workspaceName: authWorkspaceName,
            inviteCode: authInviteCode
          });
    authBusy = false;
    if (ok) {
      authPassword = '';
      authPreflight = null;
      draft = { ...store.settings };
    }
  }

  async function logout(): Promise<void> {
    if (authBusy) return;
    authBusy = true;
    await store.logout();
    authBusy = false;
  }
</script>

<div class="settings-panel">
  <p class="panel-desc">同步只推送 pending_ops、按 cursor 拉取增量；seq 只表达交付顺序，因果与冲突由 HLC 裁决。</p>

  <div class="setting-group">
    <div class="setting-group-title">云端账户</div>
    {#if store.sync.account}
      {@const account = store.sync.account}
      <div class="account-card">
        <span class="account-avatar">{account.displayName.slice(0, 1) || '用'}</span>
        <div class="account-meta">
          <div class="account-name">
            {account.displayName}
            <span class="account-username">@{account.username}</span>
          </div>
          <div class="account-server">{account.serverUrl}</div>
        </div>
        <span class="status-pill" class:is-syncing={store.sync.status === 'syncing'}>
          {syncStatusLabels[store.sync.status] ?? store.sync.status}
        </span>
      </div>
      <div class="setting-row">
        <div class="setting-label">
          <div class="setting-title">同步状态</div>
          <div class="setting-desc">
            待推送 {store.sync.pendingCount} 条 · 已拒绝 {store.sync.rejectedCount} 条 · 游标 {store.sync.cursor}
          </div>
          <div class="setting-desc">上次同步：{formatSyncTime(store.sync.lastSyncedAt)}</div>
        </div>
        <div class="setting-control">
          <button class="btn" onclick={() => store.syncNow()} disabled={store.sync.status === 'auth_required'}>
            <RefreshCw size="13" />
            立即同步
          </button>
          {#if store.sync.rejectedCount > 0}
            <button class="btn" onclick={() => store.retryRejected()}>
              <RefreshCw size="13" />
              重试被拒操作（{store.sync.rejectedCount}）
            </button>
          {/if}
          <button class="btn" onclick={() => (recovering = true)} disabled={!isTauri || store.sync.status !== 'auth_required' || recoveryBusy}>重新登录</button>
          <button class="btn danger-outline" onclick={logout} disabled={authBusy || recoveryBusy}>
            <LogOut size="13" />
            退出登录
          </button>
        </div>
      </div>
      {#if store.sync.status === 'auth_required'}
        <div class="info-banner warning">
          <Info size="13" class="info-icon" />
          <span>
            登录已过期 · {store.sync.pendingCount} 条修改待确认，本地任务仍可编辑
          </span>
        </div>
      {/if}
      {#if recovering && store.sync.status === 'auth_required'}
        <div class="setting-row vertical">
          <div class="setting-title">重新验证 @{account.username}</div>
          <input class="field-input" type="password" autocomplete="current-password" placeholder="原账号密码" bind:value={recoveryPassword} />
          <button class="btn" disabled={recoveryBusy || !recoveryPassword} onclick={() => recover(false)}>验证并恢复</button>
          {#each conflicts as item (conflictKey(item))}
            <div class="setting-title">{item.entity_name ?? item.entity_id} · {item.field}</div>
            <div class="setting-desc">{item.reason} · 本机：{displayConflictValue(item.local_value)} · 云端：{displayConflictValue(item.cloud_value)}</div>
            <div class="setting-control">
              <button class="btn" aria-pressed={decisions[conflictKey(item)] === 'local'} disabled={!item.can_keep_local || recoveryBusy} onclick={() => (decisions[conflictKey(item)] = 'local')}>保留本机</button>
              <button class="btn" aria-pressed={decisions[conflictKey(item)] === 'cloud'} disabled={recoveryBusy} onclick={() => (decisions[conflictKey(item)] = 'cloud')}>使用云端</button>
            </div>
          {/each}
          {#if conflicts.length > 0}
            <button class="btn" disabled={recoveryBusy || conflicts.some((item) => !decisions[conflictKey(item)])} onclick={() => recover(true)}>提交冲突选择</button>
          {/if}
          <button class="btn danger-outline" disabled={recoveryBusy} onclick={recoverCloud}>放弃本机数据，使用云端</button>
          <button class="btn" disabled={recoveryBusy} onclick={closeRecovery}>取消</button>
          {#if recoveryError}<div role="alert">{recoveryError}</div>{/if}
        </div>
      {/if}
      {#if store.sync.lastError}
        <div class="info-banner warning">
          <Info size="13" class="info-icon" />
          <span>{store.sync.lastError}</span>
        </div>
      {/if}
    {:else}
      <div class="setting-row vertical">
        <div class="setting-label">
          <div class="setting-title">服务端地址</div>
          <div class="setting-desc">FastAPI 服务端根地址，可带或不带 /v1。</div>
        </div>
        <input class="field-input mono-input" bind:value={draft.serverUrl} spellcheck="false" />
      </div>

      <div class="auth-tabs">
        <button class:active={authMode === 'login'} onclick={() => (authMode = 'login')}>登录</button>
        <button class:active={authMode === 'register'} onclick={() => (authMode = 'register')}>注册</button>
      </div>

      <div class="auth-grid">
        <input class="field-input" placeholder="用户名（3–32 位字母/数字/下划线）" bind:value={authUsername} />
        <input
          class="field-input"
          type="password"
          placeholder="密码（至少 8 位）"
          bind:value={authPassword}
        />
        {#if authMode === 'register'}
          <input class="field-input" placeholder="显示名称（可选）" bind:value={authDisplayName} />
          <input class="field-input" placeholder="邮箱（可选）" bind:value={authEmail} />
          <input class="field-input" placeholder="默认工作区名称（可选）" bind:value={authWorkspaceName} />
          <input class="field-input" placeholder="邀请码（服务器首次初始化可留空）" bind:value={authInviteCode} spellcheck="false" />
        {/if}
      </div>

      {#if authPreflight}
        <div class="info-banner danger">
          <Info size="13" class="info-icon" />
          <span>
            本地有 {authPreflight.localOpCount} 条 op。若这是另一个云端账户，登录会先备份到
            {authPreflight.backupDir}，然后清空本地库并从服务端全量拉取；同一账户则保留本地数据。
          </span>
        </div>
      {/if}

      <div class="setting-row">
        <div class="setting-label">
          <div class="setting-desc">
            令牌只保存在 Windows 凭据管理器；同一账户重复登录不会再次清空本地数据。
          </div>
        </div>
        <div class="setting-control">
          <button class="btn btn-primary" onclick={submitAuth} disabled={authBusy}>
            <LogIn size="13" />
            {authBusy
              ? '处理中…'
              : authPreflight
                ? '确认登录并切换账户'
                : authMode === 'login'
                  ? '登录'
                  : '注册并登录'}
          </button>
        </div>
      </div>
    {/if}
  </div>

  <div class="setting-group">
    <div class="setting-group-title">同步</div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">同步间隔</div>
        <div class="setting-desc">后台循环的正常轮询间隔；本地写入会立即唤醒一次同步。</div>
      </div>
      <div class="setting-control">
        <select class="field-select compact-select" bind:value={draft.syncInterval}>
          <option value={1}>1 分钟</option>
          <option value={3}>3 分钟</option>
          <option value={5}>5 分钟</option>
          <option value={10}>10 分钟</option>
        </select>
      </div>
    </div>
  </div>

  <div class="setting-group">
    <div class="setting-group-title">本地数据</div>
    <div class="setting-row vertical">
      <div class="setting-label">
        <div class="setting-title">SQLite 路径</div>
        <div class="setting-desc">op_log 只追加；projection 由 reducer 确定性投影得出。</div>
      </div>
      <div class="code-path">
        {`<软件目录>\\data\\todo.sqlite3`}
        <button class="copy-btn" onclick={() => store.showToast('路径已复制（原型模拟）')}>复制</button>
      </div>
    </div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">WAL 模式</div>
        <div class="setting-desc">读走独立连接，写入保持短事务；备份先 checkpoint 再单文件拷贝。</div>
      </div>
      <div class="setting-control"><span class="status-pill">已启用</span></div>
    </div>
  </div>
</div>

<style>
  /*
   * 面板专属样式：随组件一起迁入，靠 Svelte 的组件级作用域隔离。
   *
   * 父组件的 <style> 不会作用到这个组件的 DOM（scoped hash 只加在本组件元素上），
   * 所以这些规则必须跟着模板走，留在父组件里等于全部失效。
   */
  .status-pill {
    display: inline-flex;
    align-items: center;
    padding: 2px 8px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-full);
    background: var(--color-border-2);
    color: var(--color-text-2);
    font-size: var(--text-sm);
    font-weight: var(--weight-medium);
  }

  .status-pill.is-syncing {
    border-color: #bfdbfe;
    color: var(--color-primary);
  }

  .account-card {
    display: flex;
    align-items: center;
    gap: var(--space-3);
    margin: 10px var(--space-4);
    padding: 10px var(--space-3);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    background: var(--color-border-2);
  }

  .account-avatar {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: 32px;
    height: 32px;
    border-radius: 50%;
    background: var(--color-primary);
    color: #fff;
    font-size: 14px;
    font-weight: var(--weight-semibold);
    flex-shrink: 0;
  }

  .account-meta {
    flex: 1;
    min-width: 0;
  }

  .account-name {
    font-size: var(--text-base);
    font-weight: var(--weight-medium);
    color: var(--color-text);
  }

  .account-username {
    margin-left: 4px;
    color: var(--color-text-3);
    font-size: var(--text-sm);
    font-weight: normal;
  }

  .account-server {
    margin-top: 2px;
    color: var(--color-text-3);
    font-family: var(--font-mono);
    font-size: 11px;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .auth-tabs {
    display: inline-flex;
    gap: 4px;
    margin: 10px var(--space-4) 0;
    padding: 3px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-border-2);
  }

  .auth-tabs button {
    padding: 4px 14px;
    border: none;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text-2);
    font-size: var(--text-sm);
    cursor: pointer;
  }

  .auth-tabs button.active {
    background: var(--color-card);
    color: var(--color-text);
    box-shadow: 0 1px 2px rgba(0, 0, 0, 0.08);
  }

  .auth-grid {
    display: flex;
    flex-direction: column;
    gap: var(--space-2);
    margin: 10px var(--space-4);
  }

  .code-path {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    padding: 7px 11px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-border-2);
    color: var(--color-text-2);
    font-family: var(--font-mono);
    font-size: 11px;
    word-break: break-all;
  }

  .copy-btn {
    margin-left: auto;
    flex-shrink: 0;
    border: none;
    background: none;
    color: var(--color-primary);
    font-family: var(--font-sans);
    font-size: 10.5px;
    font-weight: var(--weight-semibold);
  }

  /* 本面板自带一份：父组件里这两条规则同时服务于别的面板，
   * 各面板已各自迁出，规则只能各处各存一份——这是拆分的固有成本。
   * 与父组件同一份规则保持字面一致，避免两边视觉漂移。 */
  .setting-row.vertical {
    flex-direction: column;
    align-items: stretch;
    gap: var(--space-2);
  }

</style>
