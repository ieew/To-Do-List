<script lang="ts">
  import {
    AlertTriangle,
    ArrowLeftRight,
    ChevronDown,
    ChevronRight,
    KeyRound,
    Pause,
    Play,
    Plus,
    RefreshCw,
    ShieldCheck,
    Smartphone,
    Timer,
    Trash2,
    Zap
  } from 'lucide-svelte';
  import { errorMessage, ipc, isTauri } from '../lib/ipc';
  import {
    needsRequestPolling,
    pendingRequestOf,
    plansAwaitingRequests,
    queuedRequestHint,
    queuedRequestOf,
    requestStatusLabel
  } from '../lib/recurrence-requests';
  import { store } from '../lib/store.svelte';
  import type {
    DeviceKeyInfo,
    RecurrenceCandidateStatus,
    RecurrencePlan,
    RecurrenceRequest,
    RecurrenceRun
  } from '../lib/types';
  import { pad2 } from '../lib/utils';
  import RecurrenceCreateForm from './RecurrenceCreateForm.svelte';
  import RecurrenceSchedulePreview from './RecurrenceSchedulePreview.svelte';

  /**
   * 重演计划面板：计划状态、额度、执行方与轮次都以服务端 HTTP 为准（不是 op 投影）。
   * 所有写操作都走 Rust 命令，前端不直接访问网络或数据库。
   */

  const STATUS_LABEL: Record<string, string> = {
    active: '进行中',
    pause_requested: '暂停等待确认',
    paused: '已暂停',
    exhausted: '额度已用完',
    blocked: '已阻塞',
    transferring: '执行方交接中'
  };

  const RUN_STATUS_LABEL: Record<string, string> = {
    submitted: '已提交',
    generated: '已生成'
  };

  /**
   * 等待态轮询间隔（毫秒）。
   *
   * 执行设备上线后状态由服务端改变，客户端只能靠轮询发现；25 秒是「用户不会
   * 觉得卡住」与「别把服务端刷爆」之间的折中，落在任务要求的 20–30 秒区间内。
   */
  const REQUEST_POLL_INTERVAL_MS = 25_000;

  function statusLabel(status: string): string {
    return STATUS_LABEL[status] ?? status;
  }

  function runStatusLabel(status: string | null): string {
    if (!status) return '—';
    return RUN_STATUS_LABEL[status] ?? status;
  }

  /** 状态色调：进行中=绿，等待类=黄，停止类=红。 */
  function statusTone(status: string): 'ok' | 'warn' | 'danger' {
    if (status === 'active') return 'ok';
    if (status === 'paused' || status === 'pause_requested' || status === 'transferring') return 'warn';
    return 'danger';
  }

  function formatMs(ms: number | null): string {
    if (!ms) return '—';
    const date = new Date(ms);
    return (
      `${date.getFullYear()}-${pad2(date.getMonth() + 1)}-${pad2(date.getDate())} ` +
      `${pad2(date.getHours())}:${pad2(date.getMinutes())}`
    );
  }

  function shortId(value: string | null): string {
    if (!value) return '—';
    return value.length > 18 ? `${value.slice(0, 10)}…${value.slice(-4)}` : value;
  }

  function triggerText(plan: RecurrencePlan): string {
    if (plan.plan.trigger !== 'cron') return '手动触发';
    const cron = plan.plan.cron ?? '未配置';
    return plan.plan.timezone ? `Cron ${cron}（${plan.plan.timezone}）` : `Cron ${cron}`;
  }

  function quotaText(plan: RecurrencePlan): string {
    return plan.plan.count_limit < 0
      ? `${plan.count_used} / 不限`
      : `${plan.count_used} / ${plan.plan.count_limit}`;
  }

  function remainingText(plan: RecurrencePlan): string {
    if (plan.plan.count_limit < 0) return '不限额';
    const left = Math.max(0, plan.plan.count_limit - plan.count_used);
    return left === 0 ? '已用尽' : `剩 ${left} 次`;
  }

  /** 候选状态色调：受理=绿，ID 冲突草稿=红，生成或提交失败=黄。 */
  function candidateTone(candidate: RecurrenceCandidateStatus | null): 'ok' | 'warn' | 'danger' {
    if (!candidate) return 'warn';
    if (candidate.outcome === 'accepted') return 'ok';
    if (candidate.outcome === 'draft') return 'danger';
    return 'warn';
  }

  /**
   * 候选状态一句话：生成成功、失败原因或失败草稿摘要。
   * 只展示节点数、模板修订与错误码，不把任务正文写进界面日志。
   */
  function candidateText(candidate: RecurrenceCandidateStatus | null): string {
    if (!candidate) return '尚未生成本轮候选';
    if (candidate.outcome === 'accepted') {
      const revision = candidate.revision == null ? '' : `，模板修订 ${candidate.revision}`;
      return `已生成并受理（${candidate.nodeCount} 个节点${revision}，${formatMs(
        candidate.generatedAtMs
      )}）`;
    }
    const reason = candidate.code ? `${candidate.message}（${candidate.code}）` : candidate.message;
    if (candidate.outcome === 'draft') {
      const ids = candidate.draft ? Object.keys(candidate.draft.idMap).length : 0;
      return (
        `候选 ID 冲突，已留作失败草稿（${candidate.nodeCount} 个节点 / ${ids} 个 ID，` +
        `${formatMs(candidate.generatedAtMs)}）：${reason}；不会自动重试`
      );
    }
    return candidate.generated ? `已生成但提交被拒：${reason}` : `生成失败：${reason}`;
  }

  let device = $state<DeviceKeyInfo | null>(null);
  let showCreate = $state(false);
  let createMountId = $state('');
  let deadlinePlanId = $state<string | null>(null);
  let deadlineDraft = $state('');
  let showDevice = $state(false);
  const role = $derived(store.members.find((member) => member.id === store.currentUserId)?.role);
  const canWrite = $derived(role === 'owner' || role === 'editor');

  $effect(() => {
    const target = store.recurrenceMountId;
    if (!target) return;
    createMountId = target;
    showCreate = true;
    store.recurrenceMountId = null;
  });
  let plans = $state<RecurrencePlan[]>([]);
  let loading = $state(false);
  let busyKey = $state<string | null>(null);
  let errorText = $state<string | null>(null);
  let expanded = $state<Record<string, boolean>>({});
  let runsByPlan = $state<Record<string, RecurrenceRun[]>>({});
  let quotaDraft = $state<Record<string, string>>({});
  let transferOpen = $state<Record<string, boolean>>({});
  let transferTarget = $state<Record<string, string>>({});
  /** plan_id → 最近一次本地候选结果（设备执行前在本机展开的任务树）。 */
  let candidatesByPlan = $state<Record<string, RecurrenceCandidateStatus>>({});
  /** plan_id → 待处理的手动请求（执行设备不是本机时的等待态）。 */
  let requestsByPlan = $state<Record<string, RecurrenceRequest[]>>({});

  const workspaceId = $derived(store.activeWorkspaceId);
  const localDeviceId = $derived(device?.deviceId ?? null);
  /** 本机调度状态：只对「执行方是本机」的计划自动提交，状态由 Rust 循环写入。 */
  const scheduler = $derived(device?.scheduler ?? null);

  function executorText(plan: RecurrencePlan): string {
    if (plan.executor_kind === 'server') return '服务器';
    const id = plan.executor_id ?? '未知设备';
    return localDeviceId && localDeviceId === id ? `本机（${id}）` : `设备 ${id}`;
  }

  function isLocalExecutor(plan: RecurrencePlan): boolean {
    return plan.executor_kind === 'device' && !!localDeviceId && plan.executor_id === localDeviceId;
  }

  /** 统一处理忙碌态、错误与提示，避免每个按钮重复 try/catch。 */
  async function guarded(key: string, action: () => Promise<void>): Promise<void> {
    if (busyKey) return;
    busyKey = key;
    errorText = null;
    try {
      await action();
    } catch (error) {
      errorText = errorMessage(error);
      store.showToast(errorText, 'error');
    } finally {
      busyKey = null;
    }
  }

  async function loadDevice(): Promise<void> {
    if (!isTauri) return;
    device = await ipc.recurrenceDeviceInfo();
  }

  async function loadPlans(): Promise<void> {
    if (!isTauri) return;
    // 未登录时不请求：计划接口需要登录态，直接请求只会把「请先登录」当成错误显示。
    if (!store.isSignedIn) {
      plans = [];
      return;
    }
    loading = true;
    try {
      const result = await ipc.recurrencePlanList(workspaceId);
      plans = result.plans ?? [];
      errorText = null;
    } catch (error) {
      errorText = errorMessage(error);
      plans = [];
    } finally {
      loading = false;
    }
  }

  async function refreshAll(): Promise<void> {
    await guarded('refresh', async () => {
      await loadDevice();
      await loadPlans();
      await loadCandidates();
      await Promise.all(plans.map((plan) => loadRequests(plan)));
    });
  }

  async function ensureDevice(force: boolean): Promise<void> {
    await guarded('device', async () => {
      await ipc.ensureDeviceKey(force);
      await loadDevice();
      store.showToast('已登记本机设备公钥');
    });
  }

  async function proveDevice(force: boolean): Promise<void> {
    await guarded('proof', async () => {
      const result = await ipc.proveDevice(force);
      await loadDevice();
      store.showToast(
        result.cached ? '复用了仍有效的持有证明' : '已取得设备持有证明，可提交轮次'
      );
    });
  }

  async function loadRuns(plan: RecurrencePlan, force = false): Promise<void> {
    const planId = plan.plan.plan_id;
    if (!force && runsByPlan[planId]) return;
    try {
      const result = await ipc.recurrencePlanRuns(workspaceId, planId);
      runsByPlan = { ...runsByPlan, [planId]: result.runs ?? [] };
    } catch (error) {
      store.showToast(errorMessage(error), 'error');
    }
  }

  /**
   * 读取各计划最近一次候选结果：只读本地检查点，不联网。
   * 读取失败时保留上一次结果——候选状态只是展示信息，不打断用户操作。
   */
  async function loadCandidates(): Promise<void> {
    if (!isTauri) return;
    try {
      const result = await ipc.recurrenceCandidateStatus();
      const next: Record<string, RecurrenceCandidateStatus> = {};
      for (const item of result.plans ?? []) next[item.planId] = item;
      candidatesByPlan = next;
    } catch {
      // 静默保留旧值：调度循环下一轮会重新写入检查点。
    }
  }

  /**
   * 读取计划待处理的手动请求。
   *
   * 等待态只是辅助信息：读取失败保留上一次结果，不打断用户其它操作。
   */
  async function loadRequests(plan: RecurrencePlan): Promise<void> {
    const planId = plan.plan.plan_id;
    try {
      const result = await ipc.recurrencePlanRequests(workspaceId, planId);
      requestsByPlan = { ...requestsByPlan, [planId]: result.requests ?? [] };
    } catch {
      // 静默保留旧值：下次刷新或手动运行后会重新对齐。
    }
  }

  /**
   * 轮询仍挂着待处理请求的计划。
   *
   * 这是后台刷新，不弹 toast、不动 `busyKey`：网络抖动时保留上一次状态即可，
   * 下一轮会再对齐。请求列表变成空之后 `awaitingRequests` 转假，计时器自动清掉。
   */
  async function pollPendingRequests(): Promise<void> {
    if (!isTauri || !store.isSignedIn) return;
    const byId = new Map(plans.map((plan) => [plan.plan.plan_id, plan]));
    const targets = plansAwaitingRequests(planIds, requestsByPlan)
      .map((planId) => byId.get(planId))
      .filter((plan): plan is RecurrencePlan => !!plan);
    await Promise.all(targets.map((plan) => loadRequests(plan)));
  }

  /** 该计划最新的待处理请求；没有时返回 null。 */
  function pendingRequest(planId: string): RecurrenceRequest | null {
    return pendingRequestOf(requestsByPlan[planId] ?? []);
  }

  /** 等待态的一行文字；没有待处理请求时返回空串（界面据此决定是否显示）。 */
  function pendingRequestText(planId: string): string {
    const request = pendingRequest(planId);
    return request ? `${queuedRequestHint(request)}；执行设备上线后会自动生成一轮。` : '';
  }

  async function toggleRuns(plan: RecurrencePlan): Promise<void> {
    const planId = plan.plan.plan_id;
    const next = !expanded[planId];
    expanded = { ...expanded, [planId]: next };
    if (next) await loadRuns(plan);
  }

  async function extendDeadline(plan: RecurrencePlan): Promise<void> {
    const date = new Date(deadlineDraft);
    const min = Math.max(Date.now(), Date.parse(plan.plan.until_at ?? '') || 0);
    if (!Number.isFinite(date.valueOf()) || date.valueOf() <= min) {
      store.showToast('请选择晚于当前截止时间的未来日期', 'error');
      return;
    }
    await guarded(`${plan.plan.plan_id}:deadline`, async () => {
      await ipc.recurrencePlanSave(plan.plan.plan_id, {
        workspace_id: plan.plan.workspace_id,
        expected_revision: plan.plan.revision,
        until_at: date.toISOString()
      });
      deadlinePlanId = null;
      store.showToast('已延长截止时间');
      await loadPlans();
    });
  }

  async function changeStatus(plan: RecurrencePlan, action: 'pause' | 'resume' | 'ack_pause'): Promise<void> {
    await guarded(`${plan.plan.plan_id}:${action}`, async () => {
      await ipc.recurrencePlanStatus(workspaceId, plan.plan.plan_id, action);
      store.showToast(action === 'resume' ? '已恢复计划' : action === 'ack_pause' ? '已确认暂停' : '已请求暂停计划');
      await loadPlans();
    });
  }

  /**
   * 手动运行一轮。
   *
   * 执行方是服务器时立即生成；执行方是别的设备时服务端只排队，返回 `queued`。
   * 两种结果都刷新请求列表，让「等待执行设备处理」的等待态与取消入口随之出现。
   */
  async function manualRun(plan: RecurrencePlan): Promise<void> {
    await guarded(`${plan.plan.plan_id}:run`, async () => {
      const result = await ipc.recurrencePlanRun(workspaceId, plan.plan.plan_id);
      const queued = queuedRequestOf(result);
      // 排队时按服务端返回的 request_id 记录等待态；请求列表是权威来源。
      store.showToast(queued ? '已排队，等待执行设备处理' : '已请求手动执行一轮');
      await loadPlans();
      await loadRequests(plan);
      if (!queued) await loadRuns(plan, true);
    });
  }

  /** 取消仍在等待的手动请求；已被执行设备处理时只是提示，不改状态。 */
  async function cancelRequest(plan: RecurrencePlan): Promise<void> {
    const request = pendingRequest(plan.plan.plan_id);
    if (!request) return;
    await guarded(`${plan.plan.plan_id}:request-cancel`, async () => {
      const result = await ipc.recurrencePlanRequestCancel(
        workspaceId,
        plan.plan.plan_id,
        request.request_id
      );
      store.showToast(
        result.cancelled === false
          ? `请求已被执行设备处理（${requestStatusLabel(result.status ?? 'handled')}），无需取消`
          : '已取消排队请求'
      );
      await loadRequests(plan);
      await loadPlans();
    });
  }

  async function deviceRun(plan: RecurrencePlan): Promise<void> {
    await guarded(`${plan.plan.plan_id}:device-run`, async () => {
      try {
        await ipc.recurrenceDeviceRun(workspaceId, plan.plan.plan_id, 'manual');
        store.showToast('本机已提交一轮');
        await loadPlans();
        await loadRuns(plan, true);
      } finally {
        // 无论受理还是被拒都刷新候选状态：失败原因与草稿就显示在这张卡上。
        await loadCandidates();
      }
    });
  }

  async function addQuota(plan: RecurrencePlan): Promise<void> {
    const planId = plan.plan.plan_id;
    const raw = (quotaDraft[planId] ?? '').trim();
    const extra = Number(raw);
    if (!/^\d+$/.test(raw) || !Number.isSafeInteger(extra) || extra < 1 || extra > 10000) {
      store.showToast('请输入 1–10000 的整数', 'error');
      return;
    }
    await guarded(`${planId}:quota`, async () => {
      await ipc.recurrencePlanQuota(workspaceId, planId, extra, false);
      quotaDraft = { ...quotaDraft, [planId]: '' };
      store.showToast(`已追加 ${extra} 次额度`);
      await loadPlans();
    });
  }

  async function removePlan(plan: RecurrencePlan): Promise<void> {
    if (!window.confirm(`删除计划「${plan.plan.name}」？已生成的轮次任务不受影响。`)) return;
    await guarded(`${plan.plan.plan_id}:delete`, async () => {
      await ipc.recurrencePlanDelete(workspaceId, plan.plan.plan_id);
      store.showToast('计划已删除');
      await loadPlans();
    });
  }

  function toggleTransfer(plan: RecurrencePlan): void {
    const planId = plan.plan.plan_id;
    const next = !transferOpen[planId];
    transferOpen = { ...transferOpen, [planId]: next };
    if (next && !transferTarget[planId]) {
      transferTarget = { ...transferTarget, [planId]: 'server' };
    }
  }

  async function transfer(plan: RecurrencePlan, action: 'request' | 'confirm' | 'abort'): Promise<void> {
    const planId = plan.plan.plan_id;
    const target = transferTarget[planId] ?? 'server';
    const kind = target === 'server' ? 'server' : 'device';
    const executorId = kind === 'server' ? null : target;
    await guarded(`${planId}:transfer-${action}`, async () => {
      await ipc.recurrencePlanExecutor(workspaceId, planId, action, kind, executorId);
      store.showToast(
        action === 'request'
          ? '已请求交接，等待确认后才会切换执行权'
          : action === 'confirm'
            ? '已确认交接，执行方已切换'
            : '已放弃交接'
      );
      await loadPlans();
    });
  }

  /**
   * 首次进入与切换工作区时重新拉取：计划按工作区隔离。
   * 用 `$state` 记录已加载的工作区，避免 effect 自身赋值造成的重复请求。
   */
  let loadedWorkspaceId = $state<string | null>(null);
  $effect(() => {
    if (!isTauri) return;
    const target = store.isSignedIn ? workspaceId : null;
    if (loadedWorkspaceId === target) return;
    loadedWorkspaceId = target;
    void refreshAll();
  });

  /** 计划 ID 列表；轮询只关心这些计划，不关心计划对象的其它细节。 */
  const planIds = $derived(plans.map((plan) => plan.plan.plan_id));

  /**
   * 是否存在等待中的手动请求。
   *
   * 只有这里为真时才开启轮询：没有排队请求时状态不会因时间变化，定时器白跑。
   * 依赖被收敛成一个布尔值——直接依赖 `requestsByPlan` 会让每次刷新都重建
   * 计时器，轮询间隔被反复清零，反而看不到状态更新。
   */
  const awaitingRequests = $derived(needsRequestPolling(planIds, requestsByPlan));

  $effect(() => {
    if (!isTauri || !store.isSignedIn) return;
    if (!awaitingRequests) return;
    // 工作区在一轮轮询中途被切走时，别拿旧的 workspace_id 去请求。
    const currentWorkspace = workspaceId;
    const timer = setInterval(() => {
      if (workspaceId !== currentWorkspace) return;
      void pollPendingRequests();
    }, REQUEST_POLL_INTERVAL_MS);
    // 组件卸载（切换离开「重演」视图）或 awaitingRequests 变假时清掉计时器。
    return () => clearInterval(timer);
  });
