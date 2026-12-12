"""指定设备执行：执行方交接与设备提交轮次。"""

from __future__ import annotations

from httpx import AsyncClient

from app.infra.ed25519 import public_key_from_seed, sign

from .conftest import auth, register_user

SEED = "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb"


def _definition() -> dict:
    return {
        "schema_version": 1,
        "root_id": "n0",
        "nodes": [
            {"node_id": "n0", "parent_node_id": None, "kind": "task", "title": "耗材检查"},
            {
                "node_id": "n1",
                "parent_node_id": "n0",
                "kind": "checklist",
                "text": "核对库存",
                "done": False,
                "order": 1.0,
            },
        ],
    }


async def _setup_with_device(client: AsyncClient) -> tuple[str, str, str, str]:
    data = await register_user(client)
    token = data["tokens"]["access_token"]
    workspace_id = data["default_workspace_id"]
    device = await client.post(
        "/v1/dsh/devices/register",
        json={"name": "android", "platform": "android"},
        headers=auth(token),
    )
    assert device.status_code == 201, device.text
    device_id = device.json()["device_id"]
    registered = await client.post(
        "/v1/devices/key",
        json={"device_id": device_id, "public_key": public_key_from_seed(SEED)},
        headers=auth(token),
    )
    assert registered.status_code == 200, registered.text
    return token, data["user"]["user_id"], workspace_id, device_id


async def _create_plan(client: AsyncClient, token: str, workspace_id: str) -> dict:
    response = await client.post(
        "/v1/recurrence/plans",
        json={
            "workspace_id": workspace_id,
            "name": "耗材检查重演",
            "source_kind": "inline",
            "list_id": f"{workspace_id}-today",
            "trigger": "manual",
            "definition": _definition(),
            "executor_kind": "server",
            "command_id": "device-plan-1",
        },
        headers=auth(token),
    )
    assert response.status_code == 201, response.text
    return response.json()


async def _prove(client: AsyncClient, token: str, device_id: str) -> str:
    challenge = await client.post(
        "/v1/devices/challenge", json={"device_id": device_id}, headers=auth(token)
    )
    assert challenge.status_code == 200, challenge.text
    nonce = challenge.json()["nonce"]
    signature = sign(SEED, f"{device_id}:{nonce}".encode())
    proved = await client.post(
        "/v1/devices/prove",
        json={"device_id": device_id, "nonce": nonce, "signature": signature},
        headers=auth(token),
    )
    assert proved.status_code == 200, proved.text
    return proved.json()["proof_token"]


async def test_executor_transfer_requires_confirm(client: AsyncClient) -> None:
    token, user_id, workspace_id, device_id = await _setup_with_device(client)
    plan = await _create_plan(client, token, workspace_id)

    requested = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/executor",
        json={
            "workspace_id": workspace_id,
            "action": "request",
            "executor_kind": "device",
            "executor_id": device_id,
        },
        headers=auth(token),
    )
    assert requested.status_code == 200, requested.text
    assert requested.json()["status"] == "transferring"

    # 交接未确认前不生成轮次。
    blocked = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "req-x"},
        headers=auth(token),
    )
    assert blocked.status_code == 409

    confirmed = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/executor",
        json={"workspace_id": workspace_id, "action": "confirm"},
        headers=auth(token),
    )
    assert confirmed.status_code == 200, confirmed.text
    body = confirmed.json()
    assert body["status"] == "active"
    assert body["executor_kind"] == "device"
    assert body["executor_id"] == device_id
    assert body["executor_epoch"] == 2


