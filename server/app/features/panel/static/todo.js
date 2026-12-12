/* Web 待办：在线模式。读服务端投影、写 op 直推，MQTT 推送触发刷新。 */
import { state, api, escapeHtml, fmtDate, toast, setSyncState, randomId } from './core.js';
import { createChannel } from './mqtt.js';

const ALL = 'all';
// 已完成分组按范围保留：今天=最近 3 个自然日、普通清单/标签=最近 7 个自然日、全部=全部历史。
// 服务端单次最多返回 200 条已完成，超过时按完成时间倒序截断（已知限制）。
const COMPLETED_FETCH_LIMIT = 200;
const PRIORITY_LABEL = { high: '高', mid: '中', low: '低' };

const ui = {
  filter: ALL,
  search: '',
  lists: [],
  tags: [],
  tasks: [],
  role: '',
  requiresNative: false,
  showClosed: false,
  loading: false,
  doneLimit: 5,
  channel: null,
  syncTimer: null,
  editing: null,
  creating: false,
  refs: null,
  statusNote: '',
};

/* ------------------------------------------------------------ HLC 与 op */

let hlc = { physical: 0, counter: 0 };

function nextHlc() {
  const now = Date.now();
  if (now > hlc.physical) {
    hlc = { physical: now, counter: 0 };
  } else {
    hlc = { physical: hlc.physical, counter: hlc.counter + 1 };
  }
  return { physical_ms: hlc.physical, counter: hlc.counter, node_id: state.deviceId };
}

function makeOp(entityType, entityId, operation, field, value) {
  return {
    op_id: randomId(),
    workspace_id: state.workspaceId,
    entity_type: entityType,
    entity_id: entityId,
    actor_id: state.user.user_id,
    device_id: state.deviceId,
    operation,
    field,
    value,
    hlc: nextHlc(),
    source: 'human',
  };
}

function canEdit() {
  return !ui.requiresNative && (ui.role === 'owner' || ui.role === 'editor');
}

function childrenOf(taskId) {
  return ui.tasks.filter((task) => task.parent_id === taskId);
}

async function pushOps(ops) {
  if (!canEdit()) throw new Error('当前工作区在网页端为只读');
  const res = await api.post('/v1/sync/push', { device_id: state.deviceId, ops });
  const rejected = (res?.results ?? []).find((r) => r.status === 'rejected');
  if (rejected) {
    const message = rejected.error?.message || rejected.error?.code || '服务端拒绝了本次修改';
    throw new Error(message);
  }
  return res;
}

/* ------------------------------------------------------------ 页面骨架 */

function shellHtml() {
  return `
    <div class="list-page" id="list-page">
      <div class="list-main">
        <div class="list-head">
          <div>
            <h1 class="page-title" id="list-title">全部任务</h1>
            <p class="page-sub" id="todo-sub">—</p>
          </div>
          <div class="field-row">
            <input
              class="input search-input"
              id="todo-search"
              type="search"
              placeholder="搜索任务…"
              autocomplete="off"
            />
            <button class="btn btn-ghost" id="todo-refresh" type="button">刷新</button>
            <button class="btn btn-ghost" id="todo-closed" type="button" aria-pressed="false" hidden>显示关闭任务</button>
            <button class="btn btn-primary" id="todo-new" type="button" disabled>＋ 新建任务</button>
          </div>
        </div>
        <div class="progress-card" id="todo-progress"></div>
        <div id="todo-main"><div class="empty">加载中…</div></div>
      </div>
      <aside class="drawer" id="todo-drawer" hidden></aside>
    </div>`;
}

