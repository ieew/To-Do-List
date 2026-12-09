"""工作区投影读接口：全量投影、已完成任务分页、权限。"""

from __future__ import annotations

from httpx import AsyncClient

from .conftest import (
    auth,
    make_op,
    now_ms,
    push_ops,
    register_user,
    task_create_ops,
)


def _workspace_of(data: dict) -> str:
    return data["default_workspace_id"]


async def _seed_task(
    client: AsyncClient, token: str, data: dict, task_id: str, *, done: bool = False
) -> None:
    workspace_id = _workspace_of(data)
    list_id = f"{workspace_id}-today"
    ops = task_create_ops(
        workspace_id=workspace_id,
        task_id=task_id,
        list_id=list_id,
        actor_id=data["user"]["user_id"],
        title=task_id,
    )
    if done:
        ops.append(
            make_op(
                op_id=f"{task_id}-done",
                workspace_id=workspace_id,
                entity_type="task",
                entity_id=task_id,
                field="status",
                value="done",
                actor_id=data["user"]["user_id"],
                physical_ms=now_ms() + 1000,
                counter=100,
            )
        )
    response = await push_ops(client, token, ops)
    assert response.status_code == 200, response.text


async def test_projection_lists_tasks(client: AsyncClient) -> None:
    data = await register_user(client, username="alice")
    token = data["tokens"]["access_token"]
    await _seed_task(client, token, data, "task-1")

    workspace_id = _workspace_of(data)
    response = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["workspace_id"] == workspace_id
    assert body["role"] == "owner"
    assert body["completed_total"] == 0
    assert body["completed_limit"] == 5
    assert body["completed_offset"] == 0
    assert body["server_seq"] > 0
    titles = [task["title"] for task in body["tasks"]]
    assert "task-1" in titles
    assert body["lists"], "至少有一个清单"


async def test_completed_tasks_paginate(client: AsyncClient) -> None:
    data = await register_user(client, username="alice")
    token = data["tokens"]["access_token"]
    for index in range(7):
        await _seed_task(client, token, data, f"done-{index}", done=True)

    workspace_id = _workspace_of(data)
    first = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    body = first.json()
    assert body["completed_total"] == 7
    assert len([t for t in body["tasks"] if t["status"] == "done"]) == 5
    assert body["completed_limit"] == 5

    more = await client.get(
        f"/v1/projections/{workspace_id}",
        params={"completed_limit": 5, "completed_offset": 5},
        headers=auth(token),
    )
    assert more.status_code == 200
    assert len([t for t in more.json()["tasks"] if t["status"] == "done"]) == 2
    assert more.json()["completed_offset"] == 5


async def test_projection_for_non_member_is_hidden(client: AsyncClient) -> None:
    alice = await register_user(client, username="alice")
    bob = await register_user(client, username="bob")
    workspace_id = _workspace_of(alice)
    response = await client.get(
        f"/v1/projections/{workspace_id}", headers=auth(bob["tokens"]["access_token"])
    )
    assert response.status_code == 404
    assert response.json()["error"]["code"] == "workspace_not_found"


async def test_completed_limit_validation(client: AsyncClient) -> None:
    data = await register_user(client, username="alice")
    token = data["tokens"]["access_token"]
    workspace_id = _workspace_of(data)
    response = await client.get(
        f"/v1/projections/{workspace_id}",
        params={"completed_limit": 0},
        headers=auth(token),
    )
    assert response.status_code == 400
    assert response.json()["error"]["code"] == "invalid_request"
