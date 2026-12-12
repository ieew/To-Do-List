"""任务树复合命令：步骤提升与两种删除分支。"""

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


async def _setup(client: AsyncClient, *task_ids: str) -> tuple[str, str, str]:
    data = await register_user(client)
    token = data["tokens"]["access_token"]
    user_id = data["user"]["user_id"]
    workspace_id = data["default_workspace_id"]
    ops: list[dict] = []
    for index, task_id in enumerate(task_ids):
        ops.extend(
            task_create_ops(
                workspace_id=workspace_id,
                task_id=task_id,
                list_id=f"{workspace_id}-today",
                actor_id=user_id,
                base_ms=now_ms() + index * 1000,
            )
        )
    response = await push_ops(client, token, ops)
    assert response.status_code == 200, response.text
    assert all(item["status"] == "accepted" for item in response.json()["results"])
    return token, user_id, workspace_id


async def _projection(client: AsyncClient, token: str, workspace_id: str) -> dict[str, dict]:
    response = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    assert response.status_code == 200, response.text
    return {task["id"]: task for task in response.json()["tasks"]}


async def test_promote_step_creates_child_and_is_idempotent(client: AsyncClient) -> None:
    token, user_id, workspace_id = await _setup(client, "task-root")
    steps = [
        make_op(
            op_id="step-add",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="task-root",
            field="__subtask",
            value="step-1",
            actor_id=user_id,
            operation="add",
            physical_ms=now_ms() + 1000,
        ),
        make_op(
            op_id="step-text",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="task-root",
            field="__subtask:step-1:text",
            value="断电检查",
            actor_id=user_id,
            physical_ms=now_ms() + 1100,
        ),
        make_op(
            op_id="step-done",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="task-root",
            field="__subtask:step-1:done",
            value=True,
            actor_id=user_id,
            physical_ms=now_ms() + 1200,
        ),
    ]
    accepted = await push_ops(client, token, steps)
    assert all(item["status"] == "accepted" for item in accepted.json()["results"])

    payload = {"workspace_id": workspace_id, "step_id": "step-1", "command_id": "cmd-1"}
    first = await client.post("/v1/tasks/task-root/promote-step", json=payload, headers=auth(token))
    assert first.status_code == 200, first.text
    body = first.json()
    assert body["created"] is True
    new_task_id = body["task_id"]

    tasks = await _projection(client, token, workspace_id)
    created = tasks[new_task_id]
    assert created["title"] == "断电检查"
    assert created["status"] == "done"
    assert created["parent_id"] == "task-root"
    assert created["parent_status"] == "ok"
    assert tasks["task-root"]["subtasks"] == []

    again = await client.post("/v1/tasks/task-root/promote-step", json=payload, headers=auth(token))
    assert again.status_code == 200
    assert again.json() == {
        "task_id": new_task_id,
        "created": False,
    }


async def test_delete_branch_promote_reparents_direct_children(client: AsyncClient) -> None:
    token, user_id, workspace_id = await _setup(client, "task-root", "task-child", "task-grand")
    links = [
        make_op(
            op_id="child-parent",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="task-child",
            field="parent_task_id",
            value="task-root",
            actor_id=user_id,
            physical_ms=now_ms() + 1000,
        ),
        make_op(
            op_id="grand-parent",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="task-grand",
            field="parent_task_id",
            value="task-child",
            actor_id=user_id,
            physical_ms=now_ms() + 1100,
        ),
    ]
    assert all(
        item["status"] == "accepted"
        for item in (await push_ops(client, token, links)).json()["results"]
    )

    response = await client.post(
        "/v1/tasks/task-root/delete-branch",
        json={
            "workspace_id": workspace_id,
            "mode": "promote",
            "command_id": "del-1",
            "expected_child_ids": ["task-child"],
        },
        headers=auth(token),
    )
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["deleted"] == ["task-root"]
    assert body["reparented"] == ["task-child"]

    tasks = await _projection(client, token, workspace_id)
    assert "task-root" not in tasks
    assert tasks["task-child"]["parent_id"] is None
    assert tasks["task-grand"]["parent_id"] == "task-child"


async def test_delete_branch_cascade_removes_subtree(client: AsyncClient) -> None:
    token, user_id, workspace_id = await _setup(client, "task-root", "task-child", "task-grand")
    links = [
        make_op(
            op_id="child-parent",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="task-child",
            field="parent_task_id",
            value="task-root",
            actor_id=user_id,
            physical_ms=now_ms() + 1000,
        ),
        make_op(
            op_id="grand-parent",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="task-grand",
            field="parent_task_id",
            value="task-child",
            actor_id=user_id,
            physical_ms=now_ms() + 1100,
        ),
    ]
    assert all(
        item["status"] == "accepted"
        for item in (await push_ops(client, token, links)).json()["results"]
    )

    response = await client.post(
        "/v1/tasks/task-root/delete-branch",
        json={"workspace_id": workspace_id, "mode": "cascade", "command_id": "del-2"},
        headers=auth(token),
    )
    assert response.status_code == 200, response.text
    assert sorted(response.json()["deleted"]) == ["task-child", "task-grand", "task-root"]

    tasks = await _projection(client, token, workspace_id)
    assert tasks == {}


async def test_delete_branch_rejects_stale_expected_children(client: AsyncClient) -> None:
    token, user_id, workspace_id = await _setup(client, "task-root", "task-child")
    link = make_op(
        op_id="child-parent",
        workspace_id=workspace_id,
        entity_type="task",
        entity_id="task-child",
        field="parent_task_id",
        value="task-root",
        actor_id=user_id,
        physical_ms=now_ms() + 1000,
    )
    await push_ops(client, token, [link])

    response = await client.post(
        "/v1/tasks/task-root/delete-branch",
        json={
            "workspace_id": workspace_id,
            "mode": "promote",
            "command_id": "del-3",
            "expected_child_ids": [],
        },
        headers=auth(token),
    )
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "tree_conflict"


async def test_promote_missing_step_is_rejected(client: AsyncClient) -> None:
    token, _user_id, workspace_id = await _setup(client, "task-root")
    response = await client.post(
        "/v1/tasks/task-root/promote-step",
        json={"workspace_id": workspace_id, "step_id": "nope", "command_id": "cmd-9"},
        headers=auth(token),
    )
    assert response.status_code == 404
    assert response.json()["error"]["code"] == "step_not_found"
