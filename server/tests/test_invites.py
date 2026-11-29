"""邀请制注册：一次性、长期/短期、过期、撤销、空库管理员。"""

from __future__ import annotations

from httpx import AsyncClient

from .conftest import auth, now_ms, register_user, seed_invite


async def _register_raw(client: AsyncClient, username: str, invite_code: str | None = None):
    payload: dict = {"username": username, "password": "password123"}
    if invite_code is not None:
        payload["invite_code"] = invite_code
    return await client.post("/v1/auth/register", json=payload)


async def test_first_user_needs_no_invite_and_becomes_admin(client: AsyncClient) -> None:
    data = await register_user(client, username="alice")
    caps = await client.get("/v1/auth/capabilities", headers=auth(data["tokens"]["access_token"]))
    assert caps.status_code == 200
    assert caps.json()["is_admin"] is True
    assert caps.json()["username"] == "alice"


async def test_second_register_requires_invite(client: AsyncClient) -> None:
    await register_user(client, username="alice")
    response = await _register_raw(client, "bob")
    assert response.status_code == 400
    assert response.json()["error"]["code"] == "invite_required"


async def test_invalid_invite_code(client: AsyncClient) -> None:
    await register_user(client, username="alice")
    response = await _register_raw(client, "bob", "INV-XXXX-XXXX-XXXX-XXXX")
    assert response.status_code == 403
    assert response.json()["error"]["code"] == "invalid_invite_code"


async def test_long_invite_is_single_use(client: AsyncClient) -> None:
    await register_user(client, username="alice")
    code = await seed_invite(client, kind="long")
    ok = await _register_raw(client, "bob", code)
    assert ok.status_code == 201, ok.text
    again = await _register_raw(client, "carol", code)
    assert again.status_code == 409
    assert again.json()["error"]["code"] == "invite_already_used"


async def test_short_invite_expires(client: AsyncClient) -> None:
    await register_user(client, username="alice")
    code = await seed_invite(client, kind="short", expires_at=now_ms() - 1000)
    response = await _register_raw(client, "bob", code)
    assert response.status_code == 403
    assert response.json()["error"]["code"] == "invite_expired"


async def test_revoked_invite_rejected(client: AsyncClient) -> None:
    await register_user(client, username="alice")
    code = await seed_invite(client, kind="long", revoked=True)
    response = await _register_raw(client, "bob", code)
    assert response.status_code == 403
    assert response.json()["error"]["code"] == "invalid_invite_code"


async def test_invite_code_is_case_insensitive(client: AsyncClient) -> None:
    await register_user(client, username="alice")
    code = await seed_invite(client, kind="long")
    response = await _register_raw(client, "bob", code.lower())
    assert response.status_code == 201, response.text
