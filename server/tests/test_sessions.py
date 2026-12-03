"""登录会话管理：按设备聚合、吊销单个会话。"""

from __future__ import annotations

from httpx import AsyncClient

from .conftest import auth, register_user


async def _login(
    client: AsyncClient,
    device_id: str,
    *,
    device_name: str | None = None,
    platform: str | None = None,
) -> dict:
    body: dict = {"username": "alice", "password": "password123", "device_id": device_id}
    if device_name is not None:
        body["device_name"] = device_name
    if platform is not None:
        body["platform"] = platform
    response = await client.post("/v1/auth/login", json=body)
    assert response.status_code == 200, response.text
    return response.json()


async def test_sessions_carry_reported_device_name(client: AsyncClient) -> None:
    data = await register_user(client, username="alice")
    token = data["tokens"]["access_token"]
    await _login(client, "win-abc", device_name="DESKTOP-TEST", platform="windows")

    sessions = (await client.get("/v1/auth/sessions", headers=auth(token))).json()["sessions"]
    row = next(item for item in sessions if item["device_id"] == "win-abc")
    assert row["device_name"] == "DESKTOP-TEST"
    assert row["platform"] == "windows"


async def test_session_falls_back_to_push_device_name(client: AsyncClient, app) -> None:
    """旧会话没上报设备名时，用同 id 的推送设备名，和「推送设备」列表展示一致。"""
    data = await register_user(client, username="alice")
    token = data["tokens"]["access_token"]
    register = await client.post(
        "/v1/dsh/devices/register",
        json={"name": "Web 面板", "platform": "web", "device_id": "web-shared"},
        headers=auth(token),
    )
    assert register.status_code == 201, register.text
    await _login(client, "web-shared")

    sessions = (await client.get("/v1/auth/sessions", headers=auth(token))).json()["sessions"]
    row = next(item for item in sessions if item["device_id"] == "web-shared")
    assert row["device_name"] == "Web 面板"
    assert row["platform"] == "web"


async def test_sessions_are_grouped_by_device(client: AsyncClient) -> None:
    data = await register_user(client, username="alice")
    token = data["tokens"]["access_token"]
    await _login(client, "dev-a")
    await _login(client, "dev-b")

    response = await client.get("/v1/auth/sessions", headers=auth(token))
    assert response.status_code == 200, response.text
    sessions = response.json()["sessions"]
    devices = {item["device_id"] for item in sessions}
    assert {"dev-a", "dev-b"} <= devices
    assert all(item["active"] for item in sessions)


async def test_revoke_session_invalidates_refresh(client: AsyncClient) -> None:
    data = await register_user(client, username="alice")
    token = data["tokens"]["access_token"]
    login = await _login(client, "dev-a")

    sessions = (await client.get("/v1/auth/sessions", headers=auth(token))).json()["sessions"]
    target = next(item for item in sessions if item["device_id"] == "dev-a")

    deleted = await client.delete(f"/v1/auth/sessions/{target['family_id']}", headers=auth(token))
    assert deleted.status_code == 204

    refreshed = await client.post(
        "/v1/auth/refresh", json={"refresh_token": login["tokens"]["refresh_token"]}
    )
    assert refreshed.status_code == 401
    assert refreshed.json()["error"]["code"] == "invalid_refresh_token"

    after = (await client.get("/v1/auth/sessions", headers=auth(token))).json()["sessions"]
    match = next(item for item in after if item["family_id"] == target["family_id"])
    assert match["active"] is False


async def test_revoke_unknown_session(client: AsyncClient) -> None:
    data = await register_user(client, username="alice")
    response = await client.delete(
        "/v1/auth/sessions/rtf-does-not-exist", headers=auth(data["tokens"]["access_token"])
    )
    assert response.status_code == 404
    assert response.json()["error"]["code"] == "session_not_found"
