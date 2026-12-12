"""任务树命令的服务端即时校验：父引用、环、保留字段与来源。"""

from __future__ import annotations

from httpx import AsyncClient

from .conftest import (
    make_op,
    now_ms,
    push_ops,
    register_user,
    task_create_ops,
    workspace_create_ops,
)


async def _setup(client: AsyncClient) -> tuple[str, str, str]:
    data = await register_user(client)
    return (
        data["tokens"]["access_token"],
        data["user"]["user_id"],
        data["default_workspace_id"],
    )


async def _create_tasks(
    client: AsyncClient, token: str, workspace_id: str, user_id: str, *task_ids: str
) -> None:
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


def _parent_op(workspace_id: str, user_id: str, task_id: str, parent_id: str | None) -> dict:
    return make_op(
        op_id=f"parent-{task_id}-{parent_id}",
        workspace_id=workspace_id,
        entity_type="task",
        entity_id=task_id,
        field="parent_task_id",
        value=parent_id,
        actor_id=user_id,
        physical_ms=now_ms() + 5000,
    )


async def test_bind_and_unbind_parent_keeps_task(client: AsyncClient) -> None:
    token, user_id, workspace_id = await _setup(client)
    await _create_tasks(client, token, workspace_id, user_id, "task-root", "task-child")

    bound = await push_ops(
        client, token, [_parent_op(workspace_id, user_id, "task-child", "task-root")]
    )
    assert bound.status_code == 200
    assert bound.json()["results"][0]["status"] == "accepted"

    unbound = await push_ops(client, token, [_parent_op(workspace_id, user_id, "task-child", None)])
    assert unbound.status_code == 200
    assert unbound.json()["results"][0]["status"] == "accepted"

    projection = await client.get(
        f"/v1/projections/{workspace_id}",
        headers={"Authorization": f"Bearer {token}"},
    )
    assert projection.status_code == 200
    task = next(item for item in projection.json()["tasks"] if item["id"] == "task-child")
    assert task["parent_task_id"] is None
    assert task["parent_id"] is None
    assert task["parent_status"] is None


async def test_self_parent_is_rejected(client: AsyncClient) -> None:
    token, user_id, workspace_id = await _setup(client)
    await _create_tasks(client, token, workspace_id, user_id, "task-self")

    response = await push_ops(
        client, token, [_parent_op(workspace_id, user_id, "task-self", "task-self")]
    )
    result = response.json()["results"][0]
    assert result["status"] == "rejected"
    assert result["error"]["code"] == "invalid_parent"


async def test_cross_workspace_parent_is_rejected(client: AsyncClient) -> None:
    token, user_id, workspace_id = await _setup(client)
    second = workspace_create_ops(workspace_id=f"{workspace_id}-other", user_id=user_id)
    created = await push_ops(client, token, second)
    assert created.status_code == 200, created.text
    other_workspace = f"{workspace_id}-other"
    await _create_tasks(client, token, other_workspace, user_id, "task-foreign")
    await _create_tasks(client, token, workspace_id, user_id, "task-local")

    response = await push_ops(
        client, token, [_parent_op(workspace_id, user_id, "task-local", "task-foreign")]
    )
    result = response.json()["results"][0]
    assert result["status"] == "rejected"
    assert result["error"]["code"] == "invalid_parent"


async def test_parent_cycle_is_rejected(client: AsyncClient) -> None:
    token, user_id, workspace_id = await _setup(client)
    await _create_tasks(client, token, workspace_id, user_id, "task-a", "task-b")

    first = await push_ops(client, token, [_parent_op(workspace_id, user_id, "task-a", "task-b")])
    assert first.json()["results"][0]["status"] == "accepted"

    second = await push_ops(client, token, [_parent_op(workspace_id, user_id, "task-b", "task-a")])
    result = second.json()["results"][0]
    assert result["status"] == "rejected"
    assert result["error"]["code"] == "parent_cycle"


async def test_reserved_fields_and_system_source_are_rejected(client: AsyncClient) -> None:
    token, user_id, workspace_id = await _setup(client)
    await _create_tasks(client, token, workspace_id, user_id, "task-reserved")

    reserved = make_op(
        op_id="reserved-run",
        workspace_id=workspace_id,
        entity_type="task",
        entity_id="task-reserved",
        field="recurrence_run_id",
        value="run-1",
        actor_id=user_id,
        physical_ms=now_ms() + 1000,
    )
    system = make_op(
        op_id="system-title",
        workspace_id=workspace_id,
        entity_type="task",
        entity_id="task-reserved",
        field="title",
        value="服务端标题",
        actor_id=user_id,
        physical_ms=now_ms() + 2000,
        source="system",
    )
    response = await push_ops(client, token, [reserved, system])
    results = response.json()["results"]
    assert results[0]["status"] == "rejected"
    assert results[0]["error"]["code"] == "reserved_field"
    assert results[1]["status"] == "rejected"
    assert results[1]["error"]["code"] == "reserved_source"


async def test_branch_toggle_and_view_default_accepted(client: AsyncClient) -> None:
    token, user_id, workspace_id = await _setup(client)
    await _create_tasks(client, token, workspace_id, user_id, "task-toggle")

    ops = [
        make_op(
            op_id="branch-off",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="task-toggle",
            field="branch_enabled",
            value=False,
            actor_id=user_id,
            physical_ms=now_ms() + 1000,
        ),
        make_op(
            op_id="branch-view",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="task-toggle",
            field="branch_view_default",
            value="graph",
            actor_id=user_id,
            physical_ms=now_ms() + 1100,
        ),
    ]
    response = await push_ops(client, token, ops)
    assert [item["status"] for item in response.json()["results"]] == ["accepted", "accepted"]
