"""§4.6 指标端点：计数、时延分位、broker 实时状态。"""

from __future__ import annotations

import asyncio

from httpx import AsyncClient

from app.features.dsh import metrics as dsh_metrics

from .conftest import auth, register_user


async def register_device(client: AsyncClient, token: str) -> dict:
    response = await client.post(
        "/v1/dsh/devices/register",
        json={"name": "phone", "platform": "android"},
        headers=auth(token),
    )
    assert response.status_code == 201, response.text
    return response.json()


async def push(client: AsyncClient, token: str, device_id: str, msg_id: str) -> dict:
    response = await client.post(
        "/v1/dsh/push",
        json={
            "device_id": device_id,
            "kind": "notify",
            "msg_id": msg_id,
            "payload": {"title": "x"},
        },
        headers=auth(token),
    )
    assert response.status_code == 200, response.text
    return response.json()


async def test_metrics_counts_push_pull_and_ack_latency(client: AsyncClient) -> None:
    dsh_metrics.reset()
    data = await register_user(client, username="metricuser")
    token = data["tokens"]["access_token"]
    device = await register_device(client, token)
    device_id = device["device_id"]

    first = await push(client, token, device_id, "m-1")
    # 同一个 msg_id 再推一次：算 duplicate，不算新消息
    again = await push(client, token, device_id, "m-1")
    assert again["duplicate"] is True

    # 空拉取一次（since 已经是最新）
    empty = await client.get(
        "/v1/dsh/pull",
        params={"device_id": device_id, "since": first["seq"]},
        headers=auth(token),
    )
    assert empty.status_code == 200
    assert empty.json()["messages"] == []

    # 拉一次真实消息并 ack，产生一条时延样本
    pulled = await client.get(
        "/v1/dsh/pull",
        params={"device_id": device_id, "since": 0},
        headers=auth(token),
    )
    seqs = [m["seq"] for m in pulled.json()["messages"]]
    await asyncio.sleep(0.05)
    acked = await client.post(
        "/v1/dsh/ack",
        json={"device_id": device_id, "seqs": seqs},
        headers=auth(token),
    )
    assert acked.status_code == 200

    response = await client.get("/v1/dsh/metrics", headers=auth(token))
    assert response.status_code == 200
    body = response.json()

    assert body["push_total"] == 2
    assert body["push_duplicate"] == 1
    assert body["pull_total"] == 2
    assert body["pull_empty"] == 1
    latency = body["deliver_latency_ms"]
    assert latency["samples"] == len(seqs)
    # 至少 50ms（上面 sleep 过），说明口径真的是 created_at → ack
    assert latency["p95"] >= 50
    assert set(body["reminders"]) == {"sweeps", "fired", "last_sweep_ms"}
    assert "devices_online" in body and "queue_depth" in body


async def test_metrics_requires_login(client: AsyncClient) -> None:
    response = await client.get("/v1/dsh/metrics")
    assert response.status_code == 401


async def test_metrics_split_counters_by_device(client: AsyncClient) -> None:
    """`by_device` 要能回答「是哪一端在空转」（m04330 提的 P1）。

    全局计数只能看出总量：Windows 断线时 30 秒一次、App 是自适应的，
    混在一起就没法判断该优化谁。
    """
    dsh_metrics.reset()
    data = await register_user(client, username="metricdev")
    token = data["tokens"]["access_token"]
    phone = await register_device(client, token)
    pc = await register_device(client, token)
    phone_id = phone["device_id"]
    pc_id = pc["device_id"]

    # 两台设备各拉一次空
    for dev in (phone_id, pc_id):
        response = await client.get(
            "/v1/dsh/pull", params={"device_id": dev, "since": 0}, headers=auth(token)
        )
        assert response.status_code == 200

    # 广播（没有 device_id）单独占一档
    broadcast = await client.post(
        "/v1/dsh/push",
        json={"kind": "notify", "msg_id": "b-1", "payload": {"title": "广播"}},
        headers=auth(token),
    )
    assert broadcast.status_code == 200, broadcast.text

    body = (await client.get("/v1/dsh/metrics", headers=auth(token))).json()

    by_device = body["by_device"]
    assert by_device[phone_id]["pull"] == 1
    assert by_device[pc_id]["pull"] == 1
    assert by_device[phone_id]["pull_empty"] == 1
    # 广播落在 "-" 档，不会串进具体设备
    assert by_device[dsh_metrics.BROADCAST]["push"] == 1
    assert "push" not in by_device[phone_id] or by_device[phone_id]["push"] == 0
