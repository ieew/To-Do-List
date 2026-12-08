<script lang="ts">
  import { Info } from 'lucide-svelte';
  // 面板结构样式（settings-panel / setting-group / setting-row 等）来自共享文件：
  // 它们被多个面板共用，父组件的 scoped 样式穿不过组件边界。
  import './settings-shared.css';
  import type { Settings } from '../../lib/types';

  // 外观设置面板：主题 / 密度 / 侧栏宽度 / 便利贴透明度。
  // draft 与 sidebarDraft 都是父组件持有的未保存副本，这里只负责编辑；
  // dirty 判定与 store.saveSettings 仍留在父组件一处。
  let {
    draft = $bindable(),
    sidebarDraft = $bindable()
  }: { draft: Settings; sidebarDraft: number } = $props();
</script>

<div class="settings-panel">
  <p class="panel-desc">视觉参数全部来自设计令牌；切换主题会立即预览，保存后写入本地偏好。</p>

  <div class="setting-group">
    <div class="setting-group-title">主题</div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">颜色模式</div>
        <div class="setting-desc">暗色映射来自 design-tokens.md 1.4，MVP 不跟随系统自动切换。</div>
      </div>
      <div class="setting-control">
        <div class="segmented">
          <button class:is-active={draft.theme === 'light'} onclick={() => (draft.theme = 'light')}>浅色</button>
          <button class:is-active={draft.theme === 'dark'} onclick={() => (draft.theme = 'dark')}>暗色</button>
        </div>
      </div>
    </div>
  </div>

  <div class="setting-group">
    <div class="setting-group-title">布局</div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">界面密度</div>
        <div class="setting-desc">紧凑模式会缩小任务行内边距，适合小屏或高负载场景。</div>
      </div>
      <div class="setting-control">
        <div class="segmented">
          <button class:is-active={draft.density === 'comfortable'} onclick={() => (draft.density = 'comfortable')}>舒适</button>
          <button class:is-active={draft.density === 'compact'} onclick={() => (draft.density = 'compact')}>紧凑</button>
        </div>
      </div>
    </div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">侧栏宽度</div>
        <div class="setting-desc">也可直接拖动侧栏右边缘，双击手柄恢复 198px。</div>
      </div>
      <div class="setting-control">
        <input type="range" min="150" max="300" step="1" bind:value={sidebarDraft} aria-label="侧栏宽度" />
        <span class="range-value">{sidebarDraft}px</span>
      </div>
    </div>
  </div>

  <div class="setting-group">
    <div class="setting-group-title">便利贴</div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">底色透明度</div>
        <div class="setting-desc">
          调整便利贴卡片底色的不透明度，越低越能透出桌面；文字与控件保持不透明。
        </div>
      </div>
      <div class="setting-control">
        <input
          type="range"
          min="0"
          max="100"
          step="1"
          bind:value={draft.stickyOpacity}
          aria-label="便利贴底色透明度"
        />
        <span class="range-value">{draft.stickyOpacity}%</span>
      </div>
    </div>
  </div>

  <div class="info-banner">
    <Info size="13" class="info-icon" />
    <span>原型中侧栏宽度保存在内存；生产实现写入客户端 SQLite 本地偏好表，不进入 op_log。</span>
  </div>
</div>

<style>
  /*
    面板专属：.range-value、range 输入控件只在外观面板里出现。
    .segmented 的外壳与按钮底色在 app.css，这里只补本面板需要的按钮内部排版；
    同一条规则原本在父组件的 scoped style 里，跨不过组件边界，所以随面板一起搬来。
  */
  .segmented button {
    display: inline-flex;
    align-items: center;
    gap: 5px;
  }

  .range-value {
    min-width: 42px;
    text-align: right;
    font-family: var(--font-mono);
    font-size: 11.5px;
    font-weight: var(--weight-semibold);
    color: var(--color-text-2);
  }

  input[type='range'] {
    width: 110px;
    height: 4px;
    appearance: none;
    border-radius: var(--radius-full);
    background: var(--color-border);
    outline: none;
  }

  input[type='range']::-webkit-slider-thumb {
    appearance: none;
    width: 14px;
    height: 14px;
    border: 2px solid #fff;
    border-radius: 50%;
    background: var(--color-primary);
    box-shadow: 0 1px 3px rgba(0, 0, 0, 0.2);
    cursor: pointer;
  }
</style>
