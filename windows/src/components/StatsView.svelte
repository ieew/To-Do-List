<script lang="ts">
  import { Activity, CheckCircle2, Clock3, Sparkles } from 'lucide-svelte';
  import { store } from '../lib/store.svelte';
  import { isBranchEnabled } from '../lib/task-tree';
  import type { StatsRange } from '../lib/types';
  import { isOverdue } from '../lib/utils';

  const ranges: { value: StatsRange; label: string }[] = [
    { value: 'week', label: '本周' },
    { value: 'month', label: '本月' },
    { value: '30d', label: '近 30 天' },
    { value: 'all', label: '全部' }
  ];

  const rangeLabel = $derived(ranges.find((item) => item.value === store.statsRange)?.label ?? '全部');
  const total = $derived(store.rangeTasks.length);
  const done = $derived(store.rangeTasks.filter((t) => t.status === 'done').length);
  const pct = $derived(total === 0 ? 0 : Math.round((done / total) * 100));
  const overdue = $derived(store.rangeTasks.filter((t) => isOverdue(t)).length);
  const aiCount = $derived(store.rangeTasks.filter((t) => t.source === 'ai').length);

  const priorityCounts = $derived({
    high: store.rangeTasks.filter((t) => t.priority === 'high').length,
    mid: store.rangeTasks.filter((t) => t.priority === 'mid').length,
    low: store.rangeTasks.filter((t) => t.priority === 'low').length
  });

  const listStats = $derived(
    store.lists
      .filter((list) => !list.smart)
      .map((list) => {
        const tasks = store.rangeTasks.filter((t) => t.listId === list.id);
        return {
          ...list,
          total: tasks.length,
          done: tasks.filter((t) => t.status === 'done').length,
          /** 其中来自已关闭分支的数量：条形图上用半透明斜纹段标出。 */
          disabled: tasks.filter((t) => !isBranchEnabled(t)).length
        };
      })
  );

  const maxListTotal = $derived(Math.max(1, ...listStats.map((item) => item.total)));
  const maxPriority = $derived(Math.max(1, priorityCounts.high, priorityCounts.mid, priorityCounts.low));

  /**
   * 「显示已关闭」：与任务列表、日历共用同一个偏好 `store.showDisabledBranches`。
   *
   * 入口数字取自统计范围内被隐藏的部分，正好等于打开后各项数字的增幅。
   */
  const hiddenCount = $derived(store.hiddenBranchRangeTasks.length);

  /** 当前已计入统计的关闭分支任务数（开关打开时用来标注口径）。 */
  const disabledInRange = $derived(store.rangeTasks.filter((task) => !isBranchEnabled(task)).length);
</script>

