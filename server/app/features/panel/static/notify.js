/* 通知、剪贴板、收件箱、设备与长期令牌。 */
import { state, api, escapeHtml, fmtDateTime, fmtRelative, toast, deviceId } from './core.js';
import { createChannel } from './mqtt.js';

const LEVEL_TEXT = ['静默', '极轻', '轻', '普通', '提醒', '较强', '强', '最强'];

const ui = {
  devices: [],
  apps: [],
  messages: [],
  channel: null,
  timer: null,
};

async function loadDevices() {
  const data = await api.get('/v1/dsh/devices');
  ui.devices = data.devices ?? [];
  return ui.devices;
}

function deviceOptions(selected, includeAll) {
  const items = includeAll ? '<option value="">全部设备</option>' : '';
  return (
    items +
    ui.devices
      .filter((d) => !d.revoked)
      .map(
        (d) =>
          `<option value="${escapeHtml(d.device_id)}"${
            d.device_id === selected ? ' selected' : ''
          }>${escapeHtml(d.name || d.device_id)}（${escapeHtml(d.platform || '未知')}）</option>`,
      )
      .join('')
  );
}

/* ------------------------------------------------------------ 发送通知 */

async function mountNotify(container) {
  container.innerHTML = `
    <div class="page-head">
      <div>
        <h1 class="page-title">发送通知</h1>
        <p class="page-sub">推给已注册的设备，等级只决定客户端的提醒方式</p>
      </div>
    </div>
    <div class="card">
      <div class="field">
        <label class="field-label" for="notify-title">标题</label>
        <input class="input" id="notify-title" maxlength="120" autocomplete="off" />
      </div>
      <div class="field">
        <label class="field-label" for="notify-body">正文</label>
        <textarea class="textarea" id="notify-body" maxlength="2000"></textarea>
      </div>
      <div class="field-row">
        <div class="field">
          <label class="field-label" for="notify-level">等级 <span id="notify-level-text">普通</span></label>
          <input type="range" id="notify-level" min="0" max="7" step="1" value="3" />
        </div>
        <div class="field">
          <label class="field-label" for="notify-target">目标设备</label>
          <select class="select" id="notify-target"><option value="">全部设备</option></select>
        </div>
      </div>
      <div class="field-row">
        <button class="btn btn-primary" id="notify-send" type="button">发送通知</button>
      </div>
    </div>
    <div class="card">
      <div class="card-title">本次会话发送记录</div>
      <div id="notify-log" class="empty">还没有发送过</div>
    </div>`;

  const level = container.querySelector('#notify-level');
  const levelText = container.querySelector('#notify-level-text');
  level.addEventListener('input', () => {
    levelText.textContent = LEVEL_TEXT[Number(level.value)] || '';
  });

  const target = container.querySelector('#notify-target');
  const send = container.querySelector('#notify-send');
  const log = container.querySelector('#notify-log');
  const logs = [];

  try {
    await loadDevices();
    target.innerHTML = deviceOptions('');
  } catch (err) {
    toast(err?.message || '加载设备失败', 'error');
  }

  const renderLog = () => {
    log.className = logs.length ? 'rows' : 'empty';
    log.innerHTML = logs.length
      ? logs
          .map(
            (item) =>
              `<div class="row-item"><div class="grow">
                <div class="row-title">${escapeHtml(item.title || '通知')}</div>
                <div class="row-sub mono">${escapeHtml(item.detail)}</div>
              </div><span class="badge badge-success">已发送</span></div>`,
          )
          .join('')
      : '还没有发送过';
  };

  send.addEventListener('click', async () => {
    const title = container.querySelector('#notify-title').value.trim();
    const body = container.querySelector('#notify-body').value;
    if (!title && !body) {
      toast('标题和正文至少填一项', 'error');
      return;
    }
    const payload = {};
    if (title) payload.title = title;
    if (body) payload.body = body;
    const request = {
      kind: 'notify',
      payload,
      level: Number(level.value),
    };
    if (target.value) request.device_id = target.value;
    send.disabled = true;
    try {
      const result = await api.post('/v1/dsh/push', request);
      logs.unshift({
        title,
        detail: `msg_id=${result.msg_id} · ${result.stored ? '已入队' : '实时投递'}${result.delivered ? ` · ${result.delivered}` : ''}`,
      });
      renderLog();
      container.querySelector('#notify-title').value = '';
      container.querySelector('#notify-body').value = '';
      toast('通知已发送');
    } catch (err) {
      toast(err?.message || '发送失败', 'error');
    } finally {
      send.disabled = false;
    }
  });
}

