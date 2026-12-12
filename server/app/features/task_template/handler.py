"""任务模板的 HTTP 适配层。"""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, status

from app.api.deps import get_current_user, get_services
from app.features.task_template import usecase
from app.features.task_template.schemas import (
    TemplateCopyRequest,
    TemplateInstantiateRequest,
    TemplateSaveRequest,
)
from app.services import Services

router = APIRouter(prefix="/templates", tags=["templates"])


@router.get("")
async def list_templates(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
    workspace_id: str,
) -> dict:
    return await usecase.list_templates(services, user_id, workspace_id=workspace_id)


@router.post("", status_code=status.HTTP_201_CREATED)
async def save_template(
    payload: TemplateSaveRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.save_definition(
        services,
        user_id,
        workspace_id=payload.workspace_id,
        template_id=payload.template_id,
        name=payload.name,
        definition=payload.definition,
        command_id=payload.command_id,
        expected_revision=payload.expected_revision,
    )


@router.post("/{template_id}/copy", status_code=status.HTTP_201_CREATED)
async def copy_template(
    template_id: str,
    payload: TemplateCopyRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.copy_template(
        services,
        user_id,
        workspace_id=payload.workspace_id,
        template_id=template_id,
        name=payload.name,
        command_id=payload.command_id,
    )


@router.post("/{template_id}/instantiate", status_code=status.HTTP_201_CREATED)
async def instantiate_template(
    template_id: str,
    payload: TemplateInstantiateRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.instantiate(
        services,
        user_id,
        workspace_id=payload.workspace_id,
        template_id=template_id,
        command_id=payload.command_id,
        list_id=payload.list_id,
        reference_ms=payload.reference_ms,
        activate=payload.activate,
        overrides=(payload.overrides.model_dump(exclude_none=True) if payload.overrides else None),
    )
