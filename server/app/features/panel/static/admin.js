/* 服务器管理：总览、用户、邀请码、备份。 */
import { state, api, escapeHtml, fmtDateTime, fmtRelative, toast, isAdmin } from './core.js';

const ui = {
  tab: 'overview',
  users: { items: [], total: 0, query: '', offset: 0, limit: 50 },
  invites: [],
  overview: null,
};

function stat(label, value) {
  return `<div class="card"><div class="muted">${escapeHtml(label)}</div><div class="page-title">${escapeHtml(String(value))}</div></div>`;
}

async function loadOverview() {
  ui.overview = await api.get('/v1/admin/overview');
}

async function loadUsers() {
  const data = await api.get('/v1/admin/users', {
    q: ui.users.query || undefined,
    limit: ui.users.limit,
    offset: ui.users.offset,
  });
  ui.users.items = data.users ?? [];
  ui.users.total = data.total ?? 0;
}

async function loadInvites() {
  const data = await api.get('/v1/admin/invites');
  ui.invites = data.invites ?? [];
}

function overviewHtml() {
  const o = ui.overview;
  if (!o) return '<div class="empty">加载中…</div>';
  return `
    <div class="grid-2">
      <div class="card"><div class="card-title">用户</div>
        <div class="rows">
          <div class="row-item"><span class="grow">总数</span><b>${o.users.total}</b></div>
          <div class="row-item"><span class="grow">启用</span><b>${o.users.active}</b></div>
          <div class="row-item"><span class="grow">禁用</span><b>${o.users.disabled}</b></div>
          <div class="row-item"><span class="grow">管理员</span><b>${o.users.admins}</b></div>
        </div>
      </div>
      <div class="card"><div class="card-title">邀请码</div>
        <div class="rows">
          <div class="row-item"><span class="grow">有效长期码</span><b>${o.invites.long_active}</b></div>
          <div class="row-item"><span class="grow">有效短期码</span><b>${o.invites.short_active}</b></div>
          <div class="row-item"><span class="grow">已使用</span><b>${o.invites.used}</b></div>
          <div class="row-item"><span class="grow">累计生成</span><b>${o.invites.total}</b></div>
        </div>
      </div>
      <div class="card"><div class="card-title">数据</div>
        <div class="rows">
          <div class="row-item"><span class="grow">工作区</span><b>${o.workspaces.total}</b></div>
          <div class="row-item"><span class="grow">操作日志条数</span><b>${o.ops.total}</b></div>
          <div class="row-item"><span class="grow">服务器协议版本</span><b class="mono">${escapeHtml(String(o.server.protocol_version))}</b></div>
        </div>
      </div>
      <div class="card"><div class="card-title">备份</div>
        <p class="page-sub">导出服务端数据库快照（仅管理员可用）。</p>
        <button class="btn btn-primary" id="admin-backup" type="button">立即备份</button>
      </div>
    </div>`;
}

function usersHtml() {
  const { items, total, query, offset, limit } = ui.users;
  const page = Math.floor(offset / limit) + 1;
  const pages = Math.max(1, Math.ceil(total / limit));
  return `
    <div class="card">
      <div class="field-row" style="align-items:flex-end">
        <div class="field" style="flex:1 1 260px">
          <label class="field-label" for="admin-user-q">搜索</label>
          <input class="input" id="admin-user-q" placeholder="用户名 / 显示名 / 邮箱" value="${escapeHtml(query)}" />
        </div>
        <button class="btn" id="admin-user-search" type="button">搜索</button>
      </div>
      <table class="table" style="margin-top:12px">
        <thead><tr><th>用户</th><th>邮箱</th><th>工作区</th><th>注册</th><th>管理员</th><th>状态</th><th></th></tr></thead>
        <tbody>
          ${items
            .map(
              (u) => `
            <tr>
              <td>${escapeHtml(u.display_name || u.username)}<div class="row-sub mono">${escapeHtml(u.username)}${u.user_id === state.user?.user_id ? ' · 我' : ''}</div></td>
              <td>${escapeHtml(u.email || '—')}</td>
              <td>${u.workspace_count}</td>
              <td>${escapeHtml(fmtDateTime(new Date(u.created_at).toISOString()))}</td>
              <td>${u.is_admin ? '<span class="badge badge-success">管理员</span>' : '<span class="badge">普通</span>'}</td>
              <td>${u.disabled ? '<span class="badge badge-danger">已禁用</span>' : '<span class="badge">正常</span>'}</td>
              <td style="text-align:right;white-space:nowrap">
                ${
                  u.user_id === state.user?.user_id
                    ? ''
                    : `<button class="btn btn-sm" data-admin="${escapeHtml(u.user_id)}" data-is-admin="${u.is_admin ? '1' : '0'}" type="button">${u.is_admin ? '撤管理员' : '设管理员'}</button>
                       <button class="btn btn-sm ${u.disabled ? '' : 'btn-danger'}" data-disable="${escapeHtml(u.user_id)}" data-disabled="${u.disabled ? '1' : '0'}" type="button">${u.disabled ? '启用' : '禁用'}</button>`
                }
              </td>
            </tr>`,
            )
            .join('') || '<tr><td colspan="7" class="empty">没有匹配的用户</td></tr>'}
        </tbody>
      </table>
      <div class="field-row" style="margin-top:12px;align-items:center">
        <span class="muted">共 ${total} 个用户 · 第 ${page} / ${pages} 页</span>
        <span class="grow"></span>
        <button class="btn btn-sm" id="admin-user-prev" type="button" ${offset === 0 ? 'disabled' : ''}>上一页</button>
        <button class="btn btn-sm" id="admin-user-next" type="button" ${offset + limit >= total ? 'disabled' : ''}>下一页</button>
      </div>
    </div>`;
}

