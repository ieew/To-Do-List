"""v2 同步入口：强制声明协议版本，行为与 v1 等价。"""

from __future__ import annotations

from httpx import AsyncClient

from .conftest import auth, now_ms, register_user, task_create_ops


async def test_v2_push_requires_protocol_header(client: AsyncClient) -> None:
    data = await register_user(client)
    token = data["tokens"]["access_token"]
    user_id = data["user"]["user_id"]
    workspace_id = data["default_workspace_id"]
    ops = task_create_ops(
        workspace_id=workspace_id,
        task_id="v2-task",
        list_id=f"{workspace_id}-today",
        actor_id=user_id,
        base_ms=now_ms(),
    )

    missing = await client.post(
        "/v2/sync/push", json={"device_id": "win-test", "ops": ops}, headers=auth(token)
    )
    assert missing.status_code == 400
    assert missing.json()["error"]["code"] == "invalid_request"

    accepted = await client.post(
        "/v2/sync/push",
        json={"device_id": "win-test", "ops": ops},
        headers={**auth(token), "X-Protocol-Version": "1.1"},
    )
    assert accepted.status_code == 200, accepted.text
    assert all(item["status"] == "accepted" for item in accepted.json()["results"])


async def test_v2_pull_returns_groups_field(client: AsyncClient) -> None:
    data = await register_user(client)
    token = data["tokens"]["access_token"]
    workspace_id = data["default_workspace_id"]

    response = await client.get(
        "/v2/sync/pull",
        params={"workspace_id": workspace_id, "since_seq": 0, "limit": 10},
        headers=auth(token),
    )
    assert response.status_code == 200, response.text
    body = response.json()
    # 注册过程本身产生了工作区与成员 op，这里只关心 groups 字段存在且尚无复合命令。
    assert body["groups"] == []
    assert body["next_seq"] >= 0
