"""MQTT over WebSocket 桥：同源校验、票据鉴权、sync 推送、连接计数。"""

from __future__ import annotations

import functools
import time
from pathlib import Path

import pytest
from starlette.testclient import TestClient, WebSocketDenialResponse
from starlette.websockets import WebSocketDisconnect

from app.config import ServerSettings
from app.features.dsh.broker import topic_in
from app.main import create_app


def _settings(tmp_path: Path) -> ServerSettings:
    return ServerSettings(
        db_path=tmp_path / "server.sqlite3",
        jwt_secret="test-secret-" + "x" * 40,
        admin_token="admin-token",
        backup_dir=tmp_path / "backups",
        snapshot_every_ops=0,
        auth_rate_limit=0,
        log_level="warning",
        dsh_mqtt_enabled=True,
        dsh_mqtt_bind="127.0.0.1",
        dsh_mqtt_port=0,
        dsh_reminders_enabled=False,
    )


def _mqtt_str(value: str) -> bytes:
    raw = value.encode()
    return len(raw).to_bytes(2, "big") + raw


def _remaining_length(length: int) -> bytes:
    out = bytearray()
    while True:
        byte = length % 128
        length //= 128
        if length:
            byte |= 0x80
        out.append(byte)
        if not length:
            return bytes(out)


def _packet(header: int, body: bytes) -> bytes:
    return bytes([header]) + _remaining_length(len(body)) + body


def _connect_packet(device_id: str, ticket: str, client_id: str = "web-test") -> bytes:
    var = _mqtt_str("MQTT") + bytes([4, 0xC2]) + (60).to_bytes(2, "big")
    payload = _mqtt_str(client_id) + _mqtt_str(device_id) + _mqtt_str(ticket)
    return _packet(0x10, var + payload)


def _subscribe_packet(topic: str, packet_id: int = 1) -> bytes:
    return _packet(0x82, packet_id.to_bytes(2, "big") + _mqtt_str(topic) + bytes([0]))


@pytest.mark.parametrize("path", ["/mqtt", "/panel/mqtt"])
def test_foreign_origin_rejected(tmp_path: Path, path: str) -> None:
    app = create_app(_settings(tmp_path))
    with TestClient(app) as tc:
        with pytest.raises((WebSocketDisconnect, WebSocketDenialResponse)):
            with tc.websocket_connect(
                path, headers={"origin": "http://evil.example"}
            ) as websocket:
                websocket.receive_bytes()


@pytest.mark.parametrize("path", ["/mqtt", "/panel/mqtt"])
def test_invalid_ticket_rejected_with_connack(tmp_path: Path, path: str) -> None:
    app = create_app(_settings(tmp_path))
    with TestClient(app) as tc:
        with tc.websocket_connect(
            path, headers={"origin": "http://testserver"}
        ) as websocket:
            websocket.send_bytes(_connect_packet("unknown-device", "bogus-ticket"))
            assert websocket.receive_bytes() == b"\x20\x02\x00\x05"


@pytest.mark.parametrize("path", ["/mqtt", "/panel/mqtt"])
def test_sync_signal_delivered(tmp_path: Path, path: str) -> None:
    app = create_app(_settings(tmp_path))
    with TestClient(app) as tc:
        register = tc.post(
            "/v1/auth/register", json={"username": "alice", "password": "password123"}
        )
        assert register.status_code == 201, register.text
        token = register.json()["tokens"]["access_token"]
        user_id = register.json()["user"]["user_id"]

        device = tc.post(
            "/v1/dsh/devices/register",
            json={"name": "Web 面板", "platform": "web"},
            headers={"Authorization": f"Bearer {token}"},
        )
        assert device.status_code == 201, device.text
        device_id = device.json()["device_id"]

        with tc.websocket_connect(
            path,
            headers={"origin": "http://testserver"},
            subprotocols=["mqtt"],
        ) as websocket:
            websocket.send_bytes(_connect_packet(device_id, device.json()["ticket"]))
            assert websocket.receive_bytes() == b"\x20\x02\x00\x00"

            websocket.send_bytes(_subscribe_packet(topic_in(user_id, device_id)))
            suback = websocket.receive_bytes()
            assert suback[0] == 0x90
            assert suback[2:4] == b"\x00\x01"

            runtime = app.state.services.dsh
            tc.portal.call(
                functools.partial(
                    runtime.publish_sync, user_id=user_id, workspaces=[], seq=1
                )
            )
            # publish_loop 有 150ms 合并窗口，等窗口过去再读推送。
            deadline = time.monotonic() + 3
            payload = b""
            while time.monotonic() < deadline:
                payload = websocket.receive_bytes()
                if b'"t":"sync"' in payload:
                    break
            assert b'"t":"sync"' in payload

        time.sleep(0.2)
        assert runtime.ws_connections == 0