function invitesHtml() {
  return `
    <div class="card">
      <div class="card-title">生成邀请码</div>
      <div class="field-row" style="align-items:flex-end">
        <div class="field">
          <label class="field-label" for="admin-invite-kind">类型</label>
          <select class="select" id="admin-invite-kind">
            <option value="long">长期（永久有效，一次性）</option>
            <option value="short">短期（6 小时有效，一次性）</option>
          </select>
        </div>
        <button class="btn btn-primary" id="admin-invite-create" type="button">生成</button>
      </div>
      <div id="admin-invite-secret" hidden></div>
    </div>
    <div class="card">
      <div class="card-title">邀请码列表</div>
      <table class="table">
        <thead><tr><th>邀请码</th><th>类型</th><th>状态</th><th>创建</th><th>过期</th><th>使用者</th><th></th></tr></thead>
        <tbody>
          ${ui.invites
            .map(
              (i) => `
            <tr>
              <td class="mono">${escapeHtml(i.code)}</td>
              <td>${i.kind === 'long' ? '长期' : '短期'}</td>
              <td>${
                i.active
                  ? '<span class="badge badge-success">可用</span>'
                  : i.revoked_at
                    ? '<span class="badge badge-danger">已撤销</span>'
                    : i.used_at
                      ? '<span class="badge">已使用</span>'
                      : '<span class="badge badge-warn">已过期</span>'
              }</td>
              <td>${escapeHtml(fmtRelative(new Date(i.created_at).toISOString()))}</td>
              <td>${escapeHtml(i.expires_at ? fmtDateTime(new Date(i.expires_at).toISOString()) : '永久')}</td>
              <td>${escapeHtml(i.used_by_name || i.used_by || '—')}</td>
              <td style="text-align:right">${
                i.active
                  ? `<button class="btn btn-sm btn-danger" data-invite-revoke="${escapeHtml(i.code_id)}" type="button">撤销</button>`
                  : ''
              }</td>
            </tr>`,
            )
            .join('') || '<tr><td colspan="7" class="empty">还没有邀请码</td></tr>'}
        </tbody>
      </table>
    </div>`;
}

