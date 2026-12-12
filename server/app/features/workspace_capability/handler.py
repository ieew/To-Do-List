"""工作区能力的 HTTP 适配层。"""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends

from app.api.deps import get_current_user, get_services
from app.features.workspace_capability import usecase
from app.features.workspace_capability.schemas import FeatureToggleRequest
from app.services import Services

router = APIRouter(prefix="/workspace", tags=["workspace"])


@router.get("/capabilities")
async def capabilities(
    workspace_id: str,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.capabilities(services, user_id, workspace_id=workspace_id)


@router.patch("/capabilities")
async def set_feature(
    payload: FeatureToggleRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.set_feature(
        services,
        user_id,
        workspace_id=payload.workspace_id,
        feature_key=payload.feature_key,
        enabled=payload.enabled,
        strict=payload.strict,
    )
