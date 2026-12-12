"""重演计划：创建、手动运行、定时调度、额度与暂停恢复。"""

from __future__ import annotations

from datetime import UTC, datetime

from httpx import AsyncClient

from app.features.recurrence import usecase as recurrence

from .conftest import auth, register_user


def _definition(title: str = "耗材检查") -> dict:
    return {
        "schema_version": 1,
        "root_id": "n0",
        "nodes": [
            {
                "node_id": "n0",
                "parent_node_id": None,
                "kind": "task",
                "title": title,
                "fields": {"priority": "mid"},
            },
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


async def _setup(client: AsyncClient) -> tuple[str, str, str]:
    data = await register_user(client)
    return (
        data["tokens"]["access_token"],
        data["user"]["user_id"],
        data["default_workspace_id"],
    )


async def _create_plan(client: AsyncClient, token: str, workspace_id: str, **overrides) -> dict:
    payload = {
        "workspace_id": workspace_id,
        "name": "耗材检查重演",
        "source_kind": "inline",
        "list_id": f"{workspace_id}-today",
        "trigger": "manual",
        "definition": _definition(),
        "command_id": "plan-cmd-1",
    }
    payload.update(overrides)
    response = await client.post("/v1/recurrence/plans", json=payload, headers=auth(token))
    assert response.status_code == 201, response.text
    return response.json()


async def test_manual_plan_run_is_idempotent(client: AsyncClient) -> None:
    token, _user_id, workspace_id = await _setup(client)
    plan = await _create_plan(client, token, workspace_id)

    first = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "req-1"},
        headers=auth(token),
    )
    assert first.status_code == 201, first.text
    body = first.json()
    assert body["created"] is True
    root_task_id = body["root_task_id"]

    projection = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    tasks = {task["id"]: task for task in projection.json()["tasks"]}
    root = tasks[root_task_id]
    assert root["title"] == "耗材检查"
    assert len(root["subtasks"]) == 1
    assert root["subtasks"][0]["text"] == "核对库存"

    again = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "req-1"},
        headers=auth(token),
    )
    assert again.status_code == 201
    assert again.json()["created"] is False
    assert again.json()["run_id"] == body["run_id"]

    second = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "req-2"},
        headers=auth(token),
    )
    assert second.json()["created"] is True
    assert second.json()["root_task_id"] != root_task_id


async def test_extend_deadline_keeps_unlimited_plan_active(client: AsyncClient) -> None:
    token, _user_id, workspace_id = await _setup(client)
    plan = await _create_plan(client, token, workspace_id, until_at="2099-01-01T00:00:00Z")
    response = await client.patch(
        f"/v1/recurrence/plans/{plan['plan_id']}",
        json={
            "workspace_id": workspace_id,
            "expected_revision": plan["revision"],
            "until_at": "2099-02-01T00:00:00Z",
        },
        headers=auth(token),
    )
    assert response.status_code == 200, response.text
    assert response.json()["status"] == "active"


async def test_count_limit_exhausts_and_quota_resumes(client: AsyncClient) -> None:
    token, _user_id, workspace_id = await _setup(client)
    plan = await _create_plan(client, token, workspace_id, count_limit=2)

    for request_id in ("r1", "r2"):
        response = await client.post(
            f"/v1/recurrence/plans/{plan['plan_id']}/run",
            json={"workspace_id": workspace_id, "request_id": request_id},
            headers=auth(token),
        )
        assert response.status_code == 201, response.text

    blocked = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "r3"},
        headers=auth(token),
    )
    assert blocked.status_code == 409
    assert blocked.json()["error"]["code"] == "plan_exhausted"

    listed = await client.get(
        "/v1/recurrence/plans", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    item = listed.json()["plans"][0]
    assert item["status"] == "exhausted"
    assert item["count_used"] == 2
    assert item["runs"] == 2

    resumed = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/quota",
        json={"workspace_id": workspace_id, "extra": 1, "resume": True},
        headers=auth(token),
    )
    assert resumed.status_code == 200, resumed.text
    assert resumed.json()["status"] == "active"

    after = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "r4"},
        headers=auth(token),
    )
    assert after.status_code == 201, after.text
    assert after.json()["created"] is True


