<script lang='ts'>
  import './settings-shared.css';
  import type { Settings } from '../../lib/types';

  // 提醒设置面板。draft 由父组件持有（未保存副本），这里只负责编辑；
  // 保存与 dirty 判定仍在父组件——避免每个面板各自复制一份保存逻辑。
  let { draft = $bindable() }: { draft: Settings } = $props();
</script>
<div class="settings-panel">
  <p class="panel-desc">提醒是设备本地态：last_fired_at 与 snooze_until 不进 op_log，不同步。</p>

  <div class="setting-group">
    <div class="setting-group-title">通知</div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">桌面通知</div>
        <div class="setting-desc">使用系统通知发送；关闭后只更新本地触发记录。</div>
      </div>
      <div class="setting-control">
        <label class="toggle">
          <input type="checkbox" bind:checked={draft.notifications} />
          <span class="toggle-track"><span class="toggle-thumb"></span></span>
        </label>
      </div>
    </div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">提前提醒</div>
        <div class="setting-desc">在提醒时间前多久触发第一条通知。</div>
      </div>
      <div class="setting-control">
        <select class="field-select compact-select" bind:value={draft.reminderLead}>
          <option value={5}>5 分钟</option>
          <option value={10}>10 分钟</option>
          <option value={15}>15 分钟</option>
          <option value={30}>30 分钟</option>
          <option value={60}>1 小时</option>
        </select>
      </div>
    </div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">免打扰</div>
        <div class="setting-desc">开启后时段内不弹系统通知；时段结束后合并补弹一次。</div>
      </div>
      <div class="setting-control">
        <label class="toggle">
          <input type="checkbox" bind:checked={draft.dndEnabled} />
          <span class="toggle-track"><span class="toggle-thumb"></span></span>
        </label>
      </div>
    </div>
    {#if draft.dndEnabled}
      <div class="setting-row">
        <div class="setting-label">
          <div class="setting-title">免打扰时段</div>
          <div class="setting-desc">支持跨天，例如 22:00 至 08:00。</div>
        </div>
        <div class="setting-control">
          <input
            class="field-input time-input"
            type="time"
            bind:value={draft.dndStart}
            aria-label="免打扰开始时间"
          />
          <span class="unit">至</span>
          <input
            class="field-input time-input"
            type="time"
            bind:value={draft.dndEnd}
            aria-label="免打扰结束时间"
          />
        </div>
      </div>
    {/if}
  </div>

  <div class="setting-group">
    <div class="setting-group-title">窗口与启动</div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">关闭到托盘</div>
        <div class="setting-desc">关闭主窗口时保留后台进程，提醒与同步继续运行；托盘菜单可退出。</div>
      </div>
      <div class="setting-control">
        <label class="toggle">
          <input type="checkbox" bind:checked={draft.closeToTray} />
          <span class="toggle-track"><span class="toggle-thumb"></span></span>
        </label>
      </div>
    </div>
    <div class="setting-row">
      <div class="setting-label">
        <div class="setting-title">开机自启</div>
        <div class="setting-desc">登录 Windows 后自动启动并驻留托盘。</div>
      </div>
      <div class="setting-control">
        <label class="toggle">
          <input type="checkbox" bind:checked={draft.autoStart} />
          <span class="toggle-track"><span class="toggle-thumb"></span></span>
        </label>
      </div>
    </div>
  </div>
</div>

<style>
  .compact-select {
    width: 118px;
    min-width: 0;
    padding-top: 5px;
    padding-bottom: 5px;
  }
  .time-input {
    width: 108px;
    text-align: center;
  }
  .unit {
    font-size: var(--text-sm);
    color: var(--color-text-3);
  }
</style>