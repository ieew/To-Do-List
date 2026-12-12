"""Ed25519 验签：RFC 8032 官方测试向量与拒绝路径。"""

from __future__ import annotations

from app.infra.ed25519 import verify

# RFC 8032 §7.1 TEST 1（空消息）
PUB1 = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
SIG1 = (
    "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e0652249015"
    "55fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
)

# RFC 8032 §7.1 TEST 2（单字节消息 0x72）
PUB2 = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
SIG2 = (
    "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da"
    "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"
)


def test_rfc8032_vector_one() -> None:
    assert verify(PUB1, b"", SIG1) is True


def test_rfc8032_vector_two() -> None:
    assert verify(PUB2, b"\x72", SIG2) is True


def test_rejects_tampered_message() -> None:
    assert verify(PUB2, b"\x73", SIG2) is False


def test_rejects_wrong_public_key() -> None:
    assert verify(PUB1, b"\x72", SIG2) is False


def test_rejects_malformed_inputs() -> None:
    assert verify("", b"", SIG1) is False
    assert verify(PUB1, b"", "") is False
    assert verify("zz", b"", SIG1) is False
    assert verify(PUB1, b"", "00" * 64) is False
    # S >= L 必须拒绝（可塑性签名）
    assert verify(PUB1, b"", SIG1[:126] + "ff" + SIG1[128:]) is False
