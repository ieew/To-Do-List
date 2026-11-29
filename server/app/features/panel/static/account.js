/* 账户信息与登录会话。 */
import { state, api, escapeHtml, fmtDateTime, fmtRelative, toast, isAdmin } from './core.js';

async function renderAccount(container) {
  const user = state.user;
  container.innerHTML = `
    <div class="page-head">
      <div>
        <h1 class="page-title">账户信息</h1>
        <p class="page-sub">当前登录的账号与权限</p>
      </div>
    </div>
    <div class="grid-2">
      <div class="card">
        <div class="card-title">基本信息</div>
        <div class="rows">
          <div class="row-item"><div class="grow">
            <div class="row-title">${escapeHtml(user?.display_name || user?.username || '—')}</div>
            <div class="row-sub">@${escapeHtml(user?.username || '')}</div>
          </div></div>
          <div class="row-item"><div class="grow">
            <div class="row-title mono">${escapeHtml(user?.user_id || '')}</div>
            <div class="row-sub">用户 ID</div>
          </div></div>
          <div class="row-item"><div class="grow">
            <div class="row-title">${escapeHtml(user?.email || '未填写')}</div>
            <div class="row-sub">邮箱</div>
          </div></div>
          <div class="row-item"><div class="grow">
            <div class="row-title">${escapeHtml(fmtDateTime(user?.created_at))}</div>
            <div class="row-sub">注册时间</div>
          </div></div>
        </div>
      </div>
      <div class="card">
        <div class="card-title">角色与工作区</div>
        <div class="rows">
          <div class="row-item"><div class="grow">
            <div class="row-title">${isAdmin() ? '服务器管理员' : '普通用户'}</div>
            <div class="row-sub">${isAdmin() ? '可管理用户、邀请码与备份' : '仅能管理自己的设备、令牌与数据'}</div>
          </div></div>
          ${state.workspaces
            .map(
              (w) => `
            <div class="row-item"><div class="grow">
              <div class="row-title">${escapeHtml(w.name)}</div>
              <div class="row-sub mono">${escapeHtml(w.workspace_id)} · ${escapeHtml(w.role)} · ${w.member_count} 名成员</div>
            </div></div>`,
            )
            .join('')}
        </div>
      </div>
    </div>`;
}

async function renderSessions(container) {
  container.innerHTML = `
    <div class="page-head">
      <div>
        <h1 class="page-title">登录会话</h1>
        <p class="page-sub">按设备聚合，吊销后该设备需要重新登录</p>
      </div>
      <button class="btn" id="reload-sessions" type="button">刷新</button>
    </div>
    <div class="card" id="sessions-card"><div class="empty">加载中…</div></div>`;

  const card = container.querySelector('#sessions-card');
  const reload = async () => {
    card.innerHTML = '<div class="empty">加载中…</div>';
    try {
      const data = await api.get('/v1/auth/sessions');
      const sessions = data.sessions ?? [];
      if (!sessions.length) {
        card.innerHTML = '<div class="empty">暂无登录会话</div>';
        return;
      }
      card.innerHTML = `
        <table class="table">
          <thead>
            <tr><th>设备</th><th>创建时间</th><th>最近使用</th><th>过期时间</th><th>状态</th><th></th></tr>
          </thead>
          <tbody>
            ${sessions
              .map(
                (s) => `
              <tr>
                <td class="mono">${escapeHtml(s.device_id || '未知设备')}</td>
                <td>${escapeHtml(fmtDateTime(s.created_at))}</td>
                <td>${escapeHtml(fmtRelative(s.last_used_at))}</td>
                <td>${escapeHtml(fmtDateTime(s.expires_at))}</td>
                <td>${s.active ? '<span class="badge badge-success">有效</span>' : '<span class="badge">已结束</span>'}</td>
                <td style="text-align:right">${
                  s.active
                    ? `<button class="btn btn-sm btn-danger" data-revoke="${escapeHtml(s.family_id)}">吊销</button>`
                    : ''
                }</td>
              </tr>`,
              )
              .join('')}
          </tbody>
        </table>`;
      card.querySelectorAll('[data-revoke]').forEach((btn) => {
        btn.addEventListener('click', async () => {
          if (!window.confirm('吊销后该设备需要重新登录，确认继续？')) return;
          btn.disabled = true;
          try {
            await api.del(`/v1/auth/sessions/${encodeURIComponent(btn.dataset.revoke)}`);
            toast('会话已吊销');
            await reload();
          } catch (err) {
            btn.disabled = false;
            toast(err?.message || '吊销失败', 'error');
          }
        });
      });
    } catch (err) {
      card.innerHTML = `<div class="empty">加载失败：${escapeHtml(err?.message || err)}</div>`;
    }
  };

  container.querySelector('#reload-sessions').addEventListener('click', reload);
  await reload();
}

export async function mount(container, view) {
  if (view === 'sessions') {
    await renderSessions(container);
  } else {
    await renderAccount(container);
  }
  return null;
}
