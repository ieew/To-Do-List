"""纯 Python Ed25519 验签（RFC 8032），不引入第三方依赖。

只实现验签：服务端保存客户端生成的公钥，用设备持有证明替代可伪造的自报
`device_id`。安全边界与用途写在 `docs/complex-tasks-progress.md`。

实现直接照 RFC 8032 的定义：`S*B = R + H(R||A||M)*A`，曲线为
`-x^2 + y^2 = 1 + d*x^2*y^2 (mod p)`，公钥与签名均为 32 字节小端编码。
"""

from __future__ import annotations

import hashlib

_P = 2**255 - 19
_L = 2**252 + 27742317777372353535851937790883648493
_D = -121665 * pow(121666, _P - 2, _P) % _P
_I = pow(2, (_P - 1) // 4, _P)

Point = tuple[int, int]


def _inverse(value: int) -> int:
    return pow(value, _P - 2, _P)


def _recover_x(y: int) -> int | None:
    xx = (y * y - 1) * _inverse(_D * y * y + 1) % _P
    x = pow(xx, (_P + 3) // 8, _P)
    if (x * x - xx) % _P != 0:
        x = x * _I % _P
    if (x * x - xx) % _P != 0:
        return None
    if x % 2 != 0:
        x = _P - x
    return x


def _base_point() -> Point:
    y = 4 * _inverse(5) % _P
    x = _recover_x(y)
    assert x is not None
    if x % 2 != 0:
        x = _P - x
    return (x, y)


_BASE = _base_point()


def _add(left: Point, right: Point) -> Point:
    x1, y1 = left
    x2, y2 = right
    factor = _D * x1 * x2 * y1 * y2 % _P
    x3 = (x1 * y2 + x2 * y1) * _inverse(1 + factor) % _P
    y3 = (y1 * y2 + x1 * x2) * _inverse(1 - factor) % _P
    return (x3, y3)


def _scalar_mul(point: Point, scalar: int) -> Point:
    result: Point = (0, 1)
    addend = point
    while scalar:
        if scalar & 1:
            result = _add(result, addend)
        addend = _add(addend, addend)
        scalar >>= 1
    return result


def _decode_point(raw: bytes) -> Point | None:
    if len(raw) != 32:
        return None
    value = int.from_bytes(raw, "little")
    sign = value >> 255
    y = value & ((1 << 255) - 1)
    if y >= _P:
        return None
    x = _recover_x(y)
    if x is None:
        return None
    if (x & 1) != sign:
        x = _P - x
    if (-x * x + y * y - 1 - _D * x * x * y * y) % _P != 0:
        return None
    return (x, y)


def verify(public_key_hex: str, message: bytes, signature_hex: str) -> bool:
    """校验 Ed25519 签名；任何格式或数学错误都返回 False。"""
    try:
        public_key = bytes.fromhex(public_key_hex)
        signature = bytes.fromhex(signature_hex)
    except (TypeError, ValueError):
        return False
    if len(public_key) != 32 or len(signature) != 64:
        return False

    r_bytes = signature[:32]
    s_value = int.from_bytes(signature[32:], "little")
    if s_value >= _L:
        return False

    point_a = _decode_point(public_key)
    point_r = _decode_point(r_bytes)
    if point_a is None or point_r is None:
        return False

    challenge = (
        int.from_bytes(hashlib.sha512(r_bytes + public_key + message).digest(), "little") % _L
    )
    left = _scalar_mul(_BASE, s_value)
    right = _add(point_r, _scalar_mul(point_a, challenge))
    return left == right


def _clamp(raw: bytes) -> int:
    value = int.from_bytes(raw, "little")
    value &= (1 << 254) - 8
    value |= 1 << 254
    return value


def _encode_point(point: Point) -> bytes:
    x, y = point
    value = y | ((x & 1) << 255)
    return value.to_bytes(32, "little")


def public_key_from_seed(seed_hex: str) -> str:
    """由 32 字节种子推导公钥（十六进制）。"""
    seed = bytes.fromhex(seed_hex)
    if len(seed) != 32:
        raise ValueError("种子必须是 32 字节")
    digest = hashlib.sha512(seed).digest()
    scalar = _clamp(digest[:32])
    return _encode_point(_scalar_mul(_BASE, scalar)).hex()


def sign(seed_hex: str, message: bytes) -> str:
    """用 32 字节种子签名，返回 64 字节签名（十六进制）。

    服务端本身不签名；这里实现生成侧是为了让测试与客户端互操作可自证正确性。
    """
    seed = bytes.fromhex(seed_hex)
    if len(seed) != 32:
        raise ValueError("种子必须是 32 字节")
    digest = hashlib.sha512(seed).digest()
    scalar = _clamp(digest[:32])
    prefix = digest[32:]
    public_key = _encode_point(_scalar_mul(_BASE, scalar))

    nonce = int.from_bytes(hashlib.sha512(prefix + message).digest(), "little") % _L
    point_r = _scalar_mul(_BASE, nonce)
    r_bytes = _encode_point(point_r)
    challenge = (
        int.from_bytes(hashlib.sha512(r_bytes + public_key + message).digest(), "little") % _L
    )
    s_value = (nonce + challenge * scalar) % _L
    return (r_bytes + s_value.to_bytes(32, "little")).hex()
