"""原子组：复合命令的 op 落在同一连续区间，且 pull 能读到组边界。"""

from __future__ import annotations

from httpx import AsyncClient

from .conftest import auth, now_ms, push_ops, register_user, task_create_ops


async def _setup(client: AsyncClient) -> tuple[str, str, str]:
    data = await register_user(client)
    token = data["tokens"]["access_token"]
    user_id = data["user"]["user_id"]
    workspace_id = data["default_workspace_id"]
    ops = task_create_ops(
        workspace_id=workspace_id,
        task_id="group-root",
        list_id=f"{workspace_id}-today",
        actor_id=user_id,
        base_ms=now_ms(),
    )
    pushed = await push_ops(client, token, ops)
    assert pushed.status_code == 200, pushed.text
    return token, user_id, workspace_id


async def test_promote_step_records_atomic_group(client: AsyncClient) -> None:
    from .conftest import make_op

    token, user_id, workspace_id = await _setup(client)
    steps = [
        make_op(
            op_id="g-step-add",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="group-root",
            field="__subtask",
            value="step-1",
            actor_id=user_id,
            operation="add",
            physical_ms=now_ms() + 1000,
        ),
        make_op(
            op_id="g-step-text",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="group-root",
            field="__subtask:step-1:text",
            value="检查",
            actor_id=user_id,
            physical_ms=now_ms() + 1100,
        ),
    ]
    await push_ops(client, token, steps)

    response = await client.post(
        "/v1/tasks/group-root/promote-step",
        json={"workspace_id": workspace_id, "step_id": "step-1", "command_id": "group-cmd-1"},
        headers=auth(token),
    )
    assert response.status_code == 200, response.text

    pulled = await client.get(
        "/v1/sync/pull",
        params={"workspace_id": workspace_id, "since_seq": 0, "limit": 1000},
        headers=auth(token),
    )
    assert pulled.status_code == 200, pulled.text
    groups = pulled.json()["groups"]
    assert groups, "复合命令没有登记原子组"
    group = next(item for item in groups if item["group_id"] == "promote-step:group-cmd-1")
    assert group["kind"] == "task_tree"
    assert group["end_seq"] >= group["start_seq"]
    # 组区间内的 op 必须连续且都属于该工作区。
    member_seqs = list(range(group["start_seq"], group["end_seq"] + 1))
    ops_by_seq = {op["seq"]: op for op in pulled.json()["ops"]}
    for seq in member_seqs:
        assert seq in ops_by_seq, f"组内 seq {seq} 缺失"
        assert ops_by_seq[seq]["workspace_id"] == workspace_id


async def test_pull_extends_page_to_group_boundary(client: AsyncClient) -> None:
    """页尾落在组中间时必须补齐整组，再按实际最后序号重算 has_more。"""
    from .conftest import make_op

    token, user_id, workspace_id = await _setup(client)
    steps = [
        make_op(
            op_id="g2-step-add",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="group-root",
            field="__subtask",
            value="step-2",
            actor_id=user_id,
            operation="add",
            physical_ms=now_ms() + 1000,
        ),
        make_op(
            op_id="g2-step-text",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="group-root",
            field="__subtask:step-2:text",
            value="复检",
            actor_id=user_id,
            physical_ms=now_ms() + 1100,
        ),
    ]
    await push_ops(client, token, steps)
    promoted = await client.post(
        "/v1/tasks/group-root/promote-step",
        json={"workspace_id": workspace_id, "step_id": "step-2", "command_id": "group-cmd-2"},
        headers=auth(token),
    )
    assert promoted.status_code == 200, promoted.text

    full = await client.get(
        "/v1/sync/pull",
        params={"workspace_id": workspace_id, "since_seq": 0, "limit": 1000},
        headers=auth(token),
    )
    group = next(
        item for item in full.json()["groups"] if item["group_id"] == "promote-step:group-cmd-2"
    )

    partial = await client.get(
        "/v1/sync/pull",
        params={"workspace_id": workspace_id, "since_seq": group["start_seq"] - 1, "limit": 1},
        headers=auth(token),
    )
    assert partial.status_code == 200, partial.text
    body = partial.json()
    assert body["next_seq"] == group["end_seq"]
    member_seqs = [op["seq"] for op in body["ops"]]
    assert member_seqs == list(range(group["start_seq"], group["end_seq"] + 1))


async def test_large_group_is_still_completed(client: AsyncClient) -> None:
    """组大于「limit×2+1000」时也必须补齐，否则客户端永远装不上这一组。"""
    data = await register_user(client)
    token = data["tokens"]["access_token"]
    workspace_id = data["default_workspace_id"]

    nodes = [{"node_id": "n0", "parent_node_id": None, "kind": "task", "title": "根任务"}]
    for index in range(1, 130):
        nodes.append(
            {
                "node_id": f"n{index}",
                "parent_node_id": "n0",
                "kind": "task",
                "title": f"子任务 {index}",
            }
        )
    saved = await client.post(
        "/v1/templates",
        json={
            "workspace_id": workspace_id,
            "name": "大模板",
            "definition": {"schema_version": 1, "root_id": "n0", "nodes": nodes},
            "command_id": "big-template-1",
        },
        headers=auth(token),
    )
    assert saved.status_code == 201, saved.text

    created = await client.post(
        f"/v1/templates/{saved.json()['template_id']}/instantiate",
        json={
            "workspace_id": workspace_id,
            "list_id": f"{workspace_id}-today",
            "command_id": "big-instantiate-1",
        },
        headers=auth(token),
    )
    assert created.status_code == 201, created.text

    full = await client.get(
        "/v1/sync/pull",
        params={"workspace_id": workspace_id, "since_seq": 0, "limit": 1000},
        headers=auth(token),
    )
    group = next(
        item
        for item in full.json()["groups"]
        if item["group_id"] == "template-instantiate:big-instantiate-1"
    )
    assert group["op_count"] > 1002, "本用例需要一个超过旧上限的组"

    partial = await client.get(
        "/v1/sync/pull",
        params={"workspace_id": workspace_id, "since_seq": group["start_seq"] - 1, "limit": 1},
        headers=auth(token),
    )
    assert partial.status_code == 200, partial.text
    body = partial.json()
    assert body["next_seq"] == group["end_seq"]
    assert len(body["ops"]) == group["op_count"]