async def test_abort_keeps_previous_executor(client: AsyncClient) -> None:
    token, user_id, workspace_id, device_id = await _setup_with_device(client)
    plan = await _create_plan(client, token, workspace_id)
    await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/executor",
        json={
            "workspace_id": workspace_id,
            "action": "request",
            "executor_kind": "device",
            "executor_id": device_id,
        },
        headers=auth(token),
    )
    aborted = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/executor",
        json={"workspace_id": workspace_id, "action": "abort"},
        headers=auth(token),
    )
    assert aborted.status_code == 200, aborted.text
    assert aborted.json()["status"] == "active"

    listed = await client.get(
        "/v1/recurrence/plans", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    item = listed.json()["plans"][0]
    assert item["executor_kind"] == "server"
    assert item["executor_epoch"] == 1


async def test_device_submits_run_after_handover(client: AsyncClient) -> None:
    token, user_id, workspace_id, device_id = await _setup_with_device(client)
    plan = await _create_plan(client, token, workspace_id)
    await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/executor",
        json={
            "workspace_id": workspace_id,
            "action": "request",
            "executor_kind": "device",
            "executor_id": device_id,
        },
        headers=auth(token),
    )
    await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/executor",
        json={"workspace_id": workspace_id, "action": "confirm"},
        headers=auth(token),
    )

    # 服务器不再直接生成这轮：手动请求排进队列，等执行方处理。
    server_side = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "server-try"},
        headers=auth(token),
    )
    assert server_side.status_code == 201, server_side.text
    assert server_side.json()["queued"] is True
    assert server_side.json()["status"] == "pending"

    queued = await client.get(
        f"/v1/recurrence/plans/{plan['plan_id']}/requests",
        params={"workspace_id": workspace_id},
        headers=auth(token),
    )
    assert queued.status_code == 200, queued.text
    assert [item["request_id"] for item in queued.json()["requests"]] == ["server-try"]

    proof = await _prove(client, token, device_id)
    submitted = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/runs",
        json={
            "workspace_id": workspace_id,
            "trigger_kind": "manual",
            "trigger_key": "device-req-1",
        },
        headers={**auth(token), "X-Device-Proof": proof},
    )
    assert submitted.status_code == 201, submitted.text
    body = submitted.json()
    assert body["created"] is True
    root_task_id = body["root_task_id"]

    projection = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    tasks = {task["id"]: task for task in projection.json()["tasks"]}
    assert tasks[root_task_id]["title"] == "耗材检查"

    # 同一触发键重试返回原轮次。
    again = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/runs",
        json={
            "workspace_id": workspace_id,
            "trigger_kind": "manual",
            "trigger_key": "device-req-1",
        },
        headers={**auth(token), "X-Device-Proof": proof},
    )
    assert again.status_code == 201
    assert again.json()["created"] is False
    assert again.json()["run_id"] == body["run_id"]


async def test_non_bound_device_cannot_submit(client: AsyncClient) -> None:
    token, user_id, workspace_id, device_id = await _setup_with_device(client)
    plan = await _create_plan(client, token, workspace_id)

    # 计划仍绑服务器时，设备提交被拒。
    proof = await _prove(client, token, device_id)
    response = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/runs",
        json={"workspace_id": workspace_id, "trigger_kind": "manual", "trigger_key": "k1"},
        headers={**auth(token), "X-Device-Proof": proof},
    )
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "plan_executor_unavailable"


async def test_missing_device_proof_is_rejected(client: AsyncClient) -> None:
    token, _user_id, workspace_id, _device_id = await _setup_with_device(client)
    plan = await _create_plan(client, token, workspace_id)
    response = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/runs",
        json={"workspace_id": workspace_id, "trigger_kind": "manual", "trigger_key": "k2"},
        headers=auth(token),
    )
    # 缺少设备证明头会被请求校验直接拒绝。
    assert response.status_code == 400
    assert response.json()["error"]["code"] == "invalid_request"


async def test_device_cron_key_must_match_server_schedule(client: AsyncClient) -> None:
    """设备定时提交通常只用服务端算好的触发点。"""
    token, user_id, workspace_id, device_id = await _setup_with_device(client)
    plan = await _create_plan(client, token, workspace_id)
    await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/executor",
        json={
            "workspace_id": workspace_id,
            "action": "request",
            "executor_kind": "device",
            "executor_id": device_id,
        },
        headers=auth(token),
    )
    await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/executor",
        json={"workspace_id": workspace_id, "action": "confirm"},
        headers=auth(token),
    )
    proof = await _prove(client, token, device_id)

    # 计划是手动触发，没有 next_due，cron 提交被拒。
    response = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/runs",
        json={"workspace_id": workspace_id, "trigger_kind": "cron", "trigger_key": "sched:1"},
        headers={**auth(token), "X-Device-Proof": proof},
    )
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "plan_not_runnable"


async def _handover_to_device(
    client: AsyncClient, token: str, workspace_id: str, plan_id: str, device_id: str
) -> None:
    for payload in (
        {
            "workspace_id": workspace_id,
            "action": "request",
            "executor_kind": "device",
            "executor_id": device_id,
        },
        {"workspace_id": workspace_id, "action": "confirm"},
    ):
        response = await client.post(
            f"/v1/recurrence/plans/{plan_id}/executor", json=payload, headers=auth(token)
        )
        assert response.status_code == 200, response.text


async def test_device_can_submit_offline_candidate_with_ids(client: AsyncClient) -> None:
    """设备离线生成的候选：服务端采纳其本地任务 ID。"""
    token, user_id, workspace_id, device_id = await _setup_with_device(client)
    plan = await _create_plan(client, token, workspace_id)
    await _handover_to_device(client, token, workspace_id, plan["plan_id"], device_id)
    proof = await _prove(client, token, device_id)

    candidates = _definition()
    response = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/runs",
        json={
            "workspace_id": workspace_id,
            "trigger_kind": "manual",
            "trigger_key": "manual:offline-1",
            "candidates": candidates,
            "id_map": {"n0": "local-root-1", "n1": "local-step-1"},
        },
        headers={**auth(token), "X-Device-Proof": proof},
    )
    assert response.status_code == 201, response.text
    assert response.json()["root_task_id"] == "local-root-1"

    projection = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    tasks = {task["id"]: task for task in projection.json()["tasks"]}
    assert tasks["local-root-1"]["title"] == "耗材检查"
    assert tasks["local-root-1"]["subtasks"][0]["id"] == "local-step-1"


