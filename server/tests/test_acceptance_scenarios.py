"""设计文档第 6 节的典型验收场景（服务端可验证部分）。"""

from __future__ import annotations

from httpx import AsyncClient

from .conftest import auth, make_op, now_ms, push_ops, register_user, task_create_ops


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
                title=f"任务 {task_id}",
                base_ms=now_ms() + index * 1000,
            )
        )
    if ops:
        pushed = await push_ops(client, token, ops)
        assert pushed.status_code == 200, pushed.text
    return token, user_id, workspace_id


async def _projection(client: AsyncClient, token: str, workspace_id: str) -> dict[str, dict]:
    response = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    assert response.status_code == 200, response.text
    return {task["id"]: task for task in response.json()["tasks"]}


async def test_scenario_bind_then_unbind_keeps_identity(client: AsyncClient) -> None:
    """场景 1：普通待办绑定到复杂任务分支，再解除归属，ID/清单/提醒/历史一致。"""
    token, user_id, workspace_id = await _setup(
        client, "task-maintain", "task-prepare", "task-supplier"
    )
    remind_at = "2026-12-20T09:00:00+08:00"

    bind_ops = [
        make_op(
            op_id="prepare-parent",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="task-prepare",
            field="parent_task_id",
            value="task-maintain",
            actor_id=user_id,
            physical_ms=now_ms() + 2000,
        ),
        make_op(
            op_id="supplier-remind",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="task-supplier",
            field="remind_at",
            value=remind_at,
            actor_id=user_id,
            physical_ms=now_ms() + 2100,
        ),
        make_op(
            op_id="supplier-parent",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="task-supplier",
            field="parent_task_id",
            value="task-prepare",
            actor_id=user_id,
            physical_ms=now_ms() + 2200,
        ),
    ]
    assert all(
        item["status"] == "accepted"
        for item in (await push_ops(client, token, bind_ops)).json()["results"]
    )

    before = (await _projection(client, token, workspace_id))["task-supplier"]
    assert before["parent_id"] == "task-prepare"
    assert before["parent_status"] == "ok"

    unbind = make_op(
        op_id="supplier-unbind",
        workspace_id=workspace_id,
        entity_type="task",
        entity_id="task-supplier",
        field="parent_task_id",
        value=None,
        actor_id=user_id,
        physical_ms=now_ms() + 3000,
    )
    assert (await push_ops(client, token, [unbind])).json()["results"][0]["status"] == "accepted"

    after = (await _projection(client, token, workspace_id))["task-supplier"]
    assert after["parent_task_id"] is None
    assert after["parent_id"] is None
    assert after["parent_status"] is None
    # 其余身份信息不变。
    for field in ("id", "title", "list_id", "status", "remind_at", "created_at", "category_ids"):
        assert after[field] == before[field], field

    timeline = await client.get(
        "/v1/history/timeline",
        params={"workspace_id": workspace_id, "task_id": "task-supplier"},
        headers=auth(token),
    )
    assert timeline.status_code == 200, timeline.text
    entries = (
        timeline.json()["entries"] if "entries" in timeline.json() else timeline.json()["items"]
    )
    assert any(item.get("field") == "parent_task_id" for item in entries)


async def test_scenario_disabled_branch_keeps_progress(client: AsyncClient) -> None:
    """场景 2：模板生成的关闭分支可启用、执行一部分、再关闭并重新启用，进度保留。"""
    token, _user_id, workspace_id = await _setup(client)
    definition = {
        "schema_version": 1,
        "root_id": "n0",
        "nodes": [
            {"node_id": "n0", "parent_node_id": None, "kind": "task", "title": "设备维护"},
            {
                "node_id": "n1",
                "parent_node_id": "n0",
                "kind": "task",
                "title": "更换备件",
                "branch_enabled": False,
            },
            {
                "node_id": "n2",
                "parent_node_id": "n1",
                "kind": "checklist",
                "text": "订购螺栓",
                "done": False,
                "order": 1.0,
            },
        ],
    }
    saved = await client.post(
        "/v1/templates",
        json={
            "workspace_id": workspace_id,
            "name": "设备维护模板",
            "definition": definition,
            "command_id": "acc-tpl-1",
        },
        headers=auth(token),
    )
    assert saved.status_code == 201, saved.text

    created = await client.post(
        f"/v1/templates/{saved.json()['template_id']}/instantiate",
        json={
            "workspace_id": workspace_id,
            "list_id": f"{workspace_id}-today",
            "command_id": "acc-inst-1",
        },
        headers=auth(token),
    )
    assert created.status_code == 201, created.text
    root_id = created.json()["root_task_id"]

    tasks = await _projection(client, token, workspace_id)
    child = next(task for task in tasks.values() if task["title"] == "更换备件")
    assert child["branch_enabled"] is False
    assert child["effective_enabled"] is False
    # 关闭的子分支不计入父进度。
    assert tasks[root_id]["progress_total"] == 0

    enable = make_op(
        op_id="acc-enable",
        workspace_id=workspace_id,
        entity_type="task",
        entity_id=child["id"],
        field="branch_enabled",
        value=True,
        actor_id=_user_id,
        physical_ms=now_ms() + 5000,
    )
    assert (await push_ops(client, token, [enable])).json()["results"][0]["status"] == "accepted"
    tasks = await _projection(client, token, workspace_id)
    assert tasks[child["id"]]["effective_enabled"] is True
    assert tasks[root_id]["progress_total"] == 1

    # 完成这一步，再关闭分支：进度保留在数据里，只是退出活动统计。
    done = make_op(
        op_id="acc-step-done",
        workspace_id=workspace_id,
        entity_type="task",
        entity_id=child["id"],
        field="__subtask:" + tasks[child["id"]]["subtasks"][0]["id"] + ":done",
        value=True,
        actor_id=_user_id,
        physical_ms=now_ms() + 5100,
    )
    assert (await push_ops(client, token, [done])).json()["results"][0]["status"] == "accepted"
    tasks = await _projection(client, token, workspace_id)
    assert tasks[child["id"]]["progress_done"] == 1

    disable = make_op(
        op_id="acc-disable",
        workspace_id=workspace_id,
        entity_type="task",
        entity_id=child["id"],
        field="branch_enabled",
        value=False,
        actor_id=_user_id,
        physical_ms=now_ms() + 5200,
    )
    assert (await push_ops(client, token, [disable])).json()["results"][0]["status"] == "accepted"
    tasks = await _projection(client, token, workspace_id)
    assert tasks[child["id"]]["effective_enabled"] is False
    assert tasks[root_id]["progress_total"] == 0
    # 已完成状态没有被改写。
    assert tasks[child["id"]]["progress_done"] == 1