/* ------------------------------------------------------------ 发送剪贴板 */

async function mountClipboard(container) {
  container.innerHTML = `
    <div class="page-head">
      <div>
        <h1 class="page-title">发送剪贴板</h1>
        <p class="page-sub">默认实时转发给其他在线设备，离线设备收不到</p>
      </div>
    </div>
    <div class="card">
      <div class="field">
        <label class="field-label" for="clip-text">内容</label>
        <textarea class="textarea" id="clip-text" maxlength="32768" placeholder="粘贴要同步的文本…"></textarea>
      </div>
      <div class="field">
        <label class="field-label" for="clip-target">目标设备</label>
        <select class="select" id="clip-target"><option value="">全部其他在线设备</option></select>
      </div>
      <button class="btn btn-primary" id="clip-send" type="button">发送剪贴板</button>
    </div>`;

  const target = container.querySelector('#clip-target');
  const send = container.querySelector('#clip-send');
  try {
    await loadDevices();
    target.innerHTML = deviceOptions('');
  } catch (err) {
    toast(err?.message || '加载设备失败', 'error');
  }

  send.addEventListener('click', async () => {
    const text = container.querySelector('#clip-text').value;
    if (!text.trim()) {
      toast('内容不能为空', 'error');
      return;
    }
    const body = { text };
    if (target.value) body.device_id = target.value;
    send.disabled = true;
    try {
      const result = await api.post('/v1/dsh/clip', body);
      toast(
        result.delivered === 'dropped'
          ? '目标设备离线，剪贴板未送达'
          : result.delivered !== undefined
            ? '剪贴板已发出'
            : '剪贴板已发送',
      );
      container.querySelector('#clip-text').value = '';
    } catch (err) {
      toast(err?.message || '发送失败', 'error');
    } finally {
      send.disabled = false;
    }
  });
}

/* ------------------------------------------------------------ 收件箱 */

async function fetchInbox() {
  const data = await api.get('/v1/dsh/pull', { device_id: deviceId(), since: 0, limit: 100 });
  const messages = data.messages ?? [];
  if (messages.length) {
    const seqs = messages.map((m) => m.seq);
    try {
      await api.post('/v1/dsh/ack', { device_id: deviceId(), seqs });
    } catch {
      /* ack 失败会在下次 pull 重复出现，不影响阅读 */
    }
    const seen = new Set(ui.messages.map((m) => m.seq));
    for (const message of messages) {
      if (!seen.has(message.seq)) ui.messages.push(message);
    }
    ui.messages.sort((a, b) => b.seq - a.seq);
    if (ui.messages.length > 200) ui.messages.length = 200;
  }
  return messages.length;
}

function messageText(message) {
  const payload = message.payload || {};
  if (message.kind === 'clip') return payload.text || '';
  return payload.body || payload.title || JSON.stringify(payload);
}

function mountInbox(container) {
  container.innerHTML = `
    <div class="page-head">
      <div>
        <h1 class="page-title">收件箱</h1>
        <p class="page-sub">本设备（Web 面板）收到的通知与剪贴板，读取后自动确认</p>
      </div>
      <button class="btn" id="inbox-refresh" type="button">刷新</button>
    </div>
    <div class="card" id="inbox-card"><div class="empty">加载中…</div></div>`;

  const card = container.querySelector('#inbox-card');
  const refresh = async () => {
    try {
      await fetchInbox();
    } catch (err) {
      card.innerHTML = `<div class="empty">加载失败：${escapeHtml(err?.message || err)}</div>`;
      return;
    }
    if (!ui.messages.length) {
      card.innerHTML = '<div class="empty">收件箱是空的</div>';
      return;
    }
    card.innerHTML = `<div class="rows">${ui.messages
      .map(
        (m) => `
      <div class="row-item">
        <span class="badge ${m.kind === 'clip' ? '' : 'badge-warn'}">${m.kind === 'clip' ? '剪贴板' : '通知'}</span>
        <div class="grow">
          <div class="row-title">${escapeHtml(messageText(m) || '（空内容）')}</div>
          <div class="row-sub">${escapeHtml(fmtDateTime(new Date(m.created_at).toISOString()))} · #${m.seq} · ${escapeHtml(m.msg_id || '')}</div>
        </div>
      </div>`,
      )
      .join('')}</div>`;
  };

  container.querySelector('#inbox-refresh').addEventListener('click', refresh);
  refresh();

  const channel = createChannel({
    onMessage: (message) => {
      if (message?.t === 'sync') return;
      window.clearTimeout(ui.timer);
      ui.timer = window.setTimeout(() => refresh(), 500);
    },
    onState: () => {},
  });

  return () => {
    channel.close();
    window.clearTimeout(ui.timer);
    ui.messages = [];
  };
}