export async function mount(container) {
  container.innerHTML = shellHtml();
  ui.refs = {
    page: container.querySelector('#list-page'),
    title: container.querySelector('#list-title'),
    sub: container.querySelector('#todo-sub'),
    search: container.querySelector('#todo-search'),
    progress: container.querySelector('#todo-progress'),
    main: container.querySelector('#todo-main'),
    drawer: container.querySelector('#todo-drawer'),
    refresh: container.querySelector('#todo-refresh'),
    newTask: container.querySelector('#todo-new'),
    closed: container.querySelector('#todo-closed'),
  };
  ui.refs.refresh.addEventListener('click', () => load());
  ui.refs.newTask.addEventListener('click', () => openCreate());
  ui.showClosed = false;
  ui.refs.closed.addEventListener('click', () => {
    ui.showClosed = !ui.showClosed;
    renderList();
  });
  ui.refs.main.addEventListener('click', onListClick);
  ui.refs.search.addEventListener('input', () => {
    ui.search = ui.refs.search.value;
    renderList();
  });
  ui.search = '';

  ui.channel = createChannel({
    onState: (value) => {
      if (value === 'on') {
        setSyncState('on');
        ui.statusNote = '';
      } else if (value === 'disabled') {
        setSyncState(null);
        ui.statusNote = '服务器未启用推送，刷新需手动点击';
      } else {
        setSyncState('off');
        ui.statusNote = '推送通道重连中…';
      }
      renderSub();
    },
    onMessage: (message) => {
      if (message?.t !== 'sync') return;
      const workspaces = Array.isArray(message.ws) ? message.ws : [];
      if (workspaces.length && !workspaces.includes(state.workspaceId)) return;
      window.clearTimeout(ui.syncTimer);
      ui.syncTimer = window.setTimeout(() => load({ silent: true }), 400);
    },
    onError: () => {
      /* 状态由 onState 呈现，这里不重复弹提示 */
    },
  });

  await load();
  return () => {
    ui.channel?.close();
    ui.channel = null;
    window.clearTimeout(ui.syncTimer);
    setSyncState(null);
  };
}

/* ------------------------------------------------------------ 数据加载 */

async function load({ silent = false } = {}) {
  if (!state.workspaceId) {
    ui.refs.main.innerHTML = '<div class="empty">当前账号没有可用工作区</div>';
    return;
  }
  if (ui.loading) return;
  ui.loading = true;
  if (!silent) ui.refs.main.innerHTML = '<div class="empty">加载中…</div>';
  try {
    const query = {
      completed_limit: COMPLETED_FETCH_LIMIT,
      completed_offset: 0,
    };
    const [data, capability] = await Promise.all([
      api.get(`/v1/projections/${encodeURIComponent(state.workspaceId)}`, query),
      api.get('/v1/workspace/capabilities', { workspace_id: state.workspaceId })
        .catch((error) => {
          if (error.status === 404) return null;
          throw error;
        }),
    ]);
    ui.lists = data.lists ?? [];
    ui.tags = data.tags ?? [];
    ui.tasks = data.tasks ?? [];
    ui.role = data.role ?? '';
    ui.requiresNative = capability?.enforces_client_protocol === true;
    ui.refs.newTask.disabled = !canEdit();
    if (!ui.lists.some((l) => l.id === ui.filter) && !ui.filter.startsWith('tag:')) {
      ui.filter = ALL;
    }
    renderSidebar();
    renderList();
    renderSub();
  } catch (err) {
    ui.refs.main.innerHTML = `<div class="empty">加载失败：${escapeHtml(err?.message || err)}</div>`;
    if (!silent) toast(err?.message || '加载待办失败', 'error');
  } finally {
    ui.loading = false;
  }
}

function renderSub() {
  if (!ui.refs) return;
  const workspace = state.workspaces.find((w) => w.workspace_id === state.workspaceId);
  const label =
    ui.filter === ALL
      ? '全部任务'
      : ui.filter.startsWith('tag:')
        ? `#${ui.tags.find((t) => `tag:${t.id}` === ui.filter)?.name ?? ''}`
        : (ui.lists.find((l) => l.id === ui.filter)?.name ?? '清单');
  if (ui.refs.title) ui.refs.title.textContent = label;
  const parts = [];
  if (workspace?.name) parts.push(workspace.name);
  if (ui.role) parts.push(`角色 ${ui.role}`);
  if (ui.requiresNative) parts.push('此工作区在网页端只读，请在桌面端或 Android 修改');
  if (ui.role === 'viewer') parts.push('只读');
  if (ui.statusNote) parts.push(ui.statusNote);
  ui.refs.sub.textContent = parts.join(' · ');
}

