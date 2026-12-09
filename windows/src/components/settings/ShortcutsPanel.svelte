<script lang="ts">
  import './settings-shared.css';

  // 快捷键一览：纯静态表格，数据本就集中在下面这个常量里。
  const shortcutRows: [string, string][] = [
    ['Esc', '关闭抽屉 / 对话框'],
    ['Ctrl + N', '新建任务'],
    ['Ctrl + F', '聚焦搜索'],
    ['Ctrl + Shift + T', '主窗口 ⇄ 便利贴'],
    ['Ctrl + ,', '打开设置'],
    ['Ctrl + Enter', '保存详情'],
    ['↑ / ↓', '在任务列表内移动焦点'],
    ['Enter', '打开焦点任务详情'],
    ['Space', '切换焦点任务完成态']
  ];
</script>

<div class="settings-panel">
  <p class="panel-desc">所有可点击元素支持 Tab 聚焦；焦点环为 0 0 0 2px primary-50。</p>
  <div class="setting-group">
    <table class="shortcut-table">
      <tbody>
        {#each shortcutRows as [keys, action] (keys)}
          <tr>
            <td>{action}</td>
            <td><span class="kbd">{keys}</span></td>
          </tr>
        {/each}
      </tbody>
    </table>
  </div>
</div>

<style>
  /* 仅本面板使用的表格样式；结构类在 settings-shared.css。 */
  .shortcut-table {
    width: 100%;
    border-collapse: collapse;
  }

  .shortcut-table tr {
    border-bottom: 1px solid var(--color-border-2);
  }

  .shortcut-table tr:last-child {
    border-bottom: none;
  }

  .shortcut-table td {
    padding: 9px var(--space-4);
    font-size: var(--text-base);
    color: var(--color-text-2);
  }

  .shortcut-table td:last-child {
    text-align: right;
  }
</style>