/* ------------------------------------------------------------ 设备 */

async function mountDevices(container) {
  container.innerHTML = `
    <div class="page-head">
      <div>
        <h1 class="page-title">设备列表</h1>
        <p class="page-sub">推送设备与登录会话；已吊销的设备不再显示</p>
      </div>
      <button class="btn" id="devices-refresh" type="button">刷新</button>
    </div>
    <div class="card">
      <div class="card-title">推送设备</div>
      <div id="devices-card"><div class="empty">加载中…</div></div>
    </div>
    <div class="card">
      <div class="card-title">登录会话</div>
      <div id="sessions-card"><div class="empty">加载中…</div></div>
    </div>`;

  const devicesCard = container.querySelector('#devices-card');
  const sessionsCard = container.querySelector('#sessions-card');

  const renderSessions = (allSessions) => {
    // 只列仍然有效的登录会话；已结束/已吊销的会话与已吊销设备一样不再展示。
    const sessions = allSessions.filter((s) => s.active);
    if (!sessions.length) {
      sessionsCard.innerHTML = '<div class="empty">暂无有效登录会话</div>';
      return;
    }
    sessionsCard.innerHTML = `
      <table class="table">
        <thead><tr><th>设备</th><th>平台</th><th>最近使用</th><th>过期时间</th><th></th></tr></thead>
        <tbody>
          ${sessions
            .slice(0, 20)
            .map((s) => {
              // 与「推送设备」同一套展示：可读名做主行，设备 id 做小字，平台单列。
              const id = s.device_id || '';
              const name = s.device_name || id || '未知设备';
              return `
            <tr>
              <td>
                ${escapeHtml(name)}
                ${id && id === deviceId() ? '<span class="badge">本机</span>' : ''}
                ${id && id !== name ? `<div class="row-sub mono">${escapeHtml(id)}</div>` : ''}
              </td>
              <td>${escapeHtml(s.platform || '—')}</td>
              <td>${escapeHtml(fmtRelative(s.last_used_at))}</td>
              <td>${escapeHtml(fmtDateTime(s.expires_at))}</td>
              <td style="text-align:right">${
                s.active
                  ? `<button class="btn btn-sm btn-danger" data-revoke-session="${escapeHtml(s.family_id)}" type="button">吊销</button>`
                  : ''
              }</td>
            </tr>`;
            })
            .join('')}
        </tbody>
      </table>${
        sessions.length > 20
          ? `<p class="row-sub" style="margin:8px 0 0">仅显示最近 20 条，共 ${sessions.length} 条有效会话</p>`
          : ''
      }`;
    sessionsCard.querySelectorAll('[data-revoke-session]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        if (!window.confirm('吊销后该设备需要重新登录，确认继续？')) return;
        btn.disabled = true;
        try {
          await api.del(`/v1/auth/sessions/${encodeURIComponent(btn.dataset.revokeSession)}`);
          toast('会话已吊销');
          await reload();
        } catch (err) {
          btn.disabled = false;
          toast(err?.message || '吊销失败', 'error');
        }
      });
    });
  };

  const reload = async () => {
    try {
      await loadDevices();
    } catch (err) {
      devicesCard.innerHTML = `<div class="empty">加载失败：${escapeHtml(err?.message || err)}</div>`;
    }
    if (!ui.devices.length) {
      devicesCard.innerHTML = '<div class="empty">还没有推送设备</div>';
    } else {
      devicesCard.innerHTML = `
        <table class="table">
          <thead><tr><th>名称</th><th>平台</th><th>状态</th><th>最近活跃</th><th></th></tr></thead>
          <tbody>
            ${ui.devices
              .map(
                (d) => `
              <tr>
                <td>
                  ${escapeHtml(d.name || d.device_id)}
                  ${d.device_id === deviceId() ? '<span class="badge">本机</span>' : ''}
                  <div class="row-sub mono">${escapeHtml(d.device_id)}</div>
                </td>
                <td>${escapeHtml(d.platform || '—')}</td>
                <td>${
                  d.online
                    ? '<span class="badge badge-success">在线</span>'
                    : '<span class="badge">离线</span>'
                }</td>
                <td>${escapeHtml(d.last_seen_at ? fmtRelative(new Date(d.last_seen_at).toISOString()) : '从未')}</td>
                <td style="text-align:right"><button class="btn btn-sm btn-danger" data-revoke="${escapeHtml(d.device_id)}" type="button">吊销</button></td>
              </tr>`,
              )
              .join('')}
          </tbody>
        </table>`;
      devicesCard.querySelectorAll('[data-revoke]').forEach((btn) => {
        btn.addEventListener('click', async () => {
          const target = btn.dataset.revoke;
          if (!window.confirm(`吊销设备 ${target}？该设备需要重新注册后才会继续收到推送。`)) return;
          btn.disabled = true;
          try {
            await api.post(`/v1/dsh/devices/${encodeURIComponent(target)}/revoke`);
            toast('设备已吊销');
            await reload();
          } catch (err) {
            btn.disabled = false;
            toast(err?.message || '吊销失败', 'error');
          }
        });
      });
    }

    try {
      const data = await api.get('/v1/auth/sessions');
      renderSessions(data.sessions ?? []);
    } catch (err) {
      sessionsCard.innerHTML = `<div class="empty">加载失败：${escapeHtml(err?.message || err)}</div>`;
    }
  };
  container.querySelector('#devices-refresh').addEventListener('click', reload);
  await reload();
}

