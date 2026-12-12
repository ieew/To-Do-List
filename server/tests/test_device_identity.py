"""设备身份：公钥登记、挑战与持有证明。"""

from __future__ import annotations

from httpx import AsyncClient

from app.infra.ed25519 import public_key_from_seed, sign, verify
from app.infra.security import decode_device_proof

from .conftest import auth, register_user

SEED = "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb"


def test_sign_and_verify_roundtrip() -> None:
    public_key = public_key_from_seed(SEED)
    signature = sign(SEED, b"hello")
    assert verify(public_key, b"hello", signature) is True
    assert verify(public_key, b"hell0", signature) is False


async def _setup_device(client: AsyncClient) -> tuple[str, str, str, str]:
    data = await register_user(client)
    token = data["tokens"]["access_token"]
    device = await client.post(
        "/v1/dsh/devices/register",
        json={"name": "windows", "platform": "windows"},
        headers=auth(token),
    )
    assert device.status_code == 201, device.text
    device_id = device.json()["device_id"]
    return token, data["user"]["user_id"], device_id, public_key_from_seed(SEED)


async def test_prove_with_ed25519_signature(client: AsyncClient) -> None:
    token, user_id, device_id, public_key = await _setup_device(client)

    registered = await client.post(
        "/v1/devices/key",
        json={"device_id": device_id, "public_key": public_key},
        headers=auth(token),
    )
    assert registered.status_code == 200, registered.text

    challenge = await client.post(
        "/v1/devices/challenge", json={"device_id": device_id}, headers=auth(token)
    )
    assert challenge.status_code == 200, challenge.text
    nonce = challenge.json()["nonce"]

    signature = sign(SEED, f"{device_id}:{nonce}".encode())
    proved = await client.post(
        "/v1/devices/prove",
        json={"device_id": device_id, "nonce": nonce, "signature": signature},
        headers=auth(token),
    )
    assert proved.status_code == 200, proved.text
    body = proved.json()
    assert body["device_id"] == device_id

    services = client.app.state.services
    subject, proved_device = decode_device_proof(services.settings.jwt_secret, body["proof_token"])
    assert subject == user_id
    assert proved_device == device_id

    # 一次性挑战：重复提交被拒。
    replay = await client.post(
        "/v1/devices/prove",
        json={"device_id": device_id, "nonce": nonce, "signature": signature},
        headers=auth(token),
    )
    assert replay.status_code == 409
    assert replay.json()["error"]["code"] == "challenge_used"


async def test_bad_signature_is_rejected(client: AsyncClient) -> None:
    token, _user_id, device_id, public_key = await _setup_device(client)
    await client.post(
        "/v1/devices/key",
        json={"device_id": device_id, "public_key": public_key},
        headers=auth(token),
    )
    challenge = await client.post(
        "/v1/devices/challenge", json={"device_id": device_id}, headers=auth(token)
    )
    nonce = challenge.json()["nonce"]
    forged = sign(SEED, b"other-device:" + nonce.encode())

    response = await client.post(
        "/v1/devices/prove",
        json={"device_id": device_id, "nonce": nonce, "signature": forged},
        headers=auth(token),
    )
    assert response.status_code == 401
    assert response.json()["error"]["code"] == "invalid_signature"


async def test_challenge_requires_registered_key(client: AsyncClient) -> None:
    token, _user_id, device_id, _public_key = await _setup_device(client)
    response = await client.post(
        "/v1/devices/challenge", json={"device_id": device_id}, headers=auth(token)
    )
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "device_key_missing"


async def test_other_user_device_is_forbidden(client: AsyncClient) -> None:
    _token, _user_id, device_id, public_key = await _setup_device(client)
    other = await register_user(client, username="bob")
    other_token = other["tokens"]["access_token"]

    response = await client.post(
        "/v1/devices/key",
        json={"device_id": device_id, "public_key": public_key},
        headers=auth(other_token),
    )
    assert response.status_code == 403
