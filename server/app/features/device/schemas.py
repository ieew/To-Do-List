"""设备身份的请求模型。"""

from __future__ import annotations

from pydantic import BaseModel, ConfigDict, Field


class _StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid")


class DeviceKeyRequest(_StrictModel):
    device_id: str = Field(min_length=1, max_length=64)
    public_key: str = Field(min_length=64, max_length=64)


class DeviceChallengeRequest(_StrictModel):
    device_id: str = Field(min_length=1, max_length=64)


class DeviceProveRequest(_StrictModel):
    device_id: str = Field(min_length=1, max_length=64)
    nonce: str = Field(min_length=16, max_length=128)
    signature: str = Field(min_length=128, max_length=128)


__all__ = ["DeviceChallengeRequest", "DeviceKeyRequest", "DeviceProveRequest"]