</script>

<div class="main-scroll recurrence-panel">
  <header class="panel-head">
    <div>
      <h2>重演</h2>

    </div>
    <div class="actions">
      {#if isTauri && store.isSignedIn}
        <button class="btn" onclick={refreshAll} disabled={!!busyKey || loading}>
          <RefreshCw size={14} /> 刷新
        </button>
        {#if canWrite}
          <button class="btn btn-primary" onclick={() => { createMountId = ''; showCreate = true; }}
            disabled={showCreate || !!busyKey}><Plus size={14} /> 新建计划</button>
        {/if}
      {/if}
    </div>
  </header>

  {#if !isTauri}
    <div class="notice">浏览器预览不连接服务端，重演计划需要桌面端登录后使用。</div>
  {:else if !store.isSignedIn}
    <div class="notice">登录云端账户后可管理重演计划。</div>
  {:else}
    {#if showCreate && canWrite}
      {#key workspaceId}
        <RecurrenceCreateForm {workspaceId} mountId={createMountId}
          deviceId={role === 'owner' && device?.registered ? localDeviceId : null}
          onCancel={() => (showCreate = false)}
          onCreated={() => {
            showCreate = false;
            store.showToast('已创建重演计划');
            void refreshAll();
          }} />
      {/key}
    {/if}
    <button class="btn device-toggle" aria-expanded={showDevice} onclick={() => (showDevice = !showDevice)}>
      <KeyRound size={14} /> 本机执行设备
      {#if showDevice}<ChevronDown size={14} />{:else}<ChevronRight size={14} />{/if}
    </button>
    {#if showDevice}
    <section class="card">
      <div class="card-head">
        <div class="card-title">设备状态</div>
        <span class="badge" class:ok={device?.registered} class:warn={!device?.registered}>
          <ShieldCheck size={12} />
          {device == null ? '未读取' : device.registered ? '公钥已登记' : '公钥未登记'}
        </span>
      </div>
      <dl class="kv">
        <div>
          <dt>设备标识</dt>
          <dd class="mono">{device?.deviceId ?? '—'}</dd>
        </div>
        <div>
          <dt>公钥</dt>
          <dd class="mono">{shortId(device?.publicKey ?? null)}</dd>
        </div>
        <div>
          <dt>持有证明</dt>
          <dd>{device?.proofExpiresAtMs ? `有效至 ${formatMs(device.proofExpiresAtMs)}` : '尚未申请'}</dd>
        </div>
      </dl>
      {#if device && !device.signedIn}
        <div class="hint warn">
          <AlertTriangle size={13} />
          尚未登录云端账户：登录后才能登记公钥、读取计划与提交轮次。
        </div>
      {/if}
      {#if device?.keyDeviceId && device.deviceId && device.keyDeviceId !== device.deviceId}
        <div class="hint warn">
          <AlertTriangle size={13} />
          本地密钥绑定的是 {device.keyDeviceId}，与服务端设备 {device.deviceId} 不一致；登记后会换新密钥。
        </div>
      {/if}
      <div class="actions">
        <button class="btn" onclick={() => ensureDevice(false)} disabled={!!busyKey}>
          <ShieldCheck size={13} /> 登记公钥
        </button>
        <button class="btn" onclick={() => ensureDevice(true)} disabled={!!busyKey}>
          重新登记
        </button>
        <button class="btn" onclick={() => proveDevice(true)} disabled={!!busyKey}>
          <Zap size={13} /> 刷新证明
        </button>
      </div>
    </section>

    <section class="card">
      <div class="card-head">
        <div class="card-title"><Timer size={15} /> 本机调度</div>
        <span class="badge" class:ok={scheduler?.running} class:warn={!scheduler?.running}>
          {scheduler?.running ? '自动调度中' : '未运行'}
        </span>
      </div>
      <dl class="kv">
        <div>
          <dt>上次检查</dt>
          <dd>{formatMs(scheduler?.lastCheckMs ?? null)}</dd>
        </div>
        <div>
          <dt>上次结果</dt>
          <dd>{scheduler?.lastResultMessage ?? '尚未检查'}</dd>
        </div>
        <div>
          <dt>待触发</dt>
          <dd>{scheduler?.pendingDue ?? 0} 个计划</dd>
        </div>
        <div>
          <dt>下次检查</dt>
          <dd>{formatMs(scheduler?.nextCheckMs ?? null)}</dd>
        </div>
      </dl>
      {#if scheduler?.lastPlanId}
        <div class="hint">
          <Zap size={13} />
          最近提交：计划 {shortId(scheduler.lastPlanId)}，触发键 {scheduler.lastTriggerKey ?? '—'}，{formatMs(
            scheduler.lastSubmitMs ?? null
          )}
        </div>
      {/if}
      {#if scheduler && scheduler.consecutiveFailures > 1}
        <div class="hint warn">
          <AlertTriangle size={13} />
          连续 {scheduler.consecutiveFailures} 次检查失败，已退避重试。
        </div>
      {/if}
      {#if scheduler?.lastNote}
        <div class="hint warn">
          <AlertTriangle size={13} />
          {scheduler.lastNote}
        </div>
      {/if}
      <div class="hint">
        只有执行方为本机、状态为「进行中」的计划会在到点后自动提交；执行方是服务器、计划已暂停或证明无效时本轮跳过并显示原因。
      </div>
    </section>

    {/if}

    {#if errorText}
      <div class="notice error"><AlertTriangle size={13} /> {errorText}</div>
    {/if}

    <section class="plans">
      {#if loading && plans.length === 0}
        <div class="empty">正在读取计划…</div>
      {:else if plans.length === 0}
        <div class="empty">当前工作区还没有重演计划。</div>
      {:else}
        {#each plans as plan (plan.plan.plan_id)}
          {@const planId = plan.plan.plan_id}
          <article class="card">
            <div class="card-head">
              <div class="card-title">
                <span class="plan-name">{plan.plan.name}</span>
                <span class="badge {statusTone(plan.status)}">{statusLabel(plan.status)}</span>
                {#if plan.status_reason}
                  <span class="reason">{plan.status_reason}</span>
                {/if}
              </div>
              <button class="icon-btn" onclick={() => toggleRuns(plan)} aria-expanded={!!expanded[planId]} aria-label={expanded[planId] ? "收起最近轮次" : "展开最近轮次"}>
                {#if expanded[planId]}<ChevronDown size={14} />{:else}<ChevronRight size={14} />{/if}
              </button>
            </div>

            <dl class="kv">
              <div>
                <dt>触发</dt>
                <dd>{triggerText(plan)}</dd>
              </div>
              <div>
                <dt>执行方</dt>
                <dd>{executorText(plan)}</dd>
              </div>
              <div>
                <dt>额度</dt>
                <dd>{quotaText(plan)}（{remainingText(plan)}）</dd>
              </div>
              <div>
                <dt>下次触发</dt>
                <dd>{formatMs(plan.next_due_ms)}</dd>
              </div>
              <div>
                <dt>生成位置</dt>
                <dd>
                  {#if plan.plan.mount_task_id && store.taskById(plan.plan.mount_task_id)}
                    <button class="text-link" onclick={() => store.openTask(plan.plan.mount_task_id!)}>{store.taskById(plan.plan.mount_task_id)?.title}</button>
                  {:else}
                    {plan.plan.mount_task_id ? '目标分支不可用' : '独立待办'}
                  {/if}
                </dd>
              </div>
              <div>
                <dt>截止时间</dt>
                <dd>{plan.plan.until_at ? formatMs(Date.parse(plan.plan.until_at)) : '不限'}</dd>
              </div>
              <div><dt>已生成</dt><dd>{plan.runs} 轮</dd></div>
            </dl>

            {#if isLocalExecutor(plan) && candidatesByPlan[planId]}
            <div class="hint {candidateTone(candidatesByPlan[planId] ?? null)}">
              <ShieldCheck size={13} />
              <span>{candidateText(candidatesByPlan[planId] ?? null)}</span>
            </div>
            {/if}

            {#if pendingRequestText(planId)}
              <div class="hint warn">
                <Timer size={13} />
                <span>{pendingRequestText(planId)}</span>
                <button class="btn" onclick={() => cancelRequest(plan)} disabled={!!busyKey || !canWrite}>
                  取消请求
                </button>
              </div>
            {/if}

            {#if plan.pending_executor_kind}
              <div class="hint warn">
                <ArrowLeftRight size={13} />
                等待交接：目标为
                {plan.pending_executor_kind === 'device'
                  ? `设备 ${plan.pending_executor_id ?? ''}`
                  : '服务器'}
                ；确认前不会切换执行权。
              </div>
            {/if}
            {#if plan.status === 'pause_requested'}
              <div class="hint warn">暂停等待执行方确认，尚未生效。</div>
            {/if}

            {#if canWrite}
              <div class="actions">
                {#if plan.status === 'active'}
                  <button class="btn" onclick={() => isLocalExecutor(plan) ? deviceRun(plan) : manualRun(plan)}
                    disabled={!!busyKey || !!pendingRequest(planId)}>
                    <Zap size={13} /> {plan.executor_kind === 'device' && !isLocalExecutor(plan) ? '请求执行方运行' : '运行一轮'}
                  </button>
                  <button class="btn" onclick={() => changeStatus(plan, 'pause')} disabled={!!busyKey}>
                    <Pause size={13} /> 暂停
                  </button>
                {:else if plan.status === 'pause_requested' && isLocalExecutor(plan)}
                  <button class="btn" onclick={() => changeStatus(plan, 'ack_pause')} disabled={!!busyKey}>确认暂停</button>
                {:else if plan.status === 'paused' || (plan.status === 'exhausted'
                  && (plan.plan.count_limit < 0 || plan.count_used < plan.plan.count_limit)
                  && (!plan.plan.until_at || Date.parse(plan.plan.until_at) > Date.now()))}
                  <button class="btn" onclick={() => changeStatus(plan, 'resume')} disabled={!!busyKey}>
                    <Play size={13} /> 恢复
                  </button>
                {/if}
                {#if role === 'owner'}
                  <button class="btn" onclick={() => toggleTransfer(plan)} disabled={!!busyKey}>
                    <ArrowLeftRight size={13} /> {plan.pending_executor_kind ? '查看交接' : '切换执行方'}
                  </button>
                {/if}
                {#if plan.plan.until_at}
                  <button class="btn" onclick={() => {
                    deadlinePlanId = deadlinePlanId === planId ? null : planId;
                    deadlineDraft = '';
                  }} disabled={!!busyKey}>延长截止时间</button>
                {/if}
                <button class="btn danger" onclick={() => removePlan(plan)} disabled={!!busyKey}>
                  <Trash2 size={13} /> 删除
                </button>
              </div>
              {#if deadlinePlanId === planId}
                <form class="quota-row" onsubmit={(event) => { event.preventDefault(); void extendDeadline(plan); }}>
                  <label>新的截止时间 <input required type="datetime-local" class="quota-input" bind:value={deadlineDraft} /></label>
                  <button class="btn" disabled={!!busyKey}>保存日期</button>
                </form>
              {/if}
              {#if plan.plan.count_limit >= 0}
                <form class="quota-row" onsubmit={(event) => { event.preventDefault(); void addQuota(plan); }}>
                  <input class="quota-input" type="number" min="1" max="10000" step="1" required aria-label="追加次数"
                    placeholder="追加次数" value={quotaDraft[planId] ?? ''}
                    oninput={(event) => (quotaDraft[planId] = event.currentTarget.value)} />
                  <button class="btn" disabled={!!busyKey}><Plus size={13} /> 追加额度</button>
                </form>
              {/if}
            {/if}

            {#if role === 'owner' && transferOpen[planId]}
              <div class="transfer">
                <label class="transfer-label">
                  目标执行方
                  <select
                    class="transfer-select"
                    value={transferTarget[planId] ?? 'server'}
                    onchange={(event) =>
                      (transferTarget = {
                        ...transferTarget,
                        [planId]: (event.currentTarget as HTMLSelectElement).value
                      })}
                  >
                    <option value="server">服务器</option>
                    {#if localDeviceId}
                      <option value={localDeviceId}>本机（{localDeviceId}）</option>
                    {/if}
                  </select>
                </label>
                <button class="btn" onclick={() => transfer(plan, 'request')} disabled={!!busyKey}>
                  请求交接
                </button>
                <button class="btn" onclick={() => transfer(plan, 'confirm')} disabled={!!busyKey}>
                  确认交接
                </button>
                <button class="btn" onclick={() => transfer(plan, 'abort')} disabled={!!busyKey}>
                  放弃交接
                </button>
              </div>
            {/if}

            {#if expanded[planId]}
              {#if plan.status === 'active' && plan.plan.trigger === 'cron' && plan.plan.cron && plan.plan.timezone}
                <RecurrenceSchedulePreview workspaceId={plan.plan.workspace_id}
                  cron={plan.plan.cron} timezone={plan.plan.timezone} untilAt={plan.plan.until_at}
                  countLimit={plan.plan.count_limit < 0 ? undefined : Math.max(0, plan.plan.count_limit - plan.count_used)} />
              {/if}
              <ul class="runs">
                {#each runsByPlan[planId] ?? [] as run (run.run_id)}
                  <li>
                    {#if run.root_task_id && store.taskById(run.root_task_id)}
                      <button class="text-link" onclick={() => store.openTask(run.root_task_id!)}>{store.taskById(run.root_task_id)?.title}</button>
                    {:else}
                      <span class="mono run-id">{shortId(run.run_id)}</span>
                    {/if}
                    <span>{run.trigger_kind === 'cron' ? '定时' : '手动'}</span>
                    <span>{formatMs(run.scheduled_at_ms)}</span>
                    <span class="run-status">{runStatusLabel(run.status)}</span>
                  </li>
                {:else}
                  <li class="empty-row">还没有轮次记录</li>
                {/each}
              </ul>
            {/if}
          </article>
        {/each}
      {/if}
    </section>
  {/if}
</div>

<style>
  .recurrence-panel {
    gap: var(--space-3);
  }

  .panel-head {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: var(--space-4);
  }

  .panel-head h2 {
    margin: 0 0 var(--space-1);
    font-size: var(--text-xl);
    line-height: var(--text-xl-lh);
  }

  .device-toggle { align-self: flex-start; }

  .text-link {
    border: 0;
    background: transparent;
    padding: 0;
    color: var(--color-primary);
    text-align: left;
    overflow-wrap: anywhere;
  }

  .card {
    display: flex;
    flex-direction: column;
    gap: var(--space-3);
    padding: var(--space-4);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    background: var(--color-card);
  }

  .card-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: var(--space-3);
  }

  .card-title {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    font-size: var(--text-md);
    font-weight: var(--weight-semibold);
  }

  .plan-name {
    max-width: 320px;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  .reason {
    color: var(--color-text-2);
    font-size: var(--text-sm);
    font-weight: var(--weight-regular);
  }

  .badge {
    display: inline-flex;
    align-items: center;
    gap: var(--space-1);
    padding: 1px var(--space-2);
    border-radius: var(--radius-sm);
    background: var(--color-border-2);
    color: var(--color-text-2);
    font-size: var(--text-sm);
    line-height: var(--text-sm-lh);
  }

  .badge.ok {
    background: var(--color-success-50);
    color: var(--color-success);
  }

  .badge.warn {
    background: var(--color-warning-50);
    color: var(--color-warning-fg);
  }

  .badge.danger {
    background: var(--color-danger-50);
    color: var(--color-danger);
  }

  .kv {
    display: grid;
    grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
    gap: var(--space-2) var(--space-4);
    margin: 0;
  }

  .kv div {
    display: flex;
    flex-direction: column;
    gap: 2px;
  }

  .kv dt {
    color: var(--color-text-3);
    font-size: var(--text-sm);
    line-height: var(--text-sm-lh);
  }

  .kv dd {
    margin: 0;
    font-size: var(--text-base);
    line-height: var(--text-base-lh);
    word-break: break-all;
  }

  .mono {
    font-family: var(--font-mono);
    font-size: var(--text-sm);
  }

  .actions {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space-2);
  }

  .btn {
    display: inline-flex;
    align-items: center;
    gap: var(--space-1);
    padding: 4px var(--space-3);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-card);
    color: var(--color-text);
    font-size: var(--text-base);
    line-height: var(--text-base-lh);
    cursor: pointer;
  }

  .btn:hover:not(:disabled) {
    border-color: var(--color-primary);
    color: var(--color-primary);
  }

  .btn:disabled {
    opacity: 0.5;
    cursor: not-allowed;
  }

  .btn.danger {
    border-color: var(--color-danger-border);
    color: var(--color-danger);
  }

  .icon-btn {
    display: inline-flex;
    padding: var(--space-1);
    border: none;
    border-radius: var(--radius-sm);
    background: transparent;
    color: var(--color-text-2);
    cursor: pointer;
  }

  .hint {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    padding: var(--space-2) var(--space-3);
    border-radius: var(--radius-sm);
    background: var(--color-border-2);
    color: var(--color-text-2);
    font-size: var(--text-sm);
    line-height: var(--text-sm-lh);
  }

  .hint.warn {
    background: var(--color-warning-50);
    color: var(--color-warning-fg);
  }

  .hint.ok {
    background: var(--color-success-50);
    color: var(--color-success);
  }

  .hint.danger {
    background: var(--color-danger-50);
    color: var(--color-danger);
  }

  .notice {
    padding: var(--space-3);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-md);
    background: var(--color-card);
    color: var(--color-text-2);
    font-size: var(--text-base);
  }

  .notice.error {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    border-color: var(--color-danger-border);
    background: var(--color-danger-50);
    color: var(--color-danger);
  }

  .empty {
    padding: var(--space-6);
    border: 1px dashed var(--color-border);
    border-radius: var(--radius-md);
    color: var(--color-text-2);
    font-size: var(--text-base);
    text-align: center;
  }

  .plans {
    display: flex;
    flex-direction: column;
    gap: var(--space-3);
  }

  .quota-row {
    display: flex;
    align-items: center;
    gap: var(--space-2);
  }

  .quota-input {
    width: 110px;
    padding: 4px var(--space-2);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-bg);
    color: var(--color-text);
    font-size: var(--text-base);
  }

  .transfer {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: var(--space-2);
    padding: var(--space-2) var(--space-3);
    border: 1px dashed var(--color-border);
    border-radius: var(--radius-sm);
  }

  .transfer-label {
    display: inline-flex;
    align-items: center;
    gap: var(--space-2);
    color: var(--color-text-2);
    font-size: var(--text-sm);
  }

  .transfer-select {
    padding: 2px var(--space-2);
    border: 1px solid var(--color-border);
    border-radius: var(--radius-sm);
    background: var(--color-card);
    color: var(--color-text);
    font-size: var(--text-sm);
  }

  .runs {
    display: flex;
    flex-direction: column;
    gap: var(--space-1);
    margin: 0;
    padding: var(--space-2) 0 0;
    list-style: none;
    border-top: 1px solid var(--color-border-2);
  }

  .runs li {
    display: flex;
    flex-wrap: wrap;
    gap: var(--space-3);
    color: var(--color-text-2);
    font-size: var(--text-sm);
    line-height: var(--text-sm-lh);
  }

  .run-id {
    color: var(--color-text);
  }

  .run-status {
    color: var(--color-text);
  }

  .empty-row {
    color: var(--color-text-3);
  }
</style>
