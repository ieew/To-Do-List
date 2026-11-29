"""投影读接口的 HTTP 适配层。"""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, Query

from app.api.deps import get_current_user, get_services
from app.features.projections import usecase
from app.features.projections.schemas import (
    DEFAULT_COMPLETED_LIMIT,
    MAX_COMPLETED_LIMIT,
    ProjectionResponse,
)
from app.services import Services

router = APIRouter(prefix="/projections", tags=["projections"])


@router.get("/{workspace_id}", response_model=ProjectionResponse)
async def get_projection(
    workspace_id: str,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
    completed_limit: int = Query(default=DEFAULT_COMPLETED_LIMIT, ge=1, le=MAX_COMPLETED_LIMIT),
    completed_offset: int = Query(default=0, ge=0),
) -> dict:
    return await usecase.get_projection(
        services,
        user_id,
        workspace_id,
        completed_limit=completed_limit,
        completed_offset=completed_offset,
    )
