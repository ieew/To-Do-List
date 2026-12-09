<script lang="ts">
  import { Eye, EyeOff, Info, Sparkles } from 'lucide-svelte';
  import { isTauri } from '../../lib/ipc';
  import { store } from '../../lib/store.svelte';
  import type { Settings } from '../../lib/types';
  import './settings-shared.css';

  // AI 面板。
  //
  // 与前面几个面板的差别：Key 相关的 4 个状态必须留在父组件——
  // 父组件的 $effect（开关设置时重置）与 clearKey() 都会读写它们，
  // 下放会变成两处状态不一致。这里用 $bindable 让子组件能读写，位置不变。
  let {
    draft = $bindable(),
    apiKeyInput = $bindable(),
    showKey = $bindable(),
    keySaving = $bindable(),
    confirmClearKey = $bindable(),
    onSaveKey,
    onClearKey
  }: {
    draft: Settings;
    apiKeyInput: string;
    showKey: boolean;
    keySaving: boolean;
    confirmClearKey: boolean;
    onSaveKey: () => void | Promise<void>;
    onClearKey: () => void | Promise<void>;
  } = $props();
</script>
<div class="settings-panel">
  <p class="panel-desc">AI 在客户端运行，服务端无模型密钥、不感知来源；输出必须通过意图 schema 校验。</p>

  <div class="setting-group">
    <div class="setting-group-title">模型端点</div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">启用 AI 助手</div>
        <div class="setting-desc">关闭后侧栏入口保留，但不会调用模型。</div>
      </div>
      <div class="setting-control">
        <label class="toggle">
          <input type="checkbox" bind:checked={draft.aiEnabled} />
          <span class="toggle-track"><span class="toggle-thumb"></span></span>
        </label>
      </div>
    </div>
    <div class="setting-row vertical">
      <div class="setting-label">
        <div class="setting-title">API 端点</div>
        <div class="setting-desc">兼容 OpenAI Chat Completions 的本地服务，例如 Ollama / LM Studio。</div>
      </div>
      <input class="field-input mono-input" bind:value={draft.aiEndpoint} spellcheck="false" />
    </div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">模型名</div>
        <div class="setting-desc">写入历史 op 的 source_meta.model 字段。</div>
      </div>
      <div class="setting-control">
        <input class="field-input compact-input" bind:value={draft.aiModel} spellcheck="false" />
      </div>
    </div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">上下文召回条数</div>
        <div class="setting-desc">
          AI 按你的说法只挑相关的那几条任务进上下文，最多 {draft.aiRecallLimit} 条。
          调大可减少“找不到任务”的情况，但每次都按 token 计费。
        </div>
      </div>
      <div class="setting-control">
        <select class="field-input compact-input" bind:value={draft.aiRecallLimit}>
          <option value={20}>20 条（推荐）</option>
          <option value={50}>50 条</option>
          <option value={100}>100 条</option>
          <option value={200}>200 条（最贵）</option>
        </select>
      </div>
    </div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">批量确认阈值</div>
        <div class="setting-desc">影响 ≥ N 条任务时先弹确认摘要，再写入 op。</div>
      </div>
      <div class="setting-control">
        <input class="field-input narrow-input" type="number" min="1" max="100" bind:value={draft.aiConfirmThreshold} />
        <span class="unit">条</span>
      </div>
    </div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">允许 AI 修改完成状态 / 删除任务</div>
        <div class="setting-desc">关闭时 AI 只能创建任务与编辑字段；开启后危险操作仍需二次确认。</div>
      </div>
      <div class="setting-control">
        <label class="toggle">
          <input type="checkbox" bind:checked={draft.aiAllowDestructive} />
          <span class="toggle-track"><span class="toggle-thumb"></span></span>
        </label>
      </div>
    </div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">允许图片输入</div>
        <div class="setting-desc">图片只发送给你配置的模型端点，不写入 op_log、不落盘。</div>
      </div>
      <div class="setting-control">
        <label class="toggle">
          <input type="checkbox" bind:checked={draft.aiImageInput} />
          <span class="toggle-track"><span class="toggle-thumb"></span></span>
        </label>
      </div>
    </div>
  </div>

  <div class="setting-group">
    <div class="setting-group-title">密钥</div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">
          API 密钥
          <span class="key-status" class:is-set={store.aiKeyConfigured} role="status">
            {store.aiKeyConfigured ? '已配置' : '未配置'}
          </span>
        </div>
        <div class="setting-desc">
          仅存于本机安全存储；保存后不回显，不写入 SQLite、日志或 op_log。
        </div>
      </div>
      <div class="setting-control key-control">
        <div class="key-input-wrap">
          <input
            class="field-input compact-input mono-input"
            type={showKey ? 'text' : 'password'}
            bind:value={apiKeyInput}
            placeholder={store.aiKeyConfigured ? '已配置，输入新密钥可替换' : '输入 API 密钥'}
            aria-label="AI API 密钥"
            autocomplete="off"
            spellcheck="false"
          />
          <button
            class="icon-button key-eye"
            type="button"
            aria-label={showKey ? '隐藏密钥' : '显示密钥'}
            aria-pressed={showKey}
            onclick={() => (showKey = !showKey)}
          >
            {#if showKey}<EyeOff size="14" />{:else}<Eye size="14" />{/if}
          </button>
        </div>
        <div class="key-actions">
          <button
            class="btn btn-primary"
            disabled={!apiKeyInput.trim() || keySaving}
            onclick={onSaveKey}
          >
            保存密钥
          </button>
          {#if store.aiKeyConfigured}
            <button class="btn danger-outline" onclick={onClearKey}>
              {confirmClearKey ? '确认清除' : '清除密钥'}
            </button>
          {/if}
        </div>
        {#if !isTauri}
          <div class="key-hint">浏览器预览：密钥仅保存在当前会话，刷新后丢失。</div>
        {/if}
      </div>
    </div>
  </div>

  <div class="info-banner warning">
    <Info size="13" class="info-icon" />
    <span>图片只发送至用户自配端点，不写入 op_log、不持久化为任务附件、不同步。</span>
  </div>
</div>

<style>
  .compact-input {
    width: 150px;
  }
  .narrow-input {
    width: 70px;
    text-align: right;
  }
  .key-status {
    margin-left: 6px;
    padding: 1px 7px;
    border-radius: var(--radius-full);
    background: var(--color-border-2);
    color: var(--color-text-3);
    font-size: 9.5px;
    font-weight: var(--weight-semibold);
  }
  .key-status.is-set {
    background: var(--color-success-50);
    color: var(--color-success);
  }
  .key-control {
    flex-direction: column;
    align-items: stretch;
    gap: var(--space-2);
    min-width: 220px;
  }
  .key-input-wrap {
    display: flex;
    align-items: center;
    gap: var(--space-1);
  }
  .key-eye {
    flex-shrink: 0;
  }
  .key-actions {
    display: flex;
    justify-content: flex-end;
    gap: var(--space-2);
  }
  .key-hint {
    font-size: 10.5px;
    color: var(--color-text-3);
    text-align: right;
  }
</style>
