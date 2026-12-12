"""任务模板：保存、列表与原子实例化。"""

from __future__ import annotations

from datetime import datetime

from httpx import AsyncClient

from .conftest import auth, register_user


def _definition(**overrides) -> dict:
    definition = {
        "schema_version": 1,
        "root_id": "n0",
        "nodes": [
            {
                "node_id": "n0",
                "parent_node_id": None,
                "kind": "task",
                "title": "设备维护",
                "fields": {
                    "notes": "季度保养",
                    "priority": "high",
                    "due_at": {"kind": "relative", "offset_seconds": 172_800},
                    "branch_order": 1.0,
                },
            },
            {
                "node_id": "n1",
                "parent_node_id": "n0",
                "kind": "task",
                "title": "更换备件",
                "branch_enabled": False,
                "fields": {"branch_order": 2.0},
            },
            {
                "node_id": "n2",
                "parent_node_id": "n0",
                "kind": "checklist",
                "text": "断电",
                "done": False,
                "order": 1.0,
            },
            {
                "node_id": "n3",
                "parent_node_id": "n1",
                "kind": "checklist",
                "text": "订购螺栓",
                "done": True,
                "order": 1.0,
            },
        ],
    }
    definition.update(overrides)
    return definition


async def _setup(client: AsyncClient) -> tuple[str, str, str]:
    data = await register_user(client)
    return (
        data["tokens"]["access_token"],
        data["user"]["user_id"],
        data["default_workspace_id"],
    )


async def _save(client: AsyncClient, token: str, workspace_id: str, **overrides) -> dict:
    payload = {
        "workspace_id": workspace_id,
        "name": "设备维护模板",
        "definition": _definition(**overrides),
        "command_id": "tpl-save-1",
    }
    response = await client.post("/v1/templates", json=payload, headers=auth(token))
    assert response.status_code == 201, response.text
    return response.json()


