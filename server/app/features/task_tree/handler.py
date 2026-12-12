"""任务树命令的 HTTP 适配层。"""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends

from app.api.deps import get_current_user, get_services
from app.features.task_tree import usecase
from app.features.task_tree.schemas import DeleteBranchRequest, PromoteStepRequest
from app.services import Services

router = APIRouter(prefix="/tasks", tags=["tasks"])


@router.post("/{task_id}/promote-step")
async def promote_step(
    task_id: str,
    payload: PromoteStepRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.promote_step(
        services,
        user_id,
        workspace_id=payload.workspace_id,
        task_id=task_id,
        step_id=payload.step_id,
        command_id=payload.command_id,
    )


@router.post("/{task_id}/delete-branch")
async def delete_branch(
    task_id: str,
    payload: DeleteBranchRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.delete_branch(
        services,
        user_id,
        workspace_id=payload.workspace_id,
        task_id=task_id,
        mode=payload.mode,
        command_id=payload.command_id,
        expected_child_ids=payload.expected_child_ids,
    )
