/* Web 面板核心：会话、API 封装、路由与导航。 */
const REFRESH_KEY = 'panel.refresh';
const DEVICE_KEY = 'panel.device';
const WORKSPACE_KEY = 'panel.workspace';
const DEFAULT_VIEW = 'todo';

export const state = {
  tokens: null,
  user: null,
  capabilities: null,
  workspaces: [],
  workspaceId: null,
  deviceId: null,
  view: null,
};

/* ------------------------------------------------------------ 工具 */

export function escapeHtml(value) {
  return String(value ?? '').replace(
    /[&<>"']/g,
    (ch) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[ch],
  );
}

export function toast(message, kind = 'info') {
  const layer = document.getElementById('toast-layer');
  if (!layer) return;
  const el = document.createElement('div');
  el.className = kind === 'error' ? 'toast error' : 'toast';
  el.textContent = message;
  layer.appendChild(el);
  window.setTimeout(() => {
    el.style.opacity = '0';
    el.style.transition = 'opacity 200ms ease-out';
    window.setTimeout(() => el.remove(), 220);
  }, 2600);
}

/** 顶栏推送通道指示：'on' 在线、'off' 断开、null 未启用。 */
export function setSyncState(mode) {
  const dot = document.getElementById('sync-dot');
  if (!dot) return;
  dot.classList.remove('on', 'off');
  if (mode === 'on') {
    dot.classList.add('on');
    dot.title = '推送通道已连接';
  } else if (mode === 'off') {
    dot.classList.add('off');
    dot.title = '推送通道已断开，正在重连';
  } else {
    dot.title = '推送通道未连接';
  }
}

export function fmtDateTime(value) {
  if (!value) return '—';
  const d = new Date(value);
  if (Number.isNaN(d.getTime())) return String(value);
  const pad = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

export function fmtDate(value) {
  if (!value) return '';
  const d = new Date(value);
  if (Number.isNaN(d.getTime())) return String(value);
  const pad = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

export function fmtRelative(value) {
  if (!value) return '从未';
  const d = new Date(value);
  if (Number.isNaN(d.getTime())) return String(value);
  const diff = Date.now() - d.getTime();
  const minute = 60_000;
  if (diff < minute) return '刚刚';
  if (diff < 60 * minute) return `${Math.floor(diff / minute)} 分钟前`;
  if (diff < 24 * 60 * minute) return `${Math.floor(diff / (60 * minute))} 小时前`;
  return fmtDateTime(value);
}

export function randomId() {
  const c = globalThis.crypto;
  if (c && typeof c.randomUUID === 'function') {
    try {
      return c.randomUUID();
    } catch {
      /* 非安全上下文的实现可能抛错，走降级 */
    }
  }
  // crypto.randomUUID 只在安全上下文（https / localhost）可用；
  // 网页面板常以 http + 局域网 IP 访问，这里用 getRandomValues 生成 UUID v4。
  const bytes = new Uint8Array(16);
  if (c && typeof c.getRandomValues === 'function') {
    c.getRandomValues(bytes);
  } else {
    for (let i = 0; i < 16; i += 1) bytes[i] = Math.floor(Math.random() * 256);
  }
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

export function deviceId() {
  if (state.deviceId) return state.deviceId;
  let id = localStorage.getItem(DEVICE_KEY);
  if (!id) {
    id = `web-${randomId()}`;
    localStorage.setItem(DEVICE_KEY, id);
  }
  state.deviceId = id;
  return id;
}

export function isAdmin() {
  return Boolean(state.capabilities?.is_admin);
}

/* ------------------------------------------------------------ API */

let refreshing = null;

async function rawFetch(path, { method = 'GET', body, auth = true, query } = {}) {
  const url = query ? `${path}?${new URLSearchParams(query)}` : path;
  const headers = { Accept: 'application/json' };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (auth && state.tokens?.access_token) {
    headers.Authorization = `Bearer ${state.tokens.access_token}`;
  }
  return fetch(url, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
    credentials: 'same-origin',
  });
}

export async function request(path, options = {}) {
  const { auth = true, retry = true } = options;
  let res = await rawFetch(path, options);
  if (res.status === 401 && auth && retry && state.tokens?.refresh_token) {
    const renewed = await refreshTokens();
    if (renewed) {
      res = await rawFetch(path, { ...options, retry: false });
    }
  }
  const text = await res.text();
  let data = null;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = null;
    }
  }
  if (!res.ok) {
    const payload = data?.error ?? null;
    const err = new Error(payload?.message || `请求失败（HTTP ${res.status}）`);
    err.code = payload?.code || `http_${res.status}`;
    err.status = res.status;
    err.payload = data;
    if (res.status === 401 && auth && !retry) {
      clearSession();
    }
    throw err;
  }
  return data;
}

export const api = {
  get: (path, query) => request(path, { query }),
  post: (path, body) => request(path, { method: 'POST', body }),
  patch: (path, body) => request(path, { method: 'PATCH', body }),
  del: (path) => request(path, { method: 'DELETE' }),
  raw: rawFetch,
};

export async function refreshTokens() {
  const refresh = state.tokens?.refresh_token;
  if (!refresh) return false;
  if (refreshing) return refreshing;
  refreshing = (async () => {
    try {
      const res = await rawFetch('/v1/auth/refresh', {
        method: 'POST',
        body: { refresh_token: refresh },
        auth: false,
      });
      if (!res.ok) return false;
      const data = await res.json();
      const tokens = data?.tokens ?? data;
      if (!tokens?.access_token) return false;
      applyTokens(tokens);
      return true;
    } catch {
      return false;
    }
  })();
  try {
    return await refreshing;
  } finally {
    refreshing = null;
  }
}

function applyTokens(tokens) {
  state.tokens = tokens;
  localStorage.setItem(REFRESH_KEY, tokens.refresh_token);
}

export function clearSession() {
  state.tokens = null;
  state.user = null;
  state.capabilities = null;
  state.workspaces = [];
  localStorage.removeItem(REFRESH_KEY);
}

export async function signIn({ username, password, inviteCode, register }) {
  // device_name/platform 让「登录会话」列表和「推送设备」用同一套展示方式。
  const body = {
    username,
    password,
    device_id: deviceId(),
    device_name: 'Web 面板',
    platform: 'web',
  };
  if (register && inviteCode) body.invite_code = inviteCode;
  const data = await request(register ? '/v1/auth/register' : '/v1/auth/login', {
    method: 'POST',
    body,
    auth: false,
  });
  applyTokens(data.tokens);
  await loadContext();
  if (register && data.default_workspace_id) {
    state.workspaceId = data.default_workspace_id;
    localStorage.setItem(WORKSPACE_KEY, state.workspaceId);
  }
}

export async function signOut() {
  const refresh = state.tokens?.refresh_token;
  if (refresh) {
    try {
      await request('/v1/auth/logout', {
        method: 'POST',
        body: { refresh_token: refresh },
        auth: false,
      });
    } catch {
      /* 忽略：本地状态照常清理 */
    }
  }
  clearSession();
}

export async function loadContext() {
  const me = await request('/v1/auth/me');
  state.user = me.user;
  state.capabilities = await request('/v1/auth/capabilities');
  const list = await request('/v1/workspaces');
  state.workspaces = list.workspaces ?? [];
  const saved = localStorage.getItem(WORKSPACE_KEY);
  const known = state.workspaces.some((w) => w.workspace_id === saved);
  state.workspaceId = known ? saved : state.workspaces[0]?.workspace_id ?? null;
  if (!known && state.workspaceId) localStorage.setItem(WORKSPACE_KEY, state.workspaceId);
}

export function selectWorkspace(workspaceId) {
  state.workspaceId = workspaceId;
  localStorage.setItem(WORKSPACE_KEY, workspaceId);
  route();
}

/* ------------------------------------------------------------ 导航与路由 */

/* 设置页分区：清单页有自己的侧栏，由 todo.js 渲染。 */
const SETTINGS_GROUPS = [
  {
    title: '账号',
    items: [{ view: 'account', label: '账户信息' }],
  },
  {
    title: '推送与设备',
    items: [
      { view: 'notify', label: '发送通知' },
      { view: 'clipboard', label: '发送剪贴板' },
      { view: 'inbox', label: '收件箱' },
      { view: 'devices', label: '设备列表' },
      { view: 'tokens', label: '长期令牌' },
    ],
  },
  {
    // 仅管理员可见：普通用户连入口都不渲染
    title: '管理',
    adminOnly: true,
    items: [{ view: 'admin', label: '服务器管理' }],
  },
];

const VIEWS = {
  todo: 'todo',
  notify: 'notify',
  clipboard: 'notify',
  inbox: 'notify',
  devices: 'notify',
  tokens: 'notify',
  account: 'account',
  // 旧链接兼容：登录会话已并入「设备列表」
  sessions: 'notify',
  admin: 'admin',
};

const MODULES = {
  todo: () => import('./todo.js'),
  notify: () => import('./notify.js'),
  account: () => import('./account.js'),
  admin: () => import('./admin.js'),
};

let teardown = null;

function renderSettingsNav() {
  const nav = document.getElementById('settings-nav');
  if (!nav) return;
  const parts = [];
  for (const group of SETTINGS_GROUPS) {
    if (group.adminOnly && !isAdmin()) continue;
    parts.push('<div class="nav-group">');
    parts.push(`<div class="nav-title">${escapeHtml(group.title)}</div>`);
    for (const item of group.items) {
      const active = state.view === item.view ? ' active' : '';
      parts.push(
        `<button class="nav-item${active}" type="button" data-view="${item.view}">` +
          `<span class="side-label">${escapeHtml(item.label)}</span>` +
          '</button>',
      );
    }
    parts.push('</div>');
  }
  nav.innerHTML = parts.join('');
  nav.querySelectorAll('[data-view]').forEach((btn) => {
    btn.addEventListener('click', () => navigate(btn.dataset.view));
  });
}

function renderSettingsHeader() {
  const el = document.getElementById('settings-user');
  if (el) el.textContent = displayName();
}

function displayName() {
  const user = state.user;
  const name = user?.display_name || user?.username || '';
  return isAdmin() ? `${name} · 管理员` : name;
}

export function navigate(view) {
  const target = `#/${view}`;
  if (location.hash === target) {
    route();
  } else {
    location.hash = target;
  }
}

function showPage(page) {
  const app = document.getElementById('app');
  const settings = document.getElementById('settings-page');
  const isSettings = page === 'settings';
  if (app) app.hidden = isSettings;
  if (settings) settings.hidden = !isSettings;
}

async function route() {
  if (!state.tokens?.access_token) return;
  const raw = location.hash.replace(/^#\/?/, '') || DEFAULT_VIEW;
  const view = VIEWS[raw] ? raw : DEFAULT_VIEW;
  if (view !== raw) {
    location.hash = `#/${view}`;
    return;
  }
  state.view = view;
  const onSettings = view !== 'todo';
  showPage(onSettings ? 'settings' : 'app');
  if (onSettings) {
    renderSettingsNav();
    renderSettingsHeader();
  } else {
    renderTopbar();
  }
  const content = onSettings
    ? document.getElementById('settings-content')
    : document.getElementById('content');
  content.innerHTML = '<div class="empty">加载中…</div>';
  if (teardown) {
    try {
      teardown();
    } catch {
      /* 清理失败不影响切换 */
    }
    teardown = null;
  }
  try {
    const mod = await MODULES[VIEWS[view]]();
    teardown = (await mod.mount(content, view)) ?? null;
  } catch (err) {
    content.innerHTML =
      `<div class="empty">页面加载失败：${escapeHtml(err?.message || err)}</div>`;
  }
}

function renderTopbar() {
  const select = document.getElementById('workspace-select');
  if (select) {
    if (state.workspaces.length <= 1) {
      select.hidden = true;
    } else {
      select.hidden = false;
      select.innerHTML = state.workspaces
        .map((w) => {
          const selected = w.workspace_id === state.workspaceId ? ' selected' : '';
          return `<option value="${escapeHtml(w.workspace_id)}"${selected}>${escapeHtml(w.name)}</option>`;
        })
        .join('');
    }
  }
  const el = document.getElementById('topbar-user');
  if (el) {
    el.textContent = displayName();
    el.title = state.user?.username ? `@${state.user.username}` : '';
  }
}

function showLogin() {
  document.getElementById('app').hidden = true;
  document.getElementById('settings-page').hidden = true;
  document.getElementById('login-layer').hidden = false;
}

export async function enterApp() {
  document.getElementById('login-layer').hidden = true;
  renderTopbar();
  if (!location.hash) location.hash = `#/${DEFAULT_VIEW}`;
  await route();
}

export async function start() {
  deviceId();
  const { bindLoginForm } = await import('./login.js');
  bindLoginForm();
  document.getElementById('logout-btn').addEventListener('click', async () => {
    await signOut();
    setSyncState(null);
    showLogin();
  });
  document.getElementById('settings-btn')?.addEventListener('click', () => navigate('account'));
  document.getElementById('settings-back')?.addEventListener('click', () => navigate('todo'));
  document.getElementById('workspace-select')?.addEventListener('change', (event) => {
    selectWorkspace(event.target.value);
  });
  const refresh = localStorage.getItem(REFRESH_KEY);
  if (refresh) {
    state.tokens = { refresh_token: refresh };
    if (await refreshTokens()) {
      try {
        await loadContext();
        await enterApp();
        return;
      } catch {
        clearSession();
      }
    } else {
      clearSession();
    }
  }
  showLogin();
}

window.addEventListener('hashchange', () => {
  if (state.tokens?.access_token) route();
});

start().catch((err) => {
  const box = document.getElementById('login-error');
  if (box) {
    box.hidden = false;
    box.textContent = `初始化失败：${err?.message || err}`;
  }
});