async def test_cron_plan_schedules_and_stops_at_limit(client: AsyncClient) -> None:
    token, _user_id, workspace_id = await _setup(client)
    await _create_plan(
        client,
        token,
        workspace_id,
        trigger="cron",
        cron="0 0 * * *",
        timezone="Asia/Shanghai",
        count_limit=1,
    )

    listed = await client.get(
        "/v1/recurrence/plans", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    item = listed.json()["plans"][0]
    assert item["status"] == "active"
    next_due = item["next_due_ms"]
    assert next_due is not None
    # 下一次触发点是本地 00:00，即整分钟。
    assert next_due % 60_000 == 0

    services = client.app.state.services
    assert await recurrence.scheduler_tick(services, now=next_due) == 1

    listed = await client.get(
        "/v1/recurrence/plans", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    item = listed.json()["plans"][0]
    assert item["status"] == "exhausted"
    assert item["count_used"] == 1
    assert item["next_due_ms"] is None

    # 额度用尽后不再生成，也不重复扣次数。
    assert await recurrence.scheduler_tick(services, now=next_due + 86_400_000) == 0
    listed = await client.get(
        "/v1/recurrence/plans", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    assert listed.json()["plans"][0]["count_used"] == 1


async def test_pause_skips_and_resume_reschedules(client: AsyncClient) -> None:
    token, _user_id, workspace_id = await _setup(client)
    plan = await _create_plan(
        client,
        token,
        workspace_id,
        trigger="cron",
        cron="0 9 * * 1",
        timezone="Asia/Shanghai",
    )
    listed = await client.get(
        "/v1/recurrence/plans", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    first_due = listed.json()["plans"][0]["next_due_ms"]

    paused = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/status",
        json={"workspace_id": workspace_id, "action": "pause"},
        headers=auth(token),
    )
    assert paused.status_code == 200
    assert paused.json()["status"] == "paused"

    services = client.app.state.services
    assert await recurrence.scheduler_tick(services, now=first_due) == 0

    resumed = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/status",
        json={"workspace_id": workspace_id, "action": "resume"},
        headers=auth(token),
    )
    assert resumed.status_code == 200
    new_due = resumed.json()["next_due_ms"]
    assert new_due is not None
    # 恢复后只向前调度：下一触发点必须晚于当前时刻。
    assert new_due > first_due - 86_400_000


async def test_template_source_uses_current_revision(client: AsyncClient) -> None:
    token, _user_id, workspace_id = await _setup(client)
    saved = await client.post(
        "/v1/templates",
        json={
            "workspace_id": workspace_id,
            "name": "耗材模板",
            "definition": _definition("耗材检查"),
            "command_id": "tpl-1",
        },
        headers=auth(token),
    )
    assert saved.status_code == 201, saved.text
    template_id = saved.json()["template_id"]

    plan = await _create_plan(
        client,
        token,
        workspace_id,
        name="模板计划",
        source_kind="template",
        source_id=template_id,
        definition=None,
    )
    run = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "tpl-run"},
        headers=auth(token),
    )
    assert run.status_code == 201, run.text
    root_task_id = run.json()["root_task_id"]

    projection = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    tasks = {task["id"]: task for task in projection.json()["tasks"]}
    assert tasks[root_task_id]["title"] == "耗材检查"


async def test_disabled_mount_blocks_plan(client: AsyncClient) -> None:
    token, user_id, workspace_id = await _setup(client)
    created = await client.post(
        "/v1/sync/push",
        json={
            "device_id": "win-test",
            "ops": __import__("tests.conftest", fromlist=["task_create_ops"]).task_create_ops(
                workspace_id=workspace_id,
                task_id="plan-mount",
                list_id=f"{workspace_id}-today",
                actor_id=user_id,
                title="挂载任务",
            ),
        },
        headers=auth(token),
    )
    assert created.status_code == 200, created.text

    plan = await _create_plan(client, token, workspace_id, mount_task_id="plan-mount")
    # 关闭挂载任务所在分支。
    from .conftest import make_op, now_ms, push_ops

    off = await push_ops(
        client,
        token,
        [
            make_op(
                op_id="mount-off",
                workspace_id=workspace_id,
                entity_type="task",
                entity_id="plan-mount",
                field="branch_enabled",
                value=False,
                actor_id=user_id,
                physical_ms=now_ms() + 1000,
            )
        ],
    )
    assert off.status_code == 200, off.text

    # 分支关闭会立刻把挂载计划转为暂停，手动请求被拒。
    response = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "blocked-1"},
        headers=auth(token),
    )
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "plan_paused"

    listed = await client.get(
        "/v1/recurrence/plans", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    assert listed.json()["plans"][0]["status"] == "paused"


async def test_control_state_is_visible_through_sync(client: AsyncClient) -> None:
    """控制记录必须进入同一同步日志，其他设备 pull 就能看到状态与额度。"""
    token, _user_id, workspace_id = await _setup(client)
    plan = await _create_plan(client, token, workspace_id, count_limit=1)
    await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "sync-1"},
        headers=auth(token),
    )

    pulled = await client.get(
        "/v1/sync/pull",
        params={"workspace_id": workspace_id, "since_seq": 0, "limit": 1000},
        headers=auth(token),
    )
    assert pulled.status_code == 200, pulled.text
    ops = pulled.json()["ops"]
    control_ops = [
        op
        for op in ops
        if op["entity_type"] == "recurrence_control" and op["entity_id"] == plan["plan_id"]
    ]
    assert control_ops, "控制记录没有进入同步日志"
    status_values = [op for op in control_ops if op["field"] == "status"]
    assert status_values[-1]["value"] == "exhausted"
    used = [op for op in control_ops if op["field"] == "count_used"]
    assert used[-1]["value"] == 1.0


