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


export async function mount(container) {
  await renderAccount(container);
  return null;
}