/* ------------------------------------------------------------ 长期令牌 */

async function loadApps() {
  const data = await api.get('/v1/dsh/apps');
  ui.apps = data.apps ?? [];
  return ui.apps;
}

function scopeLabel(scope) {
  return { notify: '仅通知', clipboard: '仅剪贴板', both: '通知 + 剪贴板' }[scope] || scope;
}

async function mountTokens(container) {
  container.innerHTML = `
    <div class="page-head">
      <div>
        <h1 class="page-title">长期令牌</h1>
        <p class="page-sub">给自动化脚本用的推送凭证；明文只在创建时显示一次</p>
      </div>
    </div>
    <div class="grid-2">
      <div class="card">
        <div class="card-title">创建令牌</div>
        <div class="field">
          <label class="field-label" for="token-name">别名</label>
          <input class="input" id="token-name" maxlength="64" placeholder="比如：nas 备份脚本" autocomplete="off" />
        </div>
        <div class="field">
          <label class="field-label" for="token-scope">权限范围</label>
          <select class="select" id="token-scope">
            <option value="both">通知 + 剪贴板</option>
            <option value="notify">仅通知</option>
            <option value="clipboard">仅剪贴板</option>
          </select>
        </div>
        <button class="btn btn-primary" id="token-create" type="button">创建</button>
        <div id="token-secret" hidden></div>
      </div>
      <div class="card">
        <div class="card-title">说明</div>
        <p class="page-sub">调用 <span class="mono">POST /v1/dsh/push</span> 时把令牌放进请求头 <span class="mono">Authorization: Bearer &lt;token&gt;</span>。</p>
        <p class="page-sub">令牌只能代表你本人推送，撤销后立即失效；删除前请先确认没有脚本还在使用。</p>
      </div>
    </div>
    <div class="card">
      <div class="card-title">已有令牌</div>
      <div id="tokens-list"><div class="empty">加载中…</div></div>
    </div>`;

  const list = container.querySelector('#tokens-list');
  const secretBox = container.querySelector('#token-secret');

  const renderList = () => {
    const active = ui.apps.filter((a) => !a.revoked);
    if (!active.length) {
      list.innerHTML = '<div class="empty">还没有创建过令牌</div>';
      return;
    }
    list.innerHTML = `
      <table class="table">
        <thead><tr><th>别名</th><th>摘要</th><th>权限范围</th><th>创建时间</th><th>最近使用</th><th></th></tr></thead>
        <tbody>
          ${active
            .map(
              (a) => `
            <tr>
              <td>${escapeHtml(a.name)}</td>
              <td class="mono">${escapeHtml(a.token_prefix || '—')}…</td>
              <td>${escapeHtml(scopeLabel(a.scope))}</td>
              <td>${escapeHtml(fmtDateTime(new Date(a.created_at).toISOString()))}</td>
              <td>${escapeHtml(a.last_used_at ? fmtRelative(new Date(a.last_used_at).toISOString()) : '从未')}</td>
              <td style="text-align:right">
                <button class="btn btn-sm" data-rename="${escapeHtml(a.app_id)}" type="button">改名</button>
                <button class="btn btn-sm btn-danger" data-remove="${escapeHtml(a.app_id)}" type="button">撤销</button>
              </td>
            </tr>`,
            )
            .join('')}
        </tbody>
      </table>`;
    list.querySelectorAll('[data-rename]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const app = ui.apps.find((a) => a.app_id === btn.dataset.rename);
        const name = window.prompt('新的别名', app?.name || '');
        if (!name || name.trim() === app?.name) return;
        try {
          await api.patch(`/v1/dsh/apps/${encodeURIComponent(btn.dataset.rename)}`, { name: name.trim() });
          toast('已改名');
          await loadApps();
          renderList();
        } catch (err) {
          toast(err?.message || '改名失败', 'error');
        }
      });
    });
    list.querySelectorAll('[data-remove]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        if (!window.confirm('撤销后使用该令牌的脚本会立刻失效，确认撤销？')) return;
        btn.disabled = true;
        try {
          await api.del(`/v1/dsh/apps/${encodeURIComponent(btn.dataset.remove)}`);
          toast('令牌已撤销');
          await loadApps();
          renderList();
        } catch (err) {
          btn.disabled = false;
          toast(err?.message || '撤销失败', 'error');
        }
      });
    });
  };

  container.querySelector('#token-create').addEventListener('click', async () => {
    const name = container.querySelector('#token-name').value.trim();
    const scope = container.querySelector('#token-scope').value;
    if (!name) {
      toast('请填写别名', 'error');
      return;
    }
    const btn = container.querySelector('#token-create');
    btn.disabled = true;
    try {
      const result = await api.post('/v1/dsh/apps', { name, scope });
      secretBox.hidden = false;
      secretBox.innerHTML = `
        <div class="login-error" style="margin-top:12px">
          <div style="margin-bottom:8px">请立即复制并妥善保存，此令牌只显示这一次：</div>
          <div class="mono" id="token-value" style="word-break:break-all;color:var(--color-text)">${escapeHtml(result.token)}</div>
          <button class="btn btn-sm" id="token-copy" type="button" style="margin-top:8px">复制</button>
        </div>`;
      secretBox.querySelector('#token-copy').addEventListener('click', async () => {
        try {
          await navigator.clipboard.writeText(result.token);
          toast('已复制');
        } catch {
          toast('复制失败，请手动选中复制', 'error');
        }
      });
      container.querySelector('#token-name').value = '';
      await loadApps();
      renderList();
    } catch (err) {
      toast(err?.message || '创建失败', 'error');
    } finally {
      btn.disabled = false;
    }
  });

  await loadApps();
  renderList();
}

/* ------------------------------------------------------------ 入口 */

export async function mount(container, view) {
  ui.messages = [];
  // 旧链接兼容：登录会话已并入「设备列表」
  if (view === 'sessions') view = 'devices';
  if (view === 'notify') {
    await mountNotify(container);
    return null;
  }
  if (view === 'clipboard') {
    await mountClipboard(container);
    return null;
  }
  if (view === 'inbox') {
    return mountInbox(container);
  }
  if (view === 'devices') {
    await mountDevices(container);
    return null;
  }
  if (view === 'tokens') {
    await mountTokens(container);
    return null;
  }
  container.innerHTML = '<div class="empty">未知页面</div>';
  return null;
}
