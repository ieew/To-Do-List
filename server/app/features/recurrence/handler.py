"""重演计划的 HTTP 适配层。"""

from __future__ import annotations

from typing import Annotated

from fastapi import APIRouter, Depends, Header, status

from app.api.deps import get_current_user, get_services
from app.features.recurrence import usecase
from app.features.recurrence.schemas import (
    DeviceRunRequest,
    PlanCreateRequest,
    PlanExecutorRequest,
    PlanQuotaRequest,
    PlanRunRequest,
    PlanStatusRequest,
    PlanUpdateRequest,
    SchedulePreviewRequest,
)
from app.services import Services

router = APIRouter(prefix="/recurrence", tags=["recurrence"])


@router.post("/schedule-preview")
async def schedule_preview(
    payload: SchedulePreviewRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.preview_schedule(services, user_id, **payload.model_dump())


@router.get("/plans")
async def list_plans(
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
    workspace_id: str,
) -> dict:
    return await usecase.list_plans(services, user_id, workspace_id=workspace_id)


@router.post("/plans", status_code=status.HTTP_201_CREATED)
async def create_plan(
    payload: PlanCreateRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.create_plan(
        services,
        user_id,
        workspace_id=payload.workspace_id,
        name=payload.name,
        source_kind=payload.source_kind,
        source_id=payload.source_id,
        list_id=payload.list_id,
        mount_task_id=payload.mount_task_id,
        trigger=payload.trigger,
        cron=payload.cron,
        timezone=payload.timezone,
        count_limit=payload.count_limit,
        until_at=payload.until_at,
        skip_if_running=payload.skip_if_running,
        definition=payload.definition,
        executor_kind=payload.executor_kind,
        executor_id=payload.executor_id,
        command_id=payload.command_id,
    )


@router.patch("/plans/{plan_id}")
async def update_plan(
    plan_id: str,
    payload: PlanUpdateRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    changes = payload.model_dump(exclude={"workspace_id", "expected_revision"})
    return await usecase.update_plan(
        services,
        user_id,
        workspace_id=payload.workspace_id,
        plan_id=plan_id,
        expected_revision=payload.expected_revision,
        **changes,
    )


@router.get("/plans/{plan_id}/runs")
async def list_runs(
    plan_id: str,
    workspace_id: str,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
    limit: int = 50,
) -> dict:
    return await usecase.list_runs(
        services, user_id, workspace_id=workspace_id, plan_id=plan_id, limit=limit
    )


@router.post("/plans/{plan_id}/executor")
async def set_executor(
    plan_id: str,
    payload: PlanExecutorRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.set_executor(
        services,
        user_id,
        workspace_id=payload.workspace_id,
        plan_id=plan_id,
        action=payload.action,
        executor_kind=payload.executor_kind,
        executor_id=payload.executor_id,
    )


@router.post("/plans/{plan_id}/runs", status_code=status.HTTP_201_CREATED)
async def submit_device_run(
    plan_id: str,
    payload: DeviceRunRequest,
    x_device_proof: Annotated[str, Header(alias="X-Device-Proof")],
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.submit_device_run(
        services,
        user_id,
        proof_token=x_device_proof,
        workspace_id=payload.workspace_id,
        plan_id=plan_id,
        trigger_kind=payload.trigger_kind,
        trigger_key=payload.trigger_key,
        candidates=payload.candidates,
        candidate_revision=payload.candidate_revision,
        id_map=payload.id_map,
    )


@router.get("/requests")
async def list_workspace_requests(
    workspace_id: str,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
    include_handled: bool = False,
) -> dict:
    """整个工作区的手动请求（按计划分组），客户端用它替代逐计划查询。"""
    return await usecase.list_workspace_requests(
        services,
        user_id,
        workspace_id=workspace_id,
        include_handled=include_handled,
    )


@router.get("/plans/{plan_id}/requests")
async def list_requests(
    plan_id: str,
    workspace_id: str,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
    include_handled: bool = False,
) -> dict:
    return await usecase.list_requests(
        services,
        user_id,
        workspace_id=workspace_id,
        plan_id=plan_id,
        include_handled=include_handled,
    )


@router.delete("/plans/{plan_id}/requests/{request_id}")
async def cancel_request(
    plan_id: str,
    request_id: str,
    workspace_id: str,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.cancel_request(
        services,
        user_id,
        workspace_id=workspace_id,
        plan_id=plan_id,
        request_id=request_id,
    )


@router.post("/plans/{plan_id}/status")
async def set_plan_status(
    plan_id: str,
    payload: PlanStatusRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.set_plan_status(
        services,
        user_id,
        workspace_id=payload.workspace_id,
        plan_id=plan_id,
        action=payload.action,
    )


@router.post("/plans/{plan_id}/quota")
async def add_quota(
    plan_id: str,
    payload: PlanQuotaRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.add_quota(
        services,
        user_id,
        workspace_id=payload.workspace_id,
        plan_id=plan_id,
        extra=payload.extra,
        resume=payload.resume,
    )


@router.delete("/plans/{plan_id}")
async def delete_plan(
    plan_id: str,
    workspace_id: str,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.delete_plan(services, user_id, workspace_id=workspace_id, plan_id=plan_id)


@router.post("/plans/{plan_id}/run", status_code=status.HTTP_201_CREATED)
async def request_run(
    plan_id: str,
    payload: PlanRunRequest,
    services: Annotated[Services, Depends(get_services)],
    user_id: Annotated[str, Depends(get_current_user)],
) -> dict:
    return await usecase.request_manual_run(
        services,
        user_id,
        workspace_id=payload.workspace_id,
        plan_id=plan_id,
        request_id=payload.request_id,
    )
