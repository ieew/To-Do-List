"""管理员接口：总览、用户列表、禁用/降权、邀请码管理。"""

from __future__ import annotations

from httpx import AsyncClient

from .conftest import auth, register_user


async def _admin(client: AsyncClient) -> tuple[str, str]:
    data = await register_user(client, username="alice")
    return data["tokens"]["access_token"], data["user"]["user_id"]


async def test_non_admin_forbidden(client: AsyncClient) -> None:
    await _admin(client)
    bob = await register_user(client, username="bob")
    response = await client.get("/v1/admin/overview", headers=auth(bob["tokens"]["access_token"]))
    assert response.status_code == 403
    assert response.json()["error"]["code"] == "forbidden"


async def test_overview_counts(client: AsyncClient) -> None:
    token, _uid = await _admin(client)
    await register_user(client, username="bob")
    response = await client.get("/v1/admin/overview", headers=auth(token))
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["users"]["total"] == 2
    assert body["users"]["admins"] == 1
    assert body["users"]["disabled"] == 0
    assert body["invites"]["total"] >= 1  # conftest 为 bob 自动补的长期码


async def test_create_and_list_invites(client: AsyncClient) -> None:
    token, _uid = await _admin(client)
    long_resp = await client.post(
        "/v1/admin/invites", json={"kind": "long"}, headers=auth(token)
    )
    assert long_resp.status_code == 201, long_resp.text
    long_invite = long_resp.json()
    assert long_invite["code"].startswith("INV-")
    assert long_invite["kind"] == "long"
    assert long_invite["expires_at"] is None
    assert long_invite["active"] is True

    short_resp = await client.post(
        "/v1/admin/invites", json={"kind": "short"}, headers=auth(token)
    )
    assert short_resp.status_code == 201
    short_invite = short_resp.json()
    assert short_invite["expires_at"] is not None

    listing = await client.get("/v1/admin/invites", headers=auth(token))
    assert listing.status_code == 200
    codes = {item["code"] for item in listing.json()["invites"]}
    assert long_invite["code"] in codes
    assert short_invite["code"] in codes


async def test_admin_created_invite_can_register(client: AsyncClient) -> None:
    token, _uid = await _admin(client)
    invite = (
        await client.post("/v1/admin/invites", json={"kind": "long"}, headers=auth(token))
    ).json()
    response = await client.post(
        "/v1/auth/register",
        json={"username": "bob", "password": "password123", "invite_code": invite["code"]},
    )
    assert response.status_code == 201, response.text


async def test_revoke_invite(client: AsyncClient) -> None:
    token, _uid = await _admin(client)
    invite = (
        await client.post("/v1/admin/invites", json={"kind": "long"}, headers=auth(token))
    ).json()
    deleted = await client.delete(f"/v1/admin/invites/{invite['code_id']}", headers=auth(token))
    assert deleted.status_code == 204
    response = await client.post(
        "/v1/auth/register",
        json={"username": "bob", "password": "password123", "invite_code": invite["code"]},
    )
    assert response.status_code == 403
    assert response.json()["error"]["code"] == "invalid_invite_code"


async def test_users_list_flags(client: AsyncClient) -> None:
    token, _uid = await _admin(client)
    bob = await register_user(client, username="bob")
    response = await client.get("/v1/admin/users", headers=auth(token))
    assert response.status_code == 200
    users = {item["username"]: item for item in response.json()["users"]}
    assert users["alice"]["is_admin"] is True
    assert users["bob"]["is_admin"] is False
    assert users["bob"]["workspace_count"] == 1
    assert response.json()["total"] == 2

    patched = await client.patch(
        f"/v1/admin/users/{bob['user']['user_id']}",
        json={"disabled": True},
        headers=auth(token),
    )
    assert patched.status_code == 200
    assert patched.json()["disabled"] is True

    filtered = await client.get("/v1/admin/users?q=bob", headers=auth(token))
    assert [item["username"] for item in filtered.json()["users"]] == ["bob"]


async def test_disabled_user_cannot_login_or_use_token(client: AsyncClient) -> None:
    token, _uid = await _admin(client)
    bob = await register_user(client, username="bob")
    bob_token = bob["tokens"]["access_token"]
    await client.patch(
        f"/v1/admin/users/{bob['user']['user_id']}",
        json={"disabled": True},
        headers=auth(token),
    )
    me = await client.get("/v1/auth/me", headers=auth(bob_token))
    assert me.status_code == 403
    assert me.json()["error"]["code"] == "account_disabled"
    login = await client.post(
        "/v1/auth/login", json={"username": "bob", "password": "password123"}
    )
    assert login.status_code == 403
    assert login.json()["error"]["code"] == "account_disabled"


async def test_cannot_disable_self(client: AsyncClient) -> None:
    token, uid = await _admin(client)
    response = await client.patch(
        f"/v1/admin/users/{uid}", json={"disabled": True}, headers=auth(token)
    )
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "cannot_disable_self"


async def test_cannot_remove_last_admin(client: AsyncClient) -> None:
    token, uid = await _admin(client)
    response = await client.patch(
        f"/v1/admin/users/{uid}", json={"is_admin": False}, headers=auth(token)
    )
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "last_admin"


async def test_demote_when_another_admin_exists(client: AsyncClient) -> None:
    token, uid = await _admin(client)
    bob = await register_user(client, username="bob")
    promoted = await client.patch(
        f"/v1/admin/users/{bob['user']['user_id']}",
        json={"is_admin": True},
        headers=auth(token),
    )
    assert promoted.status_code == 200
    assert promoted.json()["is_admin"] is True
    demoted = await client.patch(
        f"/v1/admin/users/{bob['user']['user_id']}",
        json={"is_admin": False},
        headers=auth(token),
    )
    assert demoted.status_code == 200
    assert demoted.json()["is_admin"] is False