async def test_save_and_list_templates(client: AsyncClient) -> None:
    token, _user_id, workspace_id = await _setup(client)
    saved = await _save(client, token, workspace_id)
    assert saved["revision"] == 1

    listed = await client.get(
        "/v1/templates", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    assert listed.status_code == 200
    body = listed.json()
    assert len(body["templates"]) == 1
    template = body["templates"][0]
    assert template["id"] == saved["template_id"]
    assert template["name"] == "设备维护模板"
    assert template["definition"]["nodes"][0]["title"] == "设备维护"


async def test_instantiate_builds_tree_with_relative_dates(client: AsyncClient) -> None:
    token, _user_id, workspace_id = await _setup(client)
    saved = await _save(client, token, workspace_id)
    list_id = f"{workspace_id}-today"
    payload = {
        "workspace_id": workspace_id,
        "list_id": list_id,
        "command_id": "inst-1",
        "reference_ms": 1_700_000_000_000,
    }
    response = await client.post(
        f"/v1/templates/{saved['template_id']}/instantiate", json=payload, headers=auth(token)
    )
    assert response.status_code == 201, response.text
    body = response.json()
    assert body["created"] is True
    assert body["task_count"] == 2
    root_task_id = body["root_task_id"]

    projection = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    tasks = {task["id"]: task for task in projection.json()["tasks"]}
    root = tasks[root_task_id]
    assert root["title"] == "设备维护"
    assert root["priority"] == "high"
    assert root["notes"] == "季度保养"
    assert datetime.fromisoformat(root["due_at"]).timestamp() == 1_700_000_000 + 2 * 86_400
    # 「更换备件」在模板里默认关闭，不计入分母；只剩「断电」这一步。
    assert root["progress_total"] == 1
    assert len(root["subtasks"]) == 1
    assert root["subtasks"][0]["text"] == "断电"

    child = next(task for task in tasks.values() if task["title"] == "更换备件")
    assert child["parent_id"] == root_task_id
    assert child["branch_enabled"] is False
    assert child["effective_enabled"] is False

    again = await client.post(
        f"/v1/templates/{saved['template_id']}/instantiate", json=payload, headers=auth(token)
    )
    assert again.status_code == 201
    assert again.json()["created"] is False
    assert again.json()["root_task_id"] == root_task_id


async def test_invalid_definition_is_rejected(client: AsyncClient) -> None:
    token, _user_id, workspace_id = await _setup(client)
    two_roots = _definition(
        nodes=[
            {"node_id": "a", "parent_node_id": None, "kind": "task", "title": "甲"},
            {"node_id": "b", "parent_node_id": None, "kind": "task", "title": "乙"},
        ]
    )
    response = await client.post(
        "/v1/templates",
        json={
            "workspace_id": workspace_id,
            "name": "坏模板",
            "definition": two_roots,
            "command_id": "tpl-bad-1",
        },
        headers=auth(token),
    )
    assert response.status_code == 400
    assert response.json()["error"]["code"] == "invalid_template"


async def test_revision_conflict_is_rejected(client: AsyncClient) -> None:
    token, _user_id, workspace_id = await _setup(client)
    saved = await _save(client, token, workspace_id)
    payload = {
        "workspace_id": workspace_id,
        "template_id": saved["template_id"],
        "name": "改名",
        "definition": _definition(),
        "command_id": "tpl-save-2",
        "expected_revision": 5,
    }
    response = await client.post("/v1/templates", json=payload, headers=auth(token))
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "revision_conflict"


async def test_instantiate_applies_overrides(client: AsyncClient) -> None:
    """本次实例化的临时调整只作用于这一棵树，不写回模板。"""
    token, _user_id, workspace_id = await _setup(client)
    saved = await _save(client, token, workspace_id)
    list_id = f"{workspace_id}-today"

    response = await client.post(
        f"/v1/templates/{saved['template_id']}/instantiate",
        json={
            "workspace_id": workspace_id,
            "list_id": list_id,
            "command_id": "inst-override-1",
            "reference_ms": 1_700_000_000_000,
            "overrides": {
                "title": "本月设备维护",
                "notes": "临时说明",
                "priority": "low",
                "skip_node_ids": ["n3"],
                "deactivate_node_ids": ["n1"],
            },
        },
        headers=auth(token),
    )
    assert response.status_code == 201, response.text
    root_task_id = response.json()["root_task_id"]

    projection = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    tasks = {task["id"]: task for task in projection.json()["tasks"]}
    root = tasks[root_task_id]
    assert root["title"] == "本月设备维护"
    assert root["notes"] == "临时说明"
    assert root["priority"] == "low"
    assert len(root["subtasks"]) == 1  # n2 保留，n3 才被跳过

    child = next(task for task in tasks.values() if task["title"] == "更换备件")
    assert child["branch_enabled"] is False
    assert child["subtasks"] == []  # n3 被跳过

    # 模板本身未被修改。
    listed = await client.get(
        "/v1/templates", params={"workspace_id": workspace_id}, headers=auth(token)
    )
    template = listed.json()["templates"][0]
    assert template["definition"]["nodes"][0]["title"] == "设备维护"


async def test_instantiate_can_enable_a_default_closed_branch(client: AsyncClient) -> None:
    token, _user_id, workspace_id = await _setup(client)
    saved = await _save(client, token, workspace_id)
    response = await client.post(
        f"/v1/templates/{saved['template_id']}/instantiate",
        json={
            "workspace_id": workspace_id,
            "list_id": f"{workspace_id}-today",
            "command_id": "inst-with-active-branch",
            "overrides": {"activate_node_ids": ["n1"]},
        },
        headers=auth(token),
    )
    assert response.status_code == 201, response.text
    projection = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    child = next(task for task in projection.json()["tasks"] if task["title"] == "更换备件")
    assert child["branch_enabled"] is True
    assert child["effective_enabled"] is True


async def test_edit_template_stores_tags_and_requires_current_revision(client: AsyncClient) -> None:
    token, _user_id, workspace_id = await _setup(client)
    saved = await _save(client, token, workspace_id)
    projection = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    prize = next(tag["id"] for tag in projection.json()["tags"] if tag["kind"] == "tag")
    definition = _definition()
    definition["nodes"][0]["tag_ids"] = [prize]
    body = {
        "workspace_id": workspace_id,
        "template_id": saved["template_id"],
        "name": "维护配置",
        "definition": definition,
        "command_id": "edit-command",
        "expected_revision": 1,
    }
    updated = await client.post("/v1/templates", json=body, headers=auth(token))
    assert updated.status_code == 201, updated.text
    assert updated.json()["revision"] == 2
    outdated = await client.post(
        "/v1/templates",
        json={**body, "name": "过期编辑", "command_id": "other-edit"},
        headers=auth(token),
    )
    assert outdated.status_code == 409, outdated.text

    result = await client.post(
        f"/v1/templates/{saved['template_id']}/instantiate",
        json={
            "workspace_id": workspace_id,
            "list_id": f"{workspace_id}-work",
            "command_id": "build-updated-template",
        },
        headers=auth(token),
    )
    assert result.status_code == 201, result.text
    projection = await client.get(f"/v1/projections/{workspace_id}", headers=auth(token))
    task_id = result.json()["root_task_id"]
    task = next(task for task in projection.json()["tasks"] if task["id"] == task_id)
    assert task["tag_ids"] == [prize]


async def test_copy_template_clones_definition_without_plans(client: AsyncClient) -> None:
    """复制模板只复制模板本身：定义一致、名称带副本，且不复制引用它的重演计划。"""
    token, _user_id, workspace_id = await _setup(client)
    saved = await _save(client, token, workspace_id)
    template_id = saved["template_id"]

    plan = await client.post(
        "/v1/recurrence/plans",
        json={
            "workspace_id": workspace_id,
            "name": "引用原模板的计划",
            "source_kind": "template",
            "source_id": template_id,
            "list_id": f"{workspace_id}-today",
            "trigger": "manual",
            "command_id": "plan-uses-template",
        },
        headers=auth(token),
    )
    assert plan.status_code == 201, plan.text

    copied = await client.post(
        f"/v1/templates/{template_id}/copy",
        json={"workspace_id": workspace_id, "command_id": "copy-1"},
        headers=auth(token),
    )
    assert copied.status_code == 201, copied.text
    body = copied.json()
    new_id = body["template_id"]
    assert new_id != template_id and body["created"] is True

    listed = (
        await client.get(
            "/v1/templates", params={"workspace_id": workspace_id}, headers=auth(token)
        )
    ).json()["templates"]
    source = next(item for item in listed if item["id"] == template_id)
    clone = next(item for item in listed if item["id"] == new_id)
    assert clone["name"] == "设备维护模板（副本）"
    assert clone["definition"] == source["definition"]
    assert clone["revision"] == 1

    plans = (
        await client.get(
            "/v1/recurrence/plans", params={"workspace_id": workspace_id}, headers=auth(token)
        )
    ).json()["plans"]
    assert [item["plan"]["source_id"] for item in plans] == [template_id]

    again = await client.post(
        f"/v1/templates/{template_id}/copy",
        json={"workspace_id": workspace_id, "command_id": "copy-1"},
        headers=auth(token),
    )
    assert again.status_code == 201
    assert again.json()["template_id"] == new_id
    assert again.json()["created"] is False

    missing = await client.post(
        "/v1/templates/not-a-template/copy",
        json={"workspace_id": workspace_id, "command_id": "copy-2"},
        headers=auth(token),
    )
    assert missing.status_code == 404