function bindAdmin(container) {
  container.querySelectorAll('[data-tab]').forEach((btn) => {
    btn.addEventListener('click', () => {
      ui.tab = btn.dataset.tab;
      render(container);
    });
  });

  container.querySelectorAll('[data-admin]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const target = btn.dataset.admin;
      const makeAdmin = btn.dataset.isAdmin !== '1';
      btn.disabled = true;
      try {
        await api.patch(`/v1/admin/users/${encodeURIComponent(target)}`, { is_admin: makeAdmin });
        toast(makeAdmin ? '已设为管理员' : '已撤销管理员');
        await loadUsers();
        render(container);
      } catch (err) {
        btn.disabled = false;
        toast(err?.message || '操作失败', 'error');
      }
    });
  });

  container.querySelectorAll('[data-disable]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const target = btn.dataset.disable;
      const disable = btn.dataset.disabled !== '1';
      if (disable && !window.confirm('禁用后该用户所有 token 立即失效，确认？')) return;
      btn.disabled = true;
      try {
        await api.patch(`/v1/admin/users/${encodeURIComponent(target)}`, { disabled: disable });
        toast(disable ? '已禁用' : '已启用');
        await loadUsers();
        render(container);
      } catch (err) {
        btn.disabled = false;
        toast(err?.message || '操作失败', 'error');
      }
    });
  });

  const search = container.querySelector('#admin-user-search');
  if (search) {
    search.addEventListener('click', async () => {
      ui.users.query = container.querySelector('#admin-user-q').value.trim();
      ui.users.offset = 0;
      try {
        await loadUsers();
        render(container);
      } catch (err) {
        toast(err?.message || '加载失败', 'error');
      }
    });
  }
  const prev = container.querySelector('#admin-user-prev');
  if (prev) {
    prev.addEventListener('click', async () => {
      ui.users.offset = Math.max(0, ui.users.offset - ui.users.limit);
      await loadUsers();
      render(container);
    });
  }
  const next = container.querySelector('#admin-user-next');
  if (next) {
    next.addEventListener('click', async () => {
      ui.users.offset += ui.users.limit;
      await loadUsers();
      render(container);
    });
  }

  const createInvite = container.querySelector('#admin-invite-create');
  if (createInvite) {
    createInvite.addEventListener('click', async () => {
      const kind = container.querySelector('#admin-invite-kind').value;
      createInvite.disabled = true;
      try {
        const invite = await api.post('/v1/admin/invites', { kind });
        const box = container.querySelector('#admin-invite-secret');
        box.hidden = false;
        box.innerHTML = `
          <div class="login-error" style="margin-top:12px">
            <div style="margin-bottom:8px">邀请码已生成（${kind === 'long' ? '长期' : '6 小时短期'}，一次性）：</div>
            <div class="mono" style="word-break:break-all;color:var(--color-text)">${escapeHtml(invite.code)}</div>
          </div>`;
        await loadInvites();
        await render(container);
        const again = container.querySelector('#admin-invite-secret');
        if (again) {
          again.hidden = false;
          again.innerHTML = `
            <div class="login-error" style="margin-top:12px">
              <div style="margin-bottom:8px">邀请码已生成（${kind === 'long' ? '长期' : '6 小时短期'}，一次性）：</div>
              <div class="mono" style="word-break:break-all;color:var(--color-text)">${escapeHtml(invite.code)}</div>
            </div>`;
        }
      } catch (err) {
        toast(err?.message || '生成失败', 'error');
      } finally {
        createInvite.disabled = false;
      }
    });
  }

  container.querySelectorAll('[data-invite-revoke]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      if (!window.confirm('撤销后该邀请码立刻失效，确认？')) return;
      btn.disabled = true;
      try {
        await api.del(`/v1/admin/invites/${encodeURIComponent(btn.dataset.inviteRevoke)}`);
        toast('已撤销');
        await loadInvites();
        await render(container);
      } catch (err) {
        btn.disabled = false;
        toast(err?.message || '撤销失败', 'error');
      }
    });
  });

  const backup = container.querySelector('#admin-backup');
  if (backup) {
    backup.addEventListener('click', async () => {
      backup.disabled = true;
      try {
        const result = await api.post('/v1/admin/backup');
        toast(`备份完成：${result.path || '已生成'}`);
      } catch (err) {
        toast(err?.message || '备份失败', 'error');
      } finally {
        backup.disabled = false;
      }
    });
  }
}

async function render(container) {
  if (!isAdmin()) {
    container.innerHTML = '<div class="empty">你不是管理员，无法访问这一页</div>';
    return;
  }
  const tabs = [
    ['overview', '概览'],
    ['users', '用户'],
    ['invites', '邀请码'],
  ]
    .map(
      ([key, label]) =>
        `<button class="btn btn-sm ${ui.tab === key ? 'btn-primary' : ''}" data-tab="${key}" type="button">${label}</button>`,
    )
    .join('');

  let body = '';
  if (ui.tab === 'overview') {
    if (!ui.overview) await loadOverview();
    body = overviewHtml();
  } else if (ui.tab === 'users') {
    await loadUsers();
    body = usersHtml();
  } else {
    await loadInvites();
    body = invitesHtml();
  }

  container.innerHTML = `
    <div class="page-head">
      <div>
        <h1 class="page-title">服务器管理</h1>
        <p class="page-sub">管理员操作即时生效，不需要用户重新登录</p>
      </div>
      <div class="field-row">${tabs}</div>
    </div>
    ${body}`;
  bindAdmin(container);
}

export async function mount(container, view) {
  ui.tab = 'overview';
  ui.overview = null;
  ui.users = { items: [], total: 0, query: '', offset: 0, limit: 50 };
  try {
    await render(container);
  } catch (err) {
    container.innerHTML = `<div class="empty">加载失败：${escapeHtml(err?.message || err)}</div>`;
  }
  return null;
}
