"""账号永久删除：预检、一次性令牌、原子删除与共享工作区边界。

这些用例盯的是「删错了就找不回来」的路径，所以不只断言 HTTP 状态，
也直接查库确认 op_log / 令牌表 / users 行的实际状态。
"""

from __future__ import annotations

from typing import Any

from httpx import AsyncClient

from .conftest import auth, register_user

PASSWORD = "password123"


async def _scalar(client: AsyncClient, sql: str, args: tuple[Any, ...]) -> int:
    services = client.app.state.services
    async with services.read.acquire() as conn:
        cursor = await conn.execute(sql, args)
        row = await cursor.fetchone()
        await cursor.close()
    return int(row[0]) if row and row[0] is not None else 0


async def _count_ops(client: AsyncClient, workspace_id: str) -> int:
    return await _scalar(
        client, "SELECT COUNT(*) FROM op_log WHERE workspace_id = ?", (workspace_id,)
    )


async def _prepare(client: AsyncClient, token: str) -> dict[str, Any]:
    response = await client.post(
        "/v1/account/delete/prepare", json={"password": PASSWORD}, headers=auth(token)
    )
    assert response.status_code == 200, response.text
    return response.json()


async def _invite(client: AsyncClient, token: str, workspace_id: str, account: str) -> None:
    response = await client.post(
        "/v1/workspace/invite",
        json={"workspace_id": workspace_id, "account": account, "role": "editor"},
        headers=auth(token),
    )
    assert response.status_code == 200, response.text


async def test_preflight_reports_what_would_be_deleted(client: AsyncClient) -> None:
    alice = await register_user(client, username="alice")
    # alice 是首个用户（唯一管理员），先册封一个管理员给她让位，
    # 否则 preflight 会因为 last_admin 直接报不可删——那不是本条要验的事。
    bob = await register_user(client, username="bob", email="bob@example.com")
    promoted = await client.patch(
        f"/v1/admin/users/{bob['user']['user_id']}",
        json={"is_admin": True},
        headers=auth(alice["tokens"]["access_token"]),
    )
    assert promoted.status_code == 200, promoted.text

    response = await client.get(
        "/v1/account/delete/preflight", headers=auth(alice["tokens"]["access_token"])
    )
    assert response.status_code == 200
    body = response.json()
    assert body["can_delete"] is True
    assert body["last_admin"] is False
    assert body["blocked"] == []
    assert body["owned_workspaces"] == 1
    # 注册时写入 4 个预设清单，此时一条任务都没有。
    assert body["counts"]["lists"] == 4
    assert body["counts"]["tasks"] == 0


async def test_owned_workspace_with_members_blocks_both_prepare_and_delete(
    client: AsyncClient,
) -> None:
    alice = await register_user(client, username="alice", email="alice@example.com")
    await register_user(client, username="bob", email="bob@example.com")
    token = alice["tokens"]["access_token"]
    workspace_id = alice["default_workspace_id"]
    await _invite(client, token, workspace_id, "bob@example.com")

    preflight = await client.get("/v1/account/delete/preflight", headers=auth(token))
    body = preflight.json()
    assert body["can_delete"] is False
    assert body["blocked"][0]["workspace_id"] == workspace_id
    assert body["blocked"][0]["member_count"] == 1

    blocked = await client.post(
        "/v1/account/delete/prepare", json={"password": PASSWORD}, headers=auth(token)
    )
    assert blocked.status_code == 409
    assert blocked.json()["error"]["code"] == "delete_blocked"
    # 账号还在：阻塞时一个字节都不该动。
    remaining = await _scalar(
        client, "SELECT COUNT(*) FROM users WHERE user_id = ?", (alice["user"]["user_id"],)
    )
    assert remaining == 1


async def test_prepare_rejects_wrong_password(client: AsyncClient) -> None:
    alice = await register_user(client, username="alice")
    response = await client.post(
        "/v1/account/delete/prepare",
        json={"password": "not-my-password"},
        headers=auth(alice["tokens"]["access_token"]),
    )
    assert response.status_code == 401
    assert response.json()["error"]["code"] == "invalid_credentials"


