"""设备身份的 HTTP 适配层。"""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends

from app.api.deps import get_current_user, get_services
from app.features.device import usecase
from app.features.device.schemas import (
    DeviceChallengeRequest,
    DeviceKeyRequest,
    DeviceProveRequest,
)
from app.services import Services

router = APIRouter(prefix="/devices", tags=["devices"])


@router.post("/key")
async def register_key(
    payload: DeviceKeyRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.register_key(
        services, user_id, device_id=payload.device_id, public_key=payload.public_key
    )


@router.post("/challenge")
async def issue_challenge(
    payload: DeviceChallengeRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.issue_challenge(services, user_id, device_id=payload.device_id)


@router.post("/prove")
async def prove(
    payload: DeviceProveRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.prove(
        services,
        user_id,
        device_id=payload.device_id,
        nonce=payload.nonce,
        signature=payload.signature,
    )
