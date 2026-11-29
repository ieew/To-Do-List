"""分类/标签合并迁移的纯函数测试（不连数据库）。"""

from __future__ import annotations

from typing import Any

from app.core_domain.op import Op
from app.core_domain.reducer import State
from app.features.labels.migrate import plan_migration


def make_op(
    op_id: str,
    entity_type: str,
    entity_id: str,
    field: str,
    value: Any,
    *,
    operation: str = "set",
    physical_ms: int = 1000,
    workspace_id: str = "ws-t",
) -> Op:
    return Op(
        op_id=op_id,
        workspace_id=workspace_id,
        entity_type=entity_type,
        entity_id=entity_id,
        actor_id="u-1",
        device_id="dev-a",
        operation=operation,
        field=field,
        value=value,
        physical_ms=physical_ms,
        counter=0,
        node_id="node-a",
        source="human",
    )


def make_state(ops: list[Op]) -> State:
    state = State()
    state.apply_all(ops)
    return state


def plan_keys(planned: list[dict[str, Any]]) -> list[tuple[str, str, str, str, Any]]:
    return [
        (item["entity_type"], item["entity_id"], item["operation"], item["field"], item["value"])
        for item in planned
    ]


def test_merges_tag_with_same_name_as_category() -> None:
    state = make_state(
        [
            make_op("list-cat", "list", "cat-1", "__created", "2026-11-01T09:00:00+08:00"),
            make_op("list-ws", "list", "cat-1", "workspace_id", "ws-t"),
            make_op("list-name", "list", "cat-1", "name", "工作"),
            make_op("tag-created", "tag", "tag-x", "__created", "2026-11-01T09:00:00+08:00"),
            make_op("tag-ws", "tag", "tag-x", "workspace_id", "ws-t"),
            make_op("tag-name", "tag", "tag-x", "name", "工作"),
            make_op("task-created", "task", "t1", "__created", "2026-11-01T09:00:00+08:00"),
            make_op("task-title", "task", "t1", "title", "任务一"),
            make_op("task-list", "task", "t1", "list_id", "cat-1"),
            make_op("task-tag", "task", "t1", "__tag", "tag-x", operation="add"),
        ]
    )
    planned = plan_keys(plan_migration(state, "ws-t"))
    assert ("task", "t1", "remove", "__tag", "tag-x") in planned
    assert ("task", "t1", "add", "__tag", "cat-1") in planned
    assert ("tag", "tag-x", "set", "__deleted", True) in planned


def test_backfills_category_for_task_without_one() -> None:
    state = make_state(
        [
            make_op("list-cat", "list", "cat-1", "__created", "2026-11-01T09:00:00+08:00"),
            make_op("list-ws", "list", "cat-1", "workspace_id", "ws-t"),
            make_op("list-name", "list", "cat-1", "name", "工作"),
            make_op("task-created", "task", "t2", "__created", "2026-11-01T09:00:00+08:00"),
            make_op("task-title", "task", "t2", "title", "旧任务"),
            make_op("task-list", "task", "t2", "list_id", "cat-1"),
        ]
    )
    planned = plan_keys(plan_migration(state, "ws-t"))
    assert ("task", "t2", "add", "__tag", "cat-1") in planned


def test_task_with_category_is_not_backfilled() -> None:
    state = make_state(
        [
            make_op("list-cat", "list", "cat-1", "__created", "2026-11-01T09:00:00+08:00"),
            make_op("list-ws", "list", "cat-1", "workspace_id", "ws-t"),
            make_op("task-created", "task", "t3", "__created", "2026-11-01T09:00:00+08:00"),
            make_op("task-list", "task", "t3", "list_id", "cat-1"),
            make_op("task-cat", "task", "t3", "__tag", "cat-1", operation="add"),
        ]
    )
    planned = plan_keys(plan_migration(state, "ws-t"))
    assert ("task", "t3", "add", "__tag", "cat-1") not in planned


def test_smart_list_does_not_take_part() -> None:
    state = make_state(
        [
            make_op("list-cat", "list", "ws-t-today", "__created", "2026-11-01T09:00:00+08:00"),
            make_op("list-ws", "list", "ws-t-today", "workspace_id", "ws-t"),
            make_op("list-name", "list", "ws-t-today", "name", "今天"),
            make_op("tag-created", "tag", "tag-x", "__created", "2026-11-01T09:00:00+08:00"),
            make_op("tag-ws", "tag", "tag-x", "workspace_id", "ws-t"),
            make_op("tag-name", "tag", "tag-x", "name", "今天"),
            make_op("task-created", "task", "t4", "__created", "2026-11-01T09:00:00+08:00"),
            make_op("task-list", "task", "t4", "list_id", "ws-t-today"),
            make_op("task-tag", "task", "t4", "__tag", "tag-x", operation="add"),
        ]
    )
    planned = plan_keys(plan_migration(state, "ws-t"))
    assert ("tag", "tag-x", "set", "__deleted", True) not in planned
    assert ("task", "t4", "add", "__tag", "ws-t-today") not in planned
