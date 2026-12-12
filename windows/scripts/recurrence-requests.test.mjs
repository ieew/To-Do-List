import assert from 'node:assert/strict';
import { test } from 'node:test';
import {
  needsRequestPolling,
  pendingRequestOf,
  plansAwaitingRequests,
  queuedRequestHint,
  queuedRequestOf,
  requestStatusLabel,
  shortRequestId
} from '../src/lib/recurrence-requests.ts';

/**
 * 手动请求等待态的纯函数测试。
 *
 * 服务端只在设备执行的计划上返回 `queued`；界面要据此区分「已生成一轮」与
 * 「排队等执行设备」，并在请求列表里挑出最新一条待处理请求供取消。
 */

const request = (over = {}) => ({
  request_id: 'req-1',
  plan_id: 'plan-1',
  workspace_id: 'ws-1',
  requested_by: 'user-1',
  trigger_key: 'req:req-1',
  status: 'pending',
  created_at_ms: 1000,
  handled_at_ms: null,
  ...over
});

test('requestStatusLabel：三种状态都有中文，未知状态原样返回', () => {
  assert.equal(requestStatusLabel('pending'), '等待执行设备处理');
  assert.equal(requestStatusLabel('cancelled'), '已取消');
  assert.equal(requestStatusLabel('handled'), '执行设备已处理');
  assert.equal(requestStatusLabel('future_state'), 'future_state');
});

test('queuedRequestOf：只有 queued=true 且带请求 ID 才算等待态', () => {
  assert.deepEqual(queuedRequestOf({ queued: true, request_id: 'r1', status: 'pending' }), {
    requestId: 'r1',
    status: 'pending',
    message: '已排队，等待执行设备处理'
  });
  assert.equal(queuedRequestOf({ queued: false, request_id: 'r1' }), null, '直接生成时没有等待态');
  assert.equal(queuedRequestOf({ request_id: 'r1' }), null, '缺 queued 字段按直接生成处理');
  assert.equal(queuedRequestOf({ queued: true }), null, '没有请求 ID 无法取消，不算等待态');
  assert.equal(queuedRequestOf(null), null);
  assert.equal(queuedRequestOf('queued'), null);
});

test('pendingRequestOf：忽略已处理请求，取最新一条待处理', () => {
  assert.equal(pendingRequestOf([]), null);
  assert.equal(pendingRequestOf(null), null);
  assert.equal(
    pendingRequestOf([request({ status: 'cancelled' }), request({ status: 'handled' })]),
    null,
    '没有待处理请求时为 null'
  );
  const latest = pendingRequestOf([
    request({ request_id: 'old', created_at_ms: 1 }),
    request({ request_id: 'new', created_at_ms: 5 }),
    request({ request_id: 'handled', status: 'handled', created_at_ms: 9 })
  ]);
  assert.equal(latest?.request_id, 'new');
});

test('queuedRequestHint 与 shortRequestId：等待态一行文案', () => {
  assert.equal(queuedRequestHint({ request_id: 'r1', status: 'pending' }), '等待执行设备处理（请求 r1）');
  assert.equal(shortRequestId(''), '—');
  assert.equal(shortRequestId('short-id'), 'short-id');
  assert.equal(
    shortRequestId('aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'),
    'aaaaaaaaaa…aaaa',
    '超长请求 ID 截断显示'
  );
});

test('plansAwaitingRequests：只留仍挂着待处理请求的计划', () => {
  const byPlan = {
    'plan-1': [request({ plan_id: 'plan-1', status: 'pending' })],
    'plan-2': [request({ plan_id: 'plan-2', status: 'handled' })],
    'plan-3': [],
    'plan-4': undefined
  };
  assert.deepEqual(plansAwaitingRequests(['plan-1', 'plan-2', 'plan-3', 'plan-4'], byPlan), [
    'plan-1'
  ]);
  assert.deepEqual(plansAwaitingRequests([], byPlan), [], '没有计划时不轮询任何东西');
  assert.deepEqual(
    plansAwaitingRequests(['plan-1'], {}),
    [],
    '还没读过请求列表的计划不参与轮询（否则每次打开面板都白跑一轮）'
  );
});

test('plansAwaitingRequests：保持传入的计划顺序，便于界面稳定呈现', () => {
  const byPlan = {
    b: [request({ plan_id: 'b', status: 'pending' })],
    a: [request({ plan_id: 'a', status: 'pending' })]
  };
  assert.deepEqual(plansAwaitingRequests(['b', 'a'], byPlan), ['b', 'a']);
});

test('needsRequestPolling：是否有任何计划在等待', () => {
  const pending = { p1: [request({ status: 'pending' })] };
  const settled = { p1: [request({ status: 'handled' }), request({ status: 'cancelled' })] };
  assert.equal(needsRequestPolling(['p1'], pending), true);
  assert.equal(needsRequestPolling(['p1'], settled), false);
  assert.equal(needsRequestPolling([], pending), false, '没有计划时不该起定时器');
});
