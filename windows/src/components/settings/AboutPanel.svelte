<script lang="ts">
  import { onMount } from 'svelte';
  import { Info } from 'lucide-svelte';
  import { getVersion } from '@tauri-apps/api/app';
  // 面板结构样式（settings-panel / setting-group 等）来自共享文件：
  // 它们被 8 个面板共用，不能靠父组件的 scoped 样式穿过组件边界。
  import './settings-shared.css';

  // 版本号从 Tauri 运行时读（即 tauri.conf.json 的 version，也就是 exe 资源的版本）。
  // 之前是硬编码的字符串，改了 package.json / tauri.conf.json 也不会跟着变，
  // 导致 0.2.0 的包里关于页还显示 v0.1.0。
  let version = $state('');
  onMount(async () => {
    try {
      version = await getVersion();
    } catch {
      // 浏览器预览没有 Tauri 运行时，读不到就留空。
      version = '';
    }
  });
</script>

<!--
  「关于」面板：原本是 SettingsOverlay 里 2158 行的一部分，抽出时把版本号改成运行时读取。
  拆出的同时把 .about-hero / .about-mark / .build-chip / .about-list 四个
  仅此处使用的样式一起搬过来（Svelte 的 style 是组件级作用域，必须跟着走）。
  .info-banner / .info-icon 是跨面板共享的，留在父组件。
-->
<div class="settings-panel">
  <div class="about-hero">
    <div class="about-mark">✓</div>
    <div>
      <h3>待办清单</h3>
      <p>Windows 端{version ? ` · v${version}` : ''}</p>
    </div>
    <span class="build-chip">Tauri 2 · Svelte 5</span>
  </div>

  <div class="setting-group">
    <div class="setting-group-title">架构摘要</div>
    <div class="about-list">
      <div><strong>状态真相</strong><span>op_log 只追加，投影由确定性 reducer 得出。</span></div>
      <div><strong>冲突裁决</strong><span>字段级 LWW；标签与子任务 OR-Set add-wins。</span></div>
      <div><strong>前端约束</strong><span>不持久化业务数据，不实现合并与权限逻辑。</span></div>
      <div><strong>AI</strong><span>只生成普通 op，source=ai 仅用于审计。</span></div>
    </div>
  </div>

  <div class="info-banner">
    <Info size="13" class="info-icon" />
    <span>所有读写经 typed IPC commands，业务数据由 Rust 侧投影维护并落 SQLite。</span>
  </div>
</div>

<style>
  .about-hero {
    display: flex;
    align-items: center;
    gap: var(--space-3);
    margin-bottom: var(--space-4);
    padding: var(--space-4);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    background: var(--color-card);
  }
  .about-mark {
    width: 44px;
    height: 44px;
    flex-shrink: 0;
    display: flex;
    align-items: center;
    justify-content: center;
    border-radius: var(--radius-md);
    background: linear-gradient(135deg, var(--color-primary), var(--color-success));
    color: #fff;
    font-size: 20px;
    font-weight: var(--weight-bold);
  }
  .about-hero h3 {
    margin: 0;
    font-size: var(--text-lg);
    font-weight: var(--weight-bold);
  }
  .about-hero p {
    margin: 3px 0 0;
    font-size: var(--text-sm);
    color: var(--color-text-3);
  }
  .build-chip {
    margin-left: auto;
    padding: 3px 9px;
    border-radius: var(--radius-full);
    background: var(--color-primary-50);
    color: var(--color-primary);
    font-size: var(--text-sm);
    font-weight: var(--weight-semibold);
  }
  .about-list {
    display: flex;
    flex-direction: column;
  }
  .about-list div {
    display: flex;
    gap: var(--space-3);
    padding: 9px var(--space-4);
    border-bottom: 1px solid var(--color-border-2);
    font-size: var(--text-base);
  }
  .about-list div:last-child {
    border-bottom: none;
  }
  .about-list strong {
    width: 74px;
    flex-shrink: 0;
    font-weight: var(--weight-semibold);
    color: var(--color-text-2);
  }
  .about-list span {
    color: var(--color-text-3);
    line-height: 1.6;
  }
</style>