/* ------------------------------------------------------------ 侧栏（清单与标签） */

function sideItem(filter, label, count, color) {
  const active = ui.filter === filter ? ' active' : '';
  const dot = color
    ? `<span class="side-dot" style="background:${escapeHtml(color)}"></span>`
    : '<span class="side-dot"></span>';
  return `<button class="nav-item${active}" type="button" data-filter="${escapeHtml(filter)}">
    ${dot}
    <span class="side-label">${escapeHtml(label)}</span>
    <span class="nav-count">${count}</span>
  </button>`;
}

function renderSidebar() {
  const sidebar = document.getElementById('sidebar');
  if (!sidebar) return;
  const openTasks = ui.tasks.filter((t) => t.status !== 'done' && t.effective_enabled !== false);
  const smartTodayId = ui.lists.find((l) => l.smart)?.id;
  // 侧栏计数统一为未完成数：完成任务后数字减 1。
  const countList = (listId) => {
    if (listId === ALL) return openTasks.length;
    if (smartTodayId && listId === smartTodayId) {
      return openTasks.filter((t) => hasStarted(t)).length;
    }
    return openTasks.filter((t) =>
      t.category_ids && t.category_ids.length ? t.category_ids.includes(listId) : t.list_id === listId,
    ).length;
  };
  const countTag = (tagId) =>
    openTasks.filter((t) => (t.tag_ids ?? []).includes(tagId) || (t.category_ids ?? []).includes(tagId)).length;
  const parts = [];
  parts.push('<div class="nav-group"><div class="nav-title">清单</div>');
  parts.push(sideItem(ALL, '全部', countList(ALL)));
  for (const list of ui.lists) {
    parts.push(sideItem(list.id, list.name, countList(list.id), list.color));
  }
  parts.push('</div>');
  const userTags = ui.tags.filter((tag) => tag.kind !== 'category');
  if (userTags.length) {
    parts.push('<div class="nav-group"><div class="nav-title">标签</div>');
    for (const tag of userTags) {
      parts.push(sideItem(`tag:${tag.id}`, `#${tag.name}`, countTag(tag.id), tag.color));
    }
    parts.push('</div>');
  }
  sidebar.innerHTML = parts.join('');
  sidebar.querySelectorAll('[data-filter]').forEach((btn) => {
    btn.addEventListener('click', () => {
      ui.filter = btn.dataset.filter;
      ui.doneLimit = 5;
      renderSidebar();
      renderList();
      renderSub();
    });
  });
}

function hasStarted(task) {
  if (!task.start_at) return true;
  const ms = Date.parse(task.start_at);
  return Number.isNaN(ms) ? true : ms <= Date.now();
}

/** 时间戳是否落在本地时区的今天（今日进度只用它）。 */
function isToday(iso) {
  if (!iso) return false;
  const value = new Date(iso);
  if (Number.isNaN(value.getTime())) return false;
  const now = new Date();
  return (
    value.getFullYear() === now.getFullYear() &&
    value.getMonth() === now.getMonth() &&
    value.getDate() === now.getDate()
  );
}

/** 时间戳是否落在本地时区的最近 days 个自然日内（今天、昨天……）。 */
function isWithinDays(iso, days) {
  if (!iso) return false;
  const value = new Date(iso);
  if (Number.isNaN(value.getTime())) return false;
  const now = new Date();
  const target = new Date(value.getFullYear(), value.getMonth(), value.getDate());
  const today = new Date(now.getFullYear(), now.getMonth(), now.getDate());
  const diff = Math.round((target - today) / 86_400_000);
  return diff <= 0 && diff > -days;
}

function visibleTasks() {
  let tasks = ui.tasks.filter((task) => ui.showClosed || task.effective_enabled !== false);
  const keyword = (ui.search || '').trim().toLowerCase();
  if (keyword) {
    tasks = tasks.filter(
      (t) =>
        (t.title || '').toLowerCase().includes(keyword) ||
        (t.notes || '').toLowerCase().includes(keyword),
    );
  }
  if (ui.filter.startsWith('tag:')) {
    const tagId = ui.filter.slice(4);
    tasks = tasks.filter((t) => (t.tag_ids ?? []).includes(tagId) || (t.category_ids ?? []).includes(tagId));
  } else if (ui.filter !== ALL) {
    const list = ui.lists.find((l) => l.id === ui.filter);
    if (list && list.smart) {
      // 智能清单「今天」= 已到开始时间的任务，不按 list_id 归属过滤。
      tasks = tasks.filter((t) => hasStarted(t));
    } else {
      tasks = tasks.filter((t) =>
        t.category_ids && t.category_ids.length ? t.category_ids.includes(ui.filter) : t.list_id === ui.filter,
      );
    }
  }
  return tasks;
}

function priorityLabel(priority) {
  return PRIORITY_LABEL[priority] || '中';
}

function taskHtml(task) {
  const done = task.status === 'done';
  const meta = [];
  if (task.due_at) meta.push(`${escapeHtml(fmtDate(task.due_at))} 截止`);
  if (task.remind_at) meta.push(`提醒 ${escapeHtml(fmtDate(task.remind_at))}`);
  if (task.notes) meta.push('有备注');
  const parent = findTask(task.parent_id);
  if (parent) meta.push(`所属 ${escapeHtml(parent.title)}`);
  if (task.effective_enabled === false) meta.push(task.branch_enabled === false ? '已关闭' : '上级关闭');
  // 分类是系统级标签：列表页按标签形式呈现，不存在时回退主分类 list_id。
  const categoryIds = (task.category_ids && task.category_ids.length ? task.category_ids : [task.list_id]).filter(Boolean);
  const categories = categoryIds
    .map((id) => ui.lists.find((l) => l.id === id))
    .filter(Boolean)
    .map((list) => `<span class="task-tag" data-kind="category">#${escapeHtml(list.name)}</span>`)
    .join('');
  const tags = (task.tag_ids ?? [])
    .map((id) => ui.tags.find((t) => t.id === id))
    .filter(Boolean)
    .map((tag) => `<span class="task-tag">#${escapeHtml(tag.name)}</span>`)
    .join('');
  return `
    <div class="task" data-task="${escapeHtml(task.id)}">
      <button class="task-check${done ? ' done' : ''}" type="button" data-toggle="${escapeHtml(task.id)}" aria-label="${done ? '取消完成' : '完成'}" ${!canEdit() || task.effective_enabled === false ? 'disabled' : ''}>${done ? '✓' : ''}</button>
      <div class="task-body">
        <div class="task-title${done ? ' done' : ''}">${escapeHtml(task.title || '未命名任务')}</div>
        ${meta.length || categories || tags ? `<div class="task-meta">${meta.join(' · ')}${categories}${tags}</div>` : ''}
      </div>
      ${task.priority && task.priority !== 'mid' ? `<span class="priority-dot ${escapeHtml(task.priority)}" title="优先级 ${priorityLabel(task.priority)}"></span>` : ''}
    </div>`;
}

function groupHtml(title, tasks) {
  if (!tasks.length) return '';
  return `<div class="group-head"><span class="group-title">${escapeHtml(title)}</span><span class="muted">${tasks.length}</span></div>${tasks.map(taskHtml).join('')}`;
}

function renderProgress(openCount, doneCount) {
  if (!ui.refs.progress) return;
  const total = openCount + doneCount;
  const percent = total ? Math.round((doneCount / total) * 100) : 0;
  ui.refs.progress.innerHTML = `
    <div class="progress-main">
      <div class="progress-label"><span>今日进度</span><span class="progress-value">${doneCount} / ${total} 完成 · ${percent}%</span></div>
      <div class="progress-bar"><div class="progress-fill" style="width:${percent}%"></div></div>
    </div>`;
}

function renderList() {
  const tasks = visibleTasks();
  const closedCount = ui.tasks.filter((task) => task.effective_enabled === false).length;
  ui.refs.closed.hidden = closedCount === 0;
  ui.refs.closed.setAttribute('aria-pressed', String(ui.showClosed));
  ui.refs.closed.textContent = ui.showClosed ? '隐藏关闭任务' : `显示 ${closedCount} 个关闭任务`;
  const keyword = (ui.search || '').trim();
  const open = tasks.filter((t) => t.status !== 'done');
  const closed = tasks.filter((t) => t.effective_enabled === false);
  const today = open.filter((t) => t.effective_enabled !== false && hasStarted(t));
  const later = open.filter((t) => t.effective_enabled !== false && !hasStarted(t));
  const isAll = ui.filter === ALL;
  const list = ui.lists.find((l) => l.id === ui.filter);
  // 已完成窗口：今天清单=最近 3 天、全部=全部历史、普通清单/标签=最近 7 天；搜索不受窗口限制。
  const windowDays = keyword ? null : isAll ? null : list && list.smart ? 3 : 7;
  const doneAll = tasks
    .filter(
      (t) =>
        t.status === 'done' && t.effective_enabled !== false && (windowDays === null || isWithinDays(t.completed_at, windowDays)),
    )
    .sort((a, b) => (Date.parse(b.completed_at) || 0) - (Date.parse(a.completed_at) || 0));
  const doneToday = doneAll.filter((t) => isToday(t.completed_at));
  renderProgress(today.length, doneToday.length);
  // 「全部」清单默认只渲染 doneLimit 条已完成，其余点「加载更多」每次追加 7 条。
  const limit = isAll && !keyword ? ui.doneLimit : doneAll.length;
  const shown = doneAll.slice(0, limit);
  const remaining = doneAll.length - shown.length;
  const parts = [
    groupHtml('今天', today),
    groupHtml('即将到来', later),
    groupHtml('已完成', shown),
    groupHtml('已关闭', closed),
  ].filter(Boolean);
  if (remaining > 0) {
    parts.push(
      `<button class="load-more" type="button" data-load-more>加载更多已完成（还剩 ${remaining} 条）</button>`,
    );
  }
  ui.refs.main.innerHTML = parts.length
    ? parts.join('')
    : '<div class="empty">还没有任务。点击右上角「新建任务」开始。</div>';
}

/* ------------------------------------------------------------ 交互 */

function findTask(taskId) {
  return ui.tasks.find((t) => t.id === taskId) || null;
}

async function onListClick(event) {
  const loadMore = event.target.closest('[data-load-more]');
  if (loadMore) {
    ui.doneLimit += 7;
    renderList();
    return;
  }
  const toggle = event.target.closest('[data-toggle]');
  if (toggle) {
    event.stopPropagation();
    const task = findTask(toggle.dataset.toggle);
    if (!task) return;
    toggle.disabled = true;
    try {
      const next = task.status === 'done' ? 'todo' : 'done';
      await pushOps([makeOp('task', task.id, 'set', 'status', next)]);
      await load({ silent: true });
    } catch (err) {
      toast(err?.message || '修改状态失败', 'error');
    } finally {
      toggle.disabled = false;
    }
    return;
  }
  const item = event.target.closest('[data-task]');
  if (item) openEdit(findTask(item.dataset.task));
}

function toLocalInput(value) {
  if (!value) return '';
  const d = new Date(value);
  if (Number.isNaN(d.getTime())) return '';
  const pad = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function fromLocalInput(value) {
  if (!value) return null;
  const d = new Date(value);
  return Number.isNaN(d.getTime()) ? null : d.toISOString();
}

function listOptions(selected) {
  return ui.lists
    .map((l) => `<option value="${escapeHtml(l.id)}"${l.id === selected ? ' selected' : ''}>${escapeHtml(l.name)}</option>`)
    .join('');
}

function priorityOptions(selected) {
  return ['high', 'mid', 'low']
    .map((p) => `<option value="${p}"${p === selected ? ' selected' : ''}>${PRIORITY_LABEL[p]}</option>`)
    .join('');
}

function closeDrawer() {
  ui.refs.drawer.hidden = true;
  ui.refs.drawer.innerHTML = '';
  ui.refs.page?.classList.remove('has-drawer');
  ui.editing = null;
  ui.creating = false;
}

// 分类 / 标签多选 chips（分类=系统级标签，任务至少一个分类）。
function chipGroup(id, items, selectedIds) {
  return `<div class="chip-group" id="${id}">${items
    .map((item) => {
      const on = (selectedIds ?? []).includes(item.id);
      return `<button class="chip${on ? ' is-on' : ''}" type="button" data-id="${escapeHtml(item.id)}">#${escapeHtml(item.name)}</button>`;
    })
    .join('')}</div>`;
}

function bindChipGroup(root, selector, atLeastOne) {
  const group = root.querySelector(selector);
  if (!group) return;
  group.addEventListener('click', (event) => {
    const chip = event.target.closest('.chip');
    if (!chip) return;
    const on = group.querySelectorAll('.chip.is-on');
    if (chip.classList.contains('is-on')) {
      if (atLeastOne && on.length === 1) {
        toast('任务至少需要一个分类', 'error');
        return;
      }
      chip.classList.remove('is-on');
    } else {
      chip.classList.add('is-on');
    }
  });
}

function selectedChips(root, selector) {
  return [...root.querySelectorAll(`${selector} .chip.is-on`)].map((chip) => chip.dataset.id);
}

function openCreate() {
  if (!canEdit()) return;
  if (!ui.lists.length) {
    toast('当前工作区还没有清单', 'error');
    return;
  }
  ui.creating = true;
  ui.editing = null;
  const drawer = ui.refs.drawer;
  drawer.hidden = false;
  ui.refs.page?.classList.add('has-drawer');
  drawer.innerHTML = `
    <div class="drawer-head">
      <h2 class="card-title">新建任务</h2>
      <button class="btn btn-ghost btn-sm" id="drawer-close" type="button">关闭</button>
    </div>
    <div class="drawer-body">
      <div class="field">
        <label class="field-label" for="drawer-title">标题</label>
        <input class="input" id="drawer-title" maxlength="500" autocomplete="off" />
      </div>
      <div class="field">
        <label class="field-label">分类（系统级，至少一个）</label>
        ${chipGroup('drawer-categories', ui.lists.filter((l) => !l.smart), [ui.lists.find((l) => !l.smart)?.id ?? ui.lists[0].id])}
      </div>
      <div class="field">
        <label class="field-label">附加标签</label>
        ${chipGroup('drawer-tags', ui.tags.filter((t) => t.kind !== 'category'), [])}
      </div>
      <div class="field">
        <label class="field-label" for="drawer-priority">优先级</label>
        <select class="select" id="drawer-priority">${priorityOptions('mid')}</select>
      </div>
      <div class="field">
        <label class="field-label" for="drawer-notes">备注</label>
        <textarea class="textarea" id="drawer-notes" maxlength="20000"></textarea>
      </div>
      <button class="btn btn-primary btn-block" id="drawer-save" type="button">创建</button>
    </div>`;
  drawer.querySelector('#drawer-close').addEventListener('click', closeDrawer);
  drawer.querySelector('#drawer-save').addEventListener('click', submitCreate);
  bindChipGroup(drawer, '#drawer-categories', true);
  bindChipGroup(drawer, '#drawer-tags');
  const input = drawer.querySelector('#drawer-title');
  input.focus();
  input.addEventListener('keydown', (event) => {
    if (event.key === 'Enter' && !event.shiftKey) {
      event.preventDefault();
      submitCreate();
    }
  });
}

async function submitCreate() {
  const drawer = ui.refs.drawer;
  const title = drawer.querySelector('#drawer-title').value.trim();
  if (!title) {
    toast('请填写任务标题', 'error');
    return;
  }
  const categories = selectedChips(drawer, '#drawer-categories');
  if (!categories.length) {
    toast('任务至少需要一个分类', 'error');
    return;
  }
  const tags = selectedChips(drawer, '#drawer-tags');
  const listId = categories[0];
  const priority = drawer.querySelector('#drawer-priority').value;
  const notes = drawer.querySelector('#drawer-notes').value;
  const now = new Date().toISOString();
  const order = Math.max(0, ...ui.tasks.map((t) => Number(t.order) || 0)) + 1;
  const taskId = `task-${randomId().slice(0, 8)}`;
  const ops = [
    makeOp('task', taskId, 'set', '__created', now),
    makeOp('task', taskId, 'set', 'title', title),
    makeOp('task', taskId, 'set', 'notes', notes),
    makeOp('task', taskId, 'set', 'start_at', now),
    makeOp('task', taskId, 'set', 'due_at', null),
    makeOp('task', taskId, 'set', 'remind_at', null),
    makeOp('task', taskId, 'set', 'priority', priority),
    makeOp('task', taskId, 'set', 'status', 'todo'),
    makeOp('task', taskId, 'set', 'list_id', listId),
    makeOp('task', taskId, 'set', 'order', order),
    ...categories.map((categoryId) => makeOp('task', taskId, 'add', '__tag', categoryId)),
    ...tags.map((tagId) => makeOp('task', taskId, 'add', '__tag', tagId)),
  ];
  const save = drawer.querySelector('#drawer-save');
  save.disabled = true;
  try {
    await pushOps(ops);
    closeDrawer();
    await load({ silent: true });
    toast('任务已创建');
  } catch (err) {
    toast(err?.message || '创建失败', 'error');
  } finally {
    save.disabled = false;
  }
}

function openEdit(task) {
  if (!task) return;
  ui.editing = task;
  ui.creating = false;
  const children = childrenOf(task.id);
  const parent = findTask(task.parent_id);
  const drawer = ui.refs.drawer;
  drawer.hidden = false;
  ui.refs.page?.classList.add('has-drawer');
  drawer.innerHTML = `
    <div class="drawer-head">
      <h2 class="card-title">任务详情</h2>
      <button class="btn btn-ghost btn-sm" id="drawer-close" type="button">关闭</button>
    </div>
    <div class="drawer-body">
      ${parent ? `<div class="field"><span class="field-label">所属任务</span><button class="btn btn-ghost" id="drawer-parent" type="button">${escapeHtml(parent.title)}</button></div>` : ''}
      ${task.effective_enabled === false ? '<p>此分支已暂停</p>' : ''}
      ${children.length ? `<div class="field">
        <span class="field-label">子任务</span>
        ${children.map((child) => `<button class="btn btn-ghost" type="button" data-open-child="${escapeHtml(child.id)}">
          ${escapeHtml(child.title)}${child.effective_enabled === false ? '（已暂停）' : ''}</button>`).join('')}
      </div>` : ''}
      <div class="field">
        <label class="field-label" for="drawer-title">标题</label>
        <input class="input" id="drawer-title" maxlength="500" value="${escapeHtml(task.title || '')}" autocomplete="off" />
      </div>
      <div class="field">
        <label class="field-label">分类（系统级，至少一个）</label>
        ${chipGroup('drawer-categories', ui.lists.filter((l) => !l.smart), (task.category_ids && task.category_ids.length ? task.category_ids : [task.list_id]))}
      </div>
      <div class="field">
        <label class="field-label">附加标签</label>
        ${chipGroup('drawer-tags', ui.tags.filter((t) => t.kind !== 'category'), task.tag_ids ?? [])}
      </div>
      <div class="field">
        <label class="field-label" for="drawer-priority">优先级</label>
        <select class="select" id="drawer-priority">${priorityOptions(task.priority)}</select>
      </div>
      <div class="field">
        <label class="field-label" for="drawer-start">开始时间</label>
        <input class="input" id="drawer-start" type="datetime-local" value="${toLocalInput(task.start_at)}" />
      </div>
      <div class="field">
        <label class="field-label" for="drawer-due">截止时间</label>
        <input class="input" id="drawer-due" type="datetime-local" value="${toLocalInput(task.due_at)}" />
      </div>
      <div class="field">
        <label class="field-label" for="drawer-notes">备注</label>
        <textarea class="textarea" id="drawer-notes" maxlength="20000">${escapeHtml(task.notes || '')}</textarea>
      </div>
      ${canEdit() ? `<div class="field-row">
        <button class="btn btn-primary" id="drawer-save" type="button">保存</button>
      </div>
      <details>
        <summary>删除任务</summary>
        <div class="field-row">
          <button class="btn btn-danger" data-delete-mode="promote" type="button">${children.length ? '仅删除当前任务' : '确认删除'}</button>
          ${children.length ? '<button class="btn btn-danger" data-delete-mode="cascade" type="button">删除整个分支</button>' : ''}
        </div>
      </details>` : ''}
    </div>`;
  drawer.querySelector('#drawer-close').addEventListener('click', closeDrawer);
  drawer.querySelector('#drawer-save')?.addEventListener('click', submitEdit);
  drawer.querySelector('#drawer-parent')?.addEventListener('click', () => openEdit(parent));
  drawer.querySelectorAll('[data-open-child]').forEach((button) =>
    button.addEventListener('click', () => openEdit(findTask(button.dataset.openChild))),
  );
  drawer.querySelectorAll('[data-delete-mode]').forEach((button) =>
    button.addEventListener('click', () => deleteTask(button.dataset.deleteMode)),
  );
  if (!canEdit()) {
    drawer.querySelectorAll('input, select, textarea, [data-chip-id]').forEach((control) => { control.disabled = true; });
  }
  bindChipGroup(drawer, '#drawer-categories', true);
  bindChipGroup(drawer, '#drawer-tags');
}

async function submitEdit() {
  const task = ui.editing;
  if (!task) return;
  const drawer = ui.refs.drawer;
  const title = drawer.querySelector('#drawer-title').value.trim();
  if (!title) {
    toast('请填写任务标题', 'error');
    return;
  }
  const categories = selectedChips(drawer, '#drawer-categories');
  if (!categories.length) {
    toast('任务至少需要一个分类', 'error');
    return;
  }
  const tags = selectedChips(drawer, '#drawer-tags');
  const listId = categories[0];
  const priority = drawer.querySelector('#drawer-priority').value;
  const notes = drawer.querySelector('#drawer-notes').value;
  const startAt = fromLocalInput(drawer.querySelector('#drawer-start').value);
  const dueAt = fromLocalInput(drawer.querySelector('#drawer-due').value);
  const ops = [];
  const maybe = (field, value, current) => {
    if (value !== current) ops.push(makeOp('task', task.id, 'set', field, value));
  };
  maybe('title', title, task.title || '');
  maybe('list_id', listId, task.list_id);
  maybe('priority', priority, task.priority);
  maybe('notes', notes, task.notes || '');
  maybe('start_at', startAt, task.start_at || null);
  maybe('due_at', dueAt, task.due_at || null);
  const beforeCategories = (task.category_ids && task.category_ids.length ? task.category_ids : [task.list_id]).filter(Boolean);
  beforeCategories
    .filter((id) => !categories.includes(id))
    .forEach((id) => ops.push(makeOp('task', task.id, 'remove', '__tag', id)));
  categories
    .filter((id) => !beforeCategories.includes(id))
    .forEach((id) => ops.push(makeOp('task', task.id, 'add', '__tag', id)));
  const beforeTags = task.tag_ids ?? [];
  beforeTags
    .filter((id) => !tags.includes(id))
    .forEach((id) => ops.push(makeOp('task', task.id, 'remove', '__tag', id)));
  tags
    .filter((id) => !beforeTags.includes(id))
    .forEach((id) => ops.push(makeOp('task', task.id, 'add', '__tag', id)));
  if (!ops.length) {
    toast('没有需要保存的修改');
    return;
  }
  const save = drawer.querySelector('#drawer-save');
  save.disabled = true;
  try {
    await pushOps(ops);
    closeDrawer();
    await load({ silent: true });
    toast('已保存');
  } catch (err) {
    toast(err?.message || '保存失败', 'error');
  } finally {
    save.disabled = false;
  }
}

async function deleteTask(mode) {
  const task = ui.editing;
  if (!task || !canEdit()) return;
  const message = mode === 'cascade' ? '确定删除整个分支及其下级任务？' : '确定仅删除当前任务？';
  if (!window.confirm(message)) return;
  try {
    await api.post(`/v1/tasks/${encodeURIComponent(task.id)}/delete-branch`, {
      workspace_id: state.workspaceId,
      mode,
      command_id: randomId(),
      expected_child_ids: childrenOf(task.id).map((child) => child.id),
    });
    closeDrawer();
    await load({ silent: true });
    toast('任务已删除');
  } catch (err) {
    toast(err?.message || '删除失败', 'error');
  }
}
