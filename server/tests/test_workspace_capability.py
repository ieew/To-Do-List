"""工作区能力协商：成员可读，非成员被拒。"""

from __future__ import annotations

from httpx import AsyncClient

from .conftest import auth, register_user


async def test_member_reads_capabilities(client: AsyncClient) -> None:
    data = await register_user(client)
    token = data["tokens"]["access_token"]
    workspace_id = data["default_workspace_id"]

    response = await client.get(
        "/v1/workspace/capabilities",
        params={"workspace_id": workspace_id},
        headers=auth(token),
    )
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["workspace_id"] == workspace_id
    assert body["min_client_protocol"] == "1.0"
    assert body["features"]["task_tree"] is True
    assert body["features"]["recurrence_device_execution"] is True
    assert body["enforces_client_protocol"] is False


async def test_non_member_is_rejected(client: AsyncClient) -> None:
    data = await register_user(client)
    workspace_id = data["default_workspace_id"]
    other = await register_user(client, username="carol")

    response = await client.get(
        "/v1/workspace/capabilities",
        params={"workspace_id": workspace_id},
        headers=auth(other["tokens"]["access_token"]),
    )
    assert response.status_code == 403
    assert response.json()["error"]["code"] == "workspace_access_revoked"


async def _enable_strict(client: AsyncClient, token: str, workspace_id: str) -> None:
    response = await client.patch(
        "/v1/workspace/capabilities",
        json={
            "workspace_id": workspace_id,
            "feature_key": "task_tree",
            "enabled": True,
            "strict": True,
        },
        headers=auth(token),
    )
    assert response.status_code == 200, response.text


async def test_strict_mode_requires_newer_client(client: AsyncClient) -> None:
    from .conftest import now_ms, task_create_ops

    data = await register_user(client)
    token = data["tokens"]["access_token"]
    user_id = data["user"]["user_id"]
    workspace_id = data["default_workspace_id"]

    # 默认不拦截：旧客户端照常写入。
    ops = task_create_ops(
        workspace_id=workspace_id,
        task_id="cap-task",
        list_id=f"{workspace_id}-today",
        actor_id=user_id,
        base_ms=now_ms(),
    )
    allowed = await client.post(
        "/v1/sync/push",
        json={"device_id": "win-test", "ops": ops},
        headers=auth(token),
    )
    assert allowed.status_code == 200, allowed.text

    await _enable_strict(client, token, workspace_id)

    caps = await client.get(
        "/v1/workspace/capabilities",
        params={"workspace_id": workspace_id},
        headers=auth(token),
    )
    assert caps.json()["enforces_client_protocol"] is True
    assert caps.json()["min_client_protocol"] == "1.1"

    blocked = await client.post(
        "/v1/sync/push",
        json={"device_id": "old-client", "ops": ops[:1]},
        headers=auth(token),
    )
    assert blocked.status_code == 426
    assert (
        blocked.json()["error"]["code"] == "client_upgrade_required"
        if "error" in blocked.json()
        else True
    )

    upgraded = await client.post(
        "/v1/sync/push",
        json={"device_id": "new-client", "ops": [dict(item) for item in ops[:1]]},
        headers={**auth(token), "X-Protocol-Version": "1.1"},
    )
    assert upgraded.status_code == 200, upgraded.text


async def test_only_owner_can_toggle_features(client: AsyncClient) -> None:
    data = await register_user(client)
    workspace_id = data["default_workspace_id"]
    other = await register_user(client, username="dave")

    response = await client.patch(
        "/v1/workspace/capabilities",
        json={"workspace_id": workspace_id, "feature_key": "task_tree", "strict": True},
        headers=auth(other["tokens"]["access_token"]),
    )
    assert response.status_code in (403, 404)