<div class="main-scroll">
  <div class="stats-head">
    <div>
      <h2>统计视图</h2>
      <p>数据来自投影结果，并跟随侧栏当前选择范围（今天 / 全部 / 清单 / 标签）；完成率按「已完成 / 范围内任务」实时计算。</p>
    </div>
    <div class="stats-controls">
      <div class="segmented" role="tablist" aria-label="统计时间范围">
        {#each ranges as item (item.value)}
          <button
            class:is-active={store.statsRange === item.value}
            role="tab"
            aria-selected={store.statsRange === item.value}
            onclick={() => (store.statsRange = item.value)}
          >
            {item.label}
          </button>
        {/each}
      </div>
      <span class="fresh-chip"><Activity size="12" />{rangeLabel}</span>
      {#if store.showDisabledBranches}
        <button
          class="branch-flag is-on"
          title="收起被关闭分支里的任务"
          onclick={() => (store.showDisabledBranches = false)}
        >
          已显示关闭
        </button>
      {:else if hiddenCount > 0}
        <button
          class="branch-flag"
          title="关闭的分支默认不计入统计；打开后以半透明口径计入"
          onclick={() => (store.showDisabledBranches = true)}
        >
          显示已关闭 {hiddenCount}
        </button>
      {/if}
    </div>
  </div>

  <div class="stat-cards">
    <div class="stat-card accent">
      <div class="ring" style="background: conic-gradient(var(--color-primary) 0 {pct}%, #e2e8f0 {pct}% 100%);">
        <div class="ring-inner">{pct}%</div>
      </div>
      <div class="stat-card-text">
        <span class="stat-label">整体完成率</span>
        <strong>{done} / {total} 完成</strong>
        <span class="stat-hint">含已完成与待办任务</span>
      </div>
    </div>

    <div class="stat-card">
      <span class="stat-icon success"><CheckCircle2 size="16" /></span>
      <div class="stat-card-text">
        <span class="stat-label">已完成</span>
        <strong>{done} 项</strong>
        <span class="stat-hint">勾选后移入「已完成」分组</span>
      </div>
    </div>

    <div class="stat-card">
      <span class="stat-icon danger"><Clock3 size="16" /></span>
      <div class="stat-card-text">
        <span class="stat-label">已逾期</span>
        <strong>{overdue} 项</strong>
        <span class="stat-hint">截止时间早于当前时间</span>
      </div>
    </div>

    <div class="stat-card">
      <span class="stat-icon ai"><Sparkles size="16" /></span>
      <div class="stat-card-text">
        <span class="stat-label">AI 创建</span>
        <strong>{aiCount} 项</strong>
        <span class="stat-hint">source=ai，与人工操作在数据层等价</span>
      </div>
    </div>
  </div>

  {#if store.showDisabledBranches && disabledInRange > 0}
    <div class="branch-note">
      已计入 {disabledInRange} 项来自已关闭分支的任务；它们不参与提醒与进度，只在开关打开时进入统计。
    </div>
  {/if}

  <div class="panel-grid">
    <section class="chart-card">
      <div class="chart-head">
        <h3>清单分布</h3>
        <span>任务数 / 已完成</span>
      </div>
      <div class="bar-list">
        {#each listStats as item (item.id)}
          <div class="bar-row">
            <span class="bar-name">
              <span class="bar-dot" style="background:{item.color}"></span>
              {item.name}
            </span>
            <div class="bar-track">
              <span class="bar-fill" style="width:{(item.total / maxListTotal) * 100}%;background:{item.color}"></span>
              {#if item.disabled > 0}
                <span
                  class="bar-off"
                  style="width:{(item.disabled / maxListTotal) * 100}%"
                  title="{item.disabled} 项来自已关闭分支，半透明计入"></span>
              {/if}
              <span class="bar-done" style="width:{(item.done / maxListTotal) * 100}%"></span>
            </div>
            <span class="bar-value">{item.total} · {item.done}</span>
          </div>
        {/each}
      </div>
    </section>

    <section class="chart-card">
      <div class="chart-head">
        <h3>优先级分布</h3>
        <span>按任务数量</span>
      </div>
      <div class="priority-bars">
        <div class="priority-bar-row">
          <span class="bar-name"><span class="priority-dot high"></span>高</span>
          <div class="bar-track">
            <span class="bar-fill" style="width:{(priorityCounts.high / maxPriority) * 100}%;background:var(--color-danger)"></span>
          </div>
          <span class="bar-value">{priorityCounts.high}</span>
        </div>
        <div class="priority-bar-row">
          <span class="bar-name"><span class="priority-dot mid"></span>中</span>
          <div class="bar-track">
            <span class="bar-fill" style="width:{(priorityCounts.mid / maxPriority) * 100}%;background:var(--color-warning)"></span>
          </div>
          <span class="bar-value">{priorityCounts.mid}</span>
        </div>
        <div class="priority-bar-row">
          <span class="bar-name"><span class="priority-dot low"></span>低</span>
          <div class="bar-track">
            <span class="bar-fill" style="width:{(priorityCounts.low / maxPriority) * 100}%;background:var(--color-primary)"></span>
          </div>
          <span class="bar-value">{priorityCounts.low}</span>
        </div>
      </div>

      <div class="stats-note">原型阶段统计数据来自内存投影；接入 Rust 后由 `get_stats` 命令返回，前端不自行合并。</div>
    </section>
  </div>
</div>

<style>
  .main-scroll {
    flex: 1;
    min-height: 0;
    overflow-y: auto;
    padding: var(--space-4) var(--space-5) var(--space-6);
  }

  .stats-head {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: var(--space-4);
    padding: var(--space-2) 2px var(--space-4);
  }

  .stats-head h2 {
    margin: 0;
    font-size: var(--text-lg);
    font-weight: var(--weight-bold);
  }

  .stats-head p {
    margin: 6px 0 0;
    max-width: 580px;
    color: var(--color-text-2);
    font-size: var(--text-base);
    line-height: 1.65;
  }

  .stats-controls {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    flex-shrink: 0;
  }

  .fresh-chip {
    display: inline-flex;
    align-items: center;
    gap: 5px;
    padding: 4px 9px;
    border: 1px solid var(--color-border);
    border-radius: var(--radius-full);
    background: var(--color-card);
    color: var(--color-text-2);
    font-size: var(--text-sm);
    font-weight: var(--weight-medium);
    flex-shrink: 0;
  }

  /* 「显示已关闭」开关：本组件样式隔离，不能复用 Toolbar 里的同名类。 */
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

  .branch-note {
    margin-bottom: var(--space-3);
    padding: 7px 11px;
    border: 1px dashed var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-border-2);
    color: var(--color-text-2);
    font-size: var(--text-sm);
    opacity: 0.85;
  }

  .stat-cards {
    display: grid;
    grid-template-columns: repeat(4, minmax(0, 1fr));
    gap: var(--space-3);
  }

  .stat-card {
    display: flex;
    align-items: center;
    gap: var(--space-3);
    min-width: 0;
    padding: var(--space-4);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    background: var(--color-card);
    box-shadow: var(--shadow-sm);
  }

  .stat-card.accent {
    background: linear-gradient(135deg, #eff6ff 0%, #ecfdf5 100%);
    border-color: #e0e7ff;
  }

  .ring {
    width: 58px;
    height: 58px;
    flex-shrink: 0;
    border-radius: 50%;
    display: flex;
    align-items: center;
    justify-content: center;
  }

  .ring-inner {
    width: 44px;
    height: 44px;
    border-radius: 50%;
    display: flex;
    align-items: center;
    justify-content: center;
    background: var(--color-card);
    font-size: var(--text-base);
    font-weight: var(--weight-bold);
    color: var(--color-text);
  }

  .stat-icon {
    width: 34px;
    height: 34px;
    flex-shrink: 0;
    display: inline-flex;
    align-items: center;
    justify-content: center;
    border-radius: var(--radius-sm);
  }

  .stat-icon.success {
    background: var(--color-success-50);
    color: var(--color-success);
  }

  .stat-icon.danger {
    background: #fef2f2;
    color: var(--color-danger);
  }

  .stat-icon.ai {
    background: var(--color-ai-bg);
    color: var(--color-ai-fg);
  }

  .stat-card-text {
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }

  .stat-label {
    font-size: var(--text-sm);
    color: var(--color-text-3);
  }

  .stat-card-text strong {
    font-size: var(--text-lg);
    font-weight: var(--weight-bold);
    color: var(--color-text);
    white-space: nowrap;
  }

  .stat-hint {
    font-size: var(--text-xs);
    color: var(--color-text-3);
    line-height: 1.4;
  }

  .panel-grid {
    display: grid;
    grid-template-columns: 1.15fr 1fr;
    gap: var(--space-3);
    margin-top: var(--space-4);
  }

  .chart-card {
    padding: var(--space-4);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    background: var(--color-card);
  }

  .chart-head {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: var(--space-3);
    margin-bottom: var(--space-4);
  }

  .chart-head h3 {
    margin: 0;
    font-size: var(--text-md);
    font-weight: var(--weight-semibold);
  }

  .chart-head span {
    font-size: var(--text-xs);
    color: var(--color-text-3);
  }

  .bar-list {
    display: flex;
    flex-direction: column;
    gap: var(--space-3);
  }

  .bar-row,
  .priority-bar-row {
    display: flex;
    align-items: center;
    gap: var(--space-2);
  }

  .bar-name {
    width: 54px;
    flex-shrink: 0;
    display: inline-flex;
    align-items: center;
    gap: 5px;
    font-size: var(--text-sm);
    color: var(--color-text-2);
  }

  .bar-dot {
    width: 7px;
    height: 7px;
    border-radius: 50%;
    flex-shrink: 0;
  }

  .bar-track {
    position: relative;
    flex: 1;
    height: 8px;
    border-radius: var(--radius-full);
    background: var(--color-border-2);
    overflow: hidden;
  }

  .bar-fill {
    position: absolute;
    inset: 0 auto 0 0;
    border-radius: var(--radius-full);
    opacity: 0.45;
    transition: width var(--duration-progress) var(--ease-standard);
  }

  .bar-done {
    position: absolute;
    inset: 0 auto 0 0;
    border-radius: var(--radius-full);
    background: var(--color-success);
    transition: width var(--duration-progress) var(--ease-standard);
  }

  /* 来自已关闭分支的那一段：半透明斜纹，压在总长之上、完成段之下。 */
  .bar-off {
    position: absolute;
    inset: 0 auto 0 0;
    z-index: 1;
    opacity: 0.5;
    background-image: repeating-linear-gradient(
      45deg,
      var(--color-text-3) 0 2px,
      transparent 2px 4px
    );
  }

  .bar-value {
    width: 44px;
    flex-shrink: 0;
    text-align: right;
    font-family: var(--font-mono);
    font-size: 10.5px;
    color: var(--color-text-3);
  }

  .priority-bars {
    display: flex;
    flex-direction: column;
    gap: var(--space-4);
  }

  .priority-bar-row .bar-name {
    width: 44px;
  }

  .priority-bar-row .bar-track {
    height: 10px;
  }

  .stats-note {
    margin-top: var(--space-5);
    padding: var(--space-3);
    border: 1px dashed var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-bg);
    color: var(--color-text-3);
    font-size: var(--text-sm);
    line-height: 1.65;
  }

  @media (max-width: 1080px) {
    .stat-cards {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }

    .panel-grid {
      grid-template-columns: 1fr;
    }
  }

  :global(html[data-theme='dark']) .stat-card.accent {
    border-color: rgba(59, 130, 246, 0.25);
    background: rgba(59, 130, 246, 0.1);
  }

  :global(html[data-theme='dark']) .stat-icon.danger {
    background: rgba(239, 68, 68, 0.12);
  }
</style>
