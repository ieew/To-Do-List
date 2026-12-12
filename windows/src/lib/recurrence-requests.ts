import type { RecurrenceRequest } from './types';

/**
 * 「手动请求等待态」的纯函数层。
 *
 * 设备执行的计划由其它设备发起手动运行时，服务端只排队、不立即生成任务。
 * 这一段把服务端返回值与请求列表收敛成界面直接可用的等待态。
 */

/** 请求状态的中文标签；未知状态原样返回，避免服务端新增状态时出现空白。 */
export function requestStatusLabel(status: string): string {
  switch (status) {
    case 'pending':
      return '等待执行设备处理';
    case 'cancelled':
      return '已取消';
    case 'handled':
      return '执行设备已处理';
    default:
      return status;
  }
}

/** 排队中的手动请求。 */
export interface QueuedRequest {
  requestId: string;
  status: string;
  message: string;
}

/**
 * 从 `POST /plans/{id}/run` 的返回值里取出排队信息。
 *
 * 服务器执行的计划会直接生成一轮（没有 `queued`），此时返回 null——界面
 * 应显示「已请求一轮」而不是等待态。
 */
export function queuedRequestOf(result: unknown): QueuedRequest | null {
  if (typeof result !== 'object' || result === null) return null;
  const record = result as Record<string, unknown>;
  if (record.queued !== true) return null;
  const requestId = typeof record.request_id === 'string' ? record.request_id : '';
  if (!requestId) return null;
  return {
    requestId,
    status: typeof record.status === 'string' ? record.status : 'pending',
    message:
      typeof record.message === 'string' && record.message.trim()
        ? record.message
        : '已排队，等待执行设备处理'
  };
}

/** 请求列表里最新的一条待处理请求（服务端已按创建时间升序返回）。 */
export function pendingRequestOf(requests: RecurrenceRequest[] | null | undefined): RecurrenceRequest | null {
  if (!requests || requests.length === 0) return null;
  let latest: RecurrenceRequest | null = null;
  for (const request of requests) {
    if (request.status !== 'pending') continue;
    if (!latest || request.created_at_ms >= latest.created_at_ms) latest = request;
  }
  return latest;
}

/** 等待态的一行提示：状态 + 请求标识。 */
export function queuedRequestHint(request: Pick<RecurrenceRequest, 'request_id' | 'status'>): string {
  return `${requestStatusLabel(request.status)}（请求 ${shortRequestId(request.request_id)}）`;
}

/** 请求标识太长时截断展示。 */
export function shortRequestId(value: string): string {
  if (!value) return '—';
  return value.length > 18 ? `${value.slice(0, 10)}…${value.slice(-4)}` : value;
}

/**
 * 仍需要轮询待处理请求的计划 ID。
 *
 * 只有还挂着 pending 请求的计划值得再查一次：执行设备上线后状态会变，
 * 其余计划的状态不会因为时间流逝而改变，每轮都查只是白花一次往返。
 */
export function plansAwaitingRequests(
  planIds: readonly string[],
  requestsByPlan: Record<string, RecurrenceRequest[] | null | undefined>
): string[] {
  return planIds.filter((planId) => pendingRequestOf(requestsByPlan[planId]) !== null);
}

/**
 * 是否需要开启等待态轮询：有任何一个计划还挂着待处理请求就要轮询。
 *
 * 抽成纯函数是为了让组件里的 `$effect` 只依赖一个布尔值——依赖整个请求映射
 * 会让每次刷新都重建计时器，轮询间隔被反复清零。
 */
export function needsRequestPolling(
  planIds: readonly string[],
  requestsByPlan: Record<string, RecurrenceRequest[] | null | undefined>
): boolean {
  return plansAwaitingRequests(planIds, requestsByPlan).length > 0;
}
