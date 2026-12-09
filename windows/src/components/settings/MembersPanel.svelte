<script lang="ts">
  import { Info } from 'lucide-svelte';
  import { store } from '../../lib/store.svelte';
  import type { Role } from '../../lib/types';
  import './settings-shared.css';

  // 成员面板：只读 store.members 投影，写操作全部经 store 转成 op。
  // 客户端不做授权判断——角色最终由服务端 Writer Worker 按 op 的 HLC 时刻裁决。
  // 这里的 5 个状态与 3 个 handler 经 grep 确认只在本面板出现，故一并下放。
  let inviteName = $state('');
  let inviteEmail = $state('');
  let inviteRole: Role = $state('editor');
  let confirmRemoveId = $state<string | null>(null);
  let inviting = $state(false);

  async function changeRole(userId: string, event: Event): Promise<void> {
    const role = (event.currentTarget as HTMLSelectElement).value as Role;
    await store.updateMemberRole(userId, role);
  }

  async function removeMember(userId: string): Promise<void> {
    if (confirmRemoveId !== userId) {
      confirmRemoveId = userId;
      return;
    }
    await store.removeMember(userId);
    confirmRemoveId = null;
  }

  async function invite(): Promise<void> {
    if (!inviteName.trim() || inviting) {
      if (!inviteName.trim()) store.showToast('先填写成员名称', 'error');
      return;
    }
    inviting = true;
    await store.inviteMember(inviteName, inviteEmail, inviteRole);
    inviting = false;
    inviteName = '';
    inviteEmail = '';
  }
</script>
<div class="settings-panel">
  <p class="panel-desc">
    当前工作区「{store.activeWorkspace?.name ?? '未命名'}」的成员来自 membership 投影；
    权限最终仍由服务端 Writer Worker 裁决，客户端不做授权判断。
  </p>

  <div class="setting-group">
    <div class="setting-group-title">工作区成员 · {store.members.length}</div>
    <div class="member-list">
      {#each store.members as member (member.id)}
        <div class="member-item">
          <span class="member-avatar-lg" style="background:{member.color}">{member.initial}</span>
          <div class="member-info">
            <div class="member-name-lg">
              {member.name}
              {#if member.id === store.currentUserId}<span class="me-chip">我</span>{/if}
            </div>
            <div class="member-email">{member.email}</div>
          </div>
          <select
            class="role-select"
            value={member.role}
            disabled={member.role === 'owner'}
            aria-label="{member.name} 的角色"
            onchange={(event) => changeRole(member.id, event)}
          >
            <option value="owner">所有者</option>
            <option value="editor">可编辑</option>
            <option value="viewer">只读</option>
          </select>
          {#if member.id !== store.currentUserId}
            <button
              class="member-remove"
              class:confirming={confirmRemoveId === member.id}
              onclick={() => removeMember(member.id)}
            >
              {confirmRemoveId === member.id ? '确认移除' : '移除'}
            </button>
          {/if}
        </div>
      {/each}
    </div>
  </div>

  <div class="invite-box">
    <div class="setting-group-title">邀请成员</div>
    <div class="invite-grid">
      <input
        class="field-input"
        bind:value={inviteName}
        placeholder={store.isSignedIn ? '用户名（已注册账号）' : '成员名称'}
        maxlength="32"
      />
      <input class="field-input" bind:value={inviteEmail} placeholder="邮箱（可选，优先按邮箱邀请）" />
      <select class="field-select" bind:value={inviteRole} aria-label="邀请角色">
        <option value="editor">可编辑</option>
        <option value="viewer">只读</option>
      </select>
      <button class="btn btn-primary" disabled={!inviteName.trim() || inviting} onclick={invite}>
        添加成员
      </button>
    </div>
    <div class="info-banner">
      <Info size="13" class="info-icon" />
      {#if store.isSignedIn}
        <span>邀请由服务端校验已注册账号，成功后自动拉取成员变更。</span>
      {:else}
        <span>未登录：本地模拟写入 op_log；登录后成员变更改走服务端。</span>
      {/if}
    </div>
  </div>
</div>

<style>
  .member-list {
    display: flex;
    flex-direction: column;
  }
  .member-item {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 9px var(--space-4);
    border-bottom: 1px solid var(--color-border-2);
  }
  .member-item:last-child {
    border-bottom: none;
  }
  .member-avatar-lg {
    width: 30px;
    height: 30px;
    flex-shrink: 0;
    display: flex;
    align-items: center;
    justify-content: center;
    border-radius: 50%;
    color: #fff;
    font-size: var(--text-base);
    font-weight: var(--weight-semibold);
  }
  .member-info {
    flex: 1;
    min-width: 0;
  }
  .member-name-lg {
    font-size: var(--text-base);
    font-weight: var(--weight-medium);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .member-email {
    font-size: 10.5px;
    color: var(--color-text-3);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .role-select {
    flex-shrink: 0;
    padding: 3px 6px;
    border: 1px solid var(--color-border);
    border-radius: 6px;
    background: var(--color-card);
    color: var(--color-text-2);
    font-size: var(--text-sm);
  }
  .member-remove {
    flex-shrink: 0;
    padding: 3px 8px;
    border: 1px solid transparent;
    border-radius: 6px;
    background: transparent;
    color: var(--color-text-3);
    font-size: var(--text-sm);
  }
  /* :hover 与 .confirming 共用同一规则体（原父组件就是逗号选择器组）。 */
  .member-remove:hover,
  .member-remove.confirming {
    border-color: var(--color-danger-border);
    background: var(--color-danger-50);
    color: var(--color-danger);
  }
  .me-chip {
    margin-left: 5px;
    padding: 0 5px;
    border-radius: var(--radius-full);
    background: var(--color-primary-50);
    color: var(--color-primary);
    font-size: 9px;
  }
  .invite-box {
    margin-top: var(--space-4);
    padding: var(--space-3) var(--space-4);
    border: 1px dashed var(--color-border);
    border-radius: var(--radius-md);
  }
  .invite-grid {
    display: grid;
    grid-template-columns: 1fr 1.2fr auto auto;
    gap: var(--space-2);
    margin: var(--space-2) 0;
  }
  .invite-grid .field-select {
    min-width: 0;
  }
</style>
