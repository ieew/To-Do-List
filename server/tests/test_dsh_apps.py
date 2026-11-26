"""应用长期推送凭证（§13 Q4）：持 token 即可推送，撤销即失效。"""

from __future__ import annotations

from httpx import AsyncClient

from .conftest import auth, register_user


async def create_app(client: AsyncClient, token: str, name: str = "nas-脚本") -> dict:
    response = await client.post(
        "/v1/dsh/apps", json={"name": name}, headers=auth(token)
    )
    assert response.status_code == 201, response.text
    return response.json()


async def push_with_app(client: AsyncClient, app_token: str, body: dict):
    return await client.post(
        "/v1/dsh/push",
        json=body,
        headers={"Authorization": f"Bearer {app_token}"},
    )


async def test_app_token_can_push(client: AsyncClient) -> None:
    user = await register_user(client, username="apppush")
    app = await create_app(client, user["tokens"]["access_token"])
    assert app["token"].startswith("dshapp_")

    response = await push_with_app(
        client,
        app["token"],
        {"kind": "notify", "level": 4, "payload": {"title": "来自应用", "body": "hello"}},
    )
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["stored"] is True
    assert body["seq"] > 0


async def test_app_token_respects_target_device(client: AsyncClient) -> None:
    user = await register_user(client, username="appdevice")
    token = user["tokens"]["access_token"]
    app = await create_app(client, token)
    # 指定 device_id 时服务端会校验设备归属，所以先注册一台
    registered = await client.post(
        "/v1/dsh/devices/register",
        json={"name": "电视", "platform": "android", "device_id": "dsh-app-abc"},
        headers=auth(token),
    )
    assert registered.status_code in (200, 201), registered.text

    response = await push_with_app(
        client,
        app["token"],
        {"kind": "notify", "payload": {"title": "只给这台"}, "device_id": "dsh-app-abc"},
    )
    assert response.status_code == 200, response.text
    assert response.json()["device_id"] == "dsh-app-abc"

    # 不指定 device_id 是广播：device_id 为空表示所有在线设备
    broadcast = await push_with_app(
        client, app["token"], {"kind": "notify", "payload": {"title": "所有人"}}
    )
    assert broadcast.status_code == 200
    assert broadcast.json()["device_id"] is None


async def test_revoked_app_cannot_push(client: AsyncClient) -> None:
    user = await register_user(client, username="apprevoke")
    token = user["tokens"]["access_token"]
    app = await create_app(client, token)

    listed = await client.get("/v1/dsh/apps", headers=auth(token))
    assert listed.status_code == 200
    apps = listed.json()["apps"]
    assert len(apps) == 1
    # 列表里绝不出现明文 token
    assert "token" not in apps[0]

    deleted = await client.delete(f"/v1/dsh/apps/{app['app_id']}", headers=auth(token))
    assert deleted.status_code == 200, deleted.text

    rejected = await push_with_app(
        client, app["token"], {"kind": "notify", "payload": {"title": "应该被拒"}}
    )
    assert rejected.status_code == 401