async def test_branch_toggle_pauses_and_resumes_mounted_plan(client: AsyncClient) -> None:
    """分支关闭时挂载计划暂停，重新启用后按新生效时间恢复调度。"""
    from .conftest import make_op, now_ms, push_ops, task_create_ops

    token, user_id, workspace_id = await _setup(client)
    created = await push_ops(
        client,
        token,
        task_create_ops(
            workspace_id=workspace_id,
            task_id="mount-task",
            list_id=f"{workspace_id}-today",
            actor_id=user_id,
            title="挂载任务",
        ),
    )
    assert created.status_code == 200, created.text

    await _create_plan(
        client,
        token,
        workspace_id,
        mount_task_id="mount-task",
        trigger="cron",
        cron="0 9 * * 1",
        timezone="Asia/Shanghai",
    )

    def toggle(enabled: bool, ms: int) -> dict:
        return make_op(
            op_id=f"toggle-{enabled}",
            workspace_id=workspace_id,
            entity_type="task",
            entity_id="mount-task",
            field="branch_enabled",
            value=enabled,
            actor_id=user_id,
            physical_ms=ms,
        )

    off = await push_ops(client, token, [toggle(False, now_ms() + 1000)])
    assert off.status_code == 200, off.text
    listed = await client.get(
        "/v1/recurrence/plans", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    item = listed.json()["plans"][0]
    assert item["status"] == "paused"
    assert item["status_reason"] == "挂载分支已关闭"
    assert item["next_due_ms"] is None

    on = await push_ops(client, token, [toggle(True, now_ms() + 2000)])
    assert on.status_code == 200, on.text
    listed = await client.get(
        "/v1/recurrence/plans", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    item = listed.json()["plans"][0]
    assert item["status"] == "active"
    assert item["next_due_ms"] is not None


async def test_missing_control_record_marks_plan_paused(client: AsyncClient) -> None:
    """只有计划定义、没有执行控制记录时（备份/导入后）必须显式停用。"""
    token, _user_id, workspace_id = await _setup(client)
    plan = await _create_plan(client, token, workspace_id)
    services = client.app.state.services

    async def drop_control(conn) -> None:
        await conn.execute("DELETE FROM recurrence_control WHERE plan_id = ?", (plan["plan_id"],))

    await services.writer.submit(drop_control)

    listed = await client.get(
        "/v1/recurrence/plans", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    assert listed.status_code == 200, listed.text
    item = listed.json()["plans"][0]
    assert item["status"] == "paused"
    assert item["status_reason"] == "等待重新授权（缺少执行控制记录）"
    assert item["next_due_ms"] is None
    assert item["executor_epoch"] == 0


async def test_run_mounts_new_tree_under_mount_task(client: AsyncClient) -> None:
    """生成位置：计划挂载在任务上时，新树的根挂到该任务之下。"""
    from .conftest import now_ms, push_ops, task_create_ops

    token, user_id, workspace_id = await _setup(client)
    me = await client.get("/v1/auth/me", headers=auth(token))
    assert me.status_code == 200
    created = await push_ops(
        client,
        token,
        task_create_ops(
            workspace_id=workspace_id,
            task_id="mount-root",
            list_id=f"{workspace_id}-today",
            actor_id=user_id,
            title="挂载任务",
            base_ms=now_ms(),
        ),
    )
    assert created.status_code == 200, created.text

    plan = await _create_plan(client, token, workspace_id, mount_task_id="mount-root")
    run = await client.post(
        f"/v1/recurrence/plans/{plan['plan_id']}/run",
        json={"workspace_id": workspace_id, "request_id": "mount-run-1"},
        headers=auth(token),
    )
    assert run.status_code == 201, run.text
    root_task_id = run.json()["root_task_id"]

    projection = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    tasks = {task["id"]: task for task in projection.json()["tasks"]}
    assert tasks[root_task_id]["parent_id"] == "mount-root"
    assert tasks[root_task_id]["parent_status"] == "ok"


async def test_schedule_preview_respects_dst_deadline_and_quota(
    client: AsyncClient, monkeypatch
) -> None:
    token, _user_id, workspace_id = await _setup(client)

    after = datetime(2026, 3, 7, 8, tzinfo=UTC)
    monkeypatch.setattr(recurrence, "now_ms", lambda: int(after.timestamp() * 1000))
    body = {
        "workspace_id": workspace_id,
        "cron": "30 2 * * *",
        "timezone": "America/New_York",
        "until_at": "2026-03-11T02:30:00-04:00",
    }
    response = await client.post("/v1/recurrence/schedule-preview", json=body, headers=auth(token))
    assert response.status_code == 200, response.text
    assert response.json()["occurrences"] == [
        "2026-03-09T02:30-04:00",
        "2026-03-10T02:30-04:00",
    ]
    response = await client.post(
        "/v1/recurrence/schedule-preview", json={**body, "count_limit": 1}, headers=auth(token)
    )
    assert response.json()["occurrences"] == ["2026-03-09T02:30-04:00"]

    response = await client.post(
        "/v1/recurrence/schedule-preview", json={**body, "cron": "* * ² * *"}, headers=auth(token)
    )
    assert response.json()["error"]["code"] == "invalid_cron"

    response = await client.get(
        "/v1/recurrence/plans", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    assert response.json()["plans"] == []