async def test_offline_candidate_rejects_occupied_ids(client: AsyncClient) -> None:
    from .conftest import now_ms, push_ops, task_create_ops

    token, user_id, workspace_id, device_id = await _setup_with_device(client)
    plan = await _create_plan(client, token, workspace_id)
    await _handover_to_device(client, token, workspace_id, plan["plan_id"], device_id)
    proof = await _prove(client, token, device_id)

    # 本地候选 ID 已被同工作区的其他任务占用。
    created = await push_ops(
        client,
        token,
        task_create_ops(
            workspace_id=workspace_id,
            task_id="occupied-task",
            list_id=f"{workspace_id}-today",
            actor_id=user_id,
            base_ms=now_ms(),
        ),
    )
    assert created.status_code == 200, created.text

    response = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/runs",
        json={
            "workspace_id": workspace_id,
            "trigger_kind": "manual",
            "trigger_key": "manual:offline-2",
            "candidates": _definition(),
            "id_map": {"n0": "occupied-task"},
        },
        headers={**auth(token), "X-Device-Proof": proof},
    )
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "candidate_conflict"


async def test_manual_request_queue_round_trip(client: AsyncClient) -> None:
    """任何有权限的设备可以发起请求，由执行方处理并标记完成。"""
    token, _user_id, workspace_id, device_id = (lambda t: (t[0], t[1], t[2], t[3]))(
        await _setup_with_device(client)
    )
    plan = await _create_plan(client, token, workspace_id)
    await _handover_to_device(client, token, workspace_id, plan["plan_id"], device_id)

    queued = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "queue-1"},
        headers=auth(token),
    )
    assert queued.status_code == 201, queued.text
    assert queued.json()["queued"] is True

    pending = await client.get(
        f"/v1/recurrence/plans/{plan['plan_id']}/requests",
        params={"workspace_id": workspace_id},
        headers=auth(token),
    )
    assert [item["request_id"] for item in pending.json()["requests"]] == ["queue-1"]

    proof = await _prove(client, token, device_id)
    handled = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/runs",
        json={
            "workspace_id": workspace_id,
            "trigger_kind": "manual",
            "trigger_key": "req:queue-1",
        },
        headers={**auth(token), "X-Device-Proof": proof},
    )
    assert handled.status_code == 201, handled.text

    pending = await client.get(
        f"/v1/recurrence/plans/{plan['plan_id']}/requests",
        params={"workspace_id": workspace_id},
        headers=auth(token),
    )
    assert pending.json()["requests"] == []

    history = await client.get(
        f"/v1/recurrence/plans/{plan['plan_id']}/requests",
        params={"workspace_id": workspace_id, "include_handled": True},
        headers=auth(token),
    )
    record = history.json()["requests"][0]
    assert record["status"] == "handled"
    assert record["run_id"]


async def test_manual_request_can_be_cancelled(client: AsyncClient) -> None:
    token, _user_id, workspace_id, device_id = (lambda t: (t[0], t[1], t[2], t[3]))(
        await _setup_with_device(client)
    )
    plan = await _create_plan(client, token, workspace_id)
    await _handover_to_device(client, token, workspace_id, plan["plan_id"], device_id)
    await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "cancel-1"},
        headers=auth(token),
    )

    cancelled = await client.delete(
        f"/v1/recurrence/plans/{plan['plan_id']}/requests/cancel-1",
        params={"workspace_id": workspace_id},
        headers=auth(token),
    )
    assert cancelled.status_code == 200, cancelled.text
    assert cancelled.json()["cancelled"] is True

    pending = await client.get(
        f"/v1/recurrence/plans/{plan['plan_id']}/requests",
        params={"workspace_id": workspace_id},
        headers=auth(token),
    )
    assert pending.json()["requests"] == []


async def test_workspace_requests_merges_pending_requests_across_plans(client: AsyncClient) -> None:
    """一次请求取回整个工作区的手动请求，客户端不必按计划逐个查（N+1）。"""
    token, _user_id, workspace_id, device_id = await _setup_with_device(client)
    plan = await _create_plan(client, token, workspace_id)
    await _handover_to_device(client, token, workspace_id, plan["plan_id"], device_id)

    queued = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "req-batch-1"},
        headers=auth(token),
    )
    assert queued.status_code == 201, queued.text
    assert queued.json().get("queued") is True

    listed = await client.get(
        "/v1/recurrence/requests", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    assert listed.status_code == 200, listed.text
    rows = listed.json()["requests"].get(plan["plan_id"], [])
    assert [row["request_id"] for row in rows] == ["req-batch-1"]
    assert rows[0]["status"] == "pending"