async def test_last_admin_cannot_delete_account(client: AsyncClient) -> None:
    """注册的第一个账号是唯一管理员，删掉它会让面板再无人可管。

    这不是 bug，是有意的保护：要删号得先册封另一个管理员。
    """
    alice = await register_user(client, username="alice")
    token = alice["tokens"]["access_token"]

    # 预检就要说清楚，别让人等完 8 秒、输完密码才被拒。
    preflight = await client.get("/v1/account/delete/preflight", headers=auth(token))
    body = preflight.json()
    assert body["can_delete"] is False
    assert body["last_admin"] is True

    response = await client.post(
        "/v1/account/delete/prepare",
        json={"password": PASSWORD},
        headers=auth(token),
    )
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "last_admin"


async def test_delete_solo_account_wipes_data_and_releases_username(
    client: AsyncClient,
) -> None:
    alice = await register_user(client, username="alice")
    # alice 是首个用户（唯一管理员），先把管理员位子分给 bob，否则会被 last_admin 拦住。
    bob = await register_user(client, username="bob", email="bob@example.com")
    promoted = await client.patch(
        f"/v1/admin/users/{bob['user']['user_id']}",
        json={"is_admin": True},
        headers=auth(alice["tokens"]["access_token"]),
    )
    assert promoted.status_code == 200, promoted.text
    token = alice["tokens"]["access_token"]
    user_id = alice["user"]["user_id"]
    workspace_id = alice["default_workspace_id"]
    ops_before = await _count_ops(client, workspace_id)
    assert ops_before > 0

    prepared = await _prepare(client, token)
    response = await client.post(
        "/v1/account/delete", json={"token": prepared["token"]}, headers=auth(token)
    )
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["owned_workspaces"] == 1
    assert body["deleted_ops"] == ops_before
    assert body["revoked_tokens"] >= 1

    # 独占工作区连 op 一起没了，不是标记删除。
    assert await _count_ops(client, workspace_id) == 0
    assert await _scalar(client, "SELECT COUNT(*) FROM users WHERE user_id = ?", (user_id,)) == 0
    # 令牌表随账号一起清理，不留可重放的钥匙。
    assert (
        await _scalar(
            client, "SELECT COUNT(*) FROM account_delete_tokens WHERE user_id = ?", (user_id,)
        )
        == 0
    )

    # 用户名与邮箱立即释放，可以重新注册同一个名字（且拿到新的 user_id）。
    again = await register_user(client, username="alice")
    assert again["user"]["user_id"] != user_id


async def test_leaving_shared_workspace_keeps_operations(client: AsyncClient) -> None:
    alice = await register_user(client, username="alice", email="alice@example.com")
    bob = await register_user(client, username="bob", email="bob@example.com")
    alice_token = alice["tokens"]["access_token"]
    workspace_id = alice["default_workspace_id"]
    await _invite(client, alice_token, workspace_id, "bob@example.com")
    before = await _count_ops(client, workspace_id)

    prepared = await _prepare(client, bob["tokens"]["access_token"])
    response = await client.post(
        "/v1/account/delete",
        json={"token": prepared["token"]},
        headers=auth(bob["tokens"]["access_token"]),
    )
    assert response.status_code == 200, response.text
    body = response.json()
    # bob 自己的默认工作区被删；alice 的工作区只是离开。
    assert body["owned_workspaces"] == 1
    assert body["left_workspaces"] == 1

    # 关键：他在这里写过的 op 一条都不能少，只多出一条「已移除」。
    assert await _count_ops(client, workspace_id) == before + 1
    members = await client.get(
        "/v1/workspace/members", params={"workspace_id": workspace_id}, headers=auth(alice_token)
    )
    rows = members.json()["members"]
    assert [row["user_id"] for row in rows] == [alice["user"]["user_id"]]
