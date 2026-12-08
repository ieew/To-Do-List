"""兜底分类迁移的纯函数测试（不连数据库）。

覆盖三件事：
1. 只有「失去全部分类」的孤儿任务被迁到 `<ws>-all`；
2. 兜底清单不存在时补建，存在时复用；
3. 迁移后的投影把这些任务保留下来（回归旧版 delete_list 丢任务的缺陷）。
"""

from __future__ import annotations

from typing import Any

from app.core_domain.op import Op
from app.core_domain.projection import all_list_id, project_state
from app.core_domain.reducer import State
from app.features.labels.fallback_migrate import plan_migration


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


def seed_list(prefix: str, list_id: str, name: str) -> list[Op]:
    return [
        make_op(f"{prefix}-ws", "list", list_id, "workspace_id", "ws-t"),
        make_op(f"{prefix}-name", "list", list_id, "name", name),
    ]


def test_孤儿任务迁入兜底清单() -> None:
    ops = [
        *seed_list("work", "ws-t-work", "工作"),
        make_op("t1-list", "task", "t1", "list_id", "ws-t-gone"),
        make_op("t1-title", "task", "t1", "title", "孤儿任务"),
        make_op("t2-list", "task", "t2", "list_id", "ws-t-work"),
        make_op("t2-title", "task", "t2", "title", "正常任务"),
    ]

    plan = plan_migration(make_state(ops), "ws-t")
    fallback = all_list_id("ws-t")

    # 兜底清单的五条创建 op + 一条任务迁移 op。
    assert [item["field"] for item in plan if item["entity_type"] == "list"] == [
        "__created",
        "workspace_id",
        "name",
        "color",
        "order",
    ]
    assert all(item["entity_id"] == fallback for item in plan if item["entity_type"] == "list")
    moved = [item for item in plan if item["entity_type"] == "task"]
    assert [(item["entity_id"], item["value"]) for item in moved] == [("t1", fallback)]


def test_已有分类关联的任务不迁移() -> None:
    ops = [
        *seed_list("work", "ws-t-work", "工作"),
        *seed_list("life", "ws-t-life", "生活"),
        make_op("t3-list", "task", "t3", "list_id", "ws-t-gone"),
        make_op("t3-tag", "task", "t3", "__tag", "ws-t-life", operation="add"),
    ]

    assert plan_migration(make_state(ops), "ws-t") == []


def test_兜底清单已存在时不重复创建() -> None:
    fallback = all_list_id("ws-t")
    ops = [
        *seed_list("work", "ws-t-work", "工作"),
        *seed_list("all", fallback, "全部"),
        make_op("t1-list", "task", "t1", "list_id", "ws-t-gone"),
    ]

    plan = plan_migration(make_state(ops), "ws-t")

    assert all(item["entity_type"] == "task" for item in plan)


def test_迁移后投影保留孤儿任务() -> None:
    ops = [
        *seed_list("work", "ws-t-work", "工作"),
        *seed_list("life", "ws-t-life", "生活"),
        make_op("t1-list", "task", "t1", "list_id", "ws-t-gone"),
        make_op("t1-title", "task", "t1", "title", "孤儿任务"),
        make_op("t2-list", "task", "t2", "list_id", "ws-t-work"),
        make_op("t3-list", "task", "t3", "list_id", "ws-t-work"),
        make_op("t3-tag", "task", "t3", "__tag", "ws-t-life", operation="add"),
    ]

    # 迁移前：孤儿任务被投影丢弃，只剩两个正常任务。
    before = project_state(make_state(ops), "ws-t", "u-1")
    assert "t1" not in {task["id"] for task in before["tasks"]}

    plan = plan_migration(make_state(ops), "ws-t")
    migrated = list(ops)
    for index, item in enumerate(plan):
        migrated.append(
            make_op(
                f"migrated-{index}",
                item["entity_type"],
                item["entity_id"],
                item["field"],
                item["value"],
                operation=item["operation"],
                physical_ms=2000 + index,
            )
        )

    after = project_state(make_state(migrated), "ws-t", "u-1")
    tasks = {task["id"]: task for task in after["tasks"]}

    # 孤儿任务保留、没有分类、指向兜底清单。
    assert tasks["t1"]["list_id"] == all_list_id("ws-t")
    assert tasks["t1"]["category_ids"] == []
    # 正常任务不受影响。
    assert tasks["t2"]["category_ids"] == ["ws-t-work"]
    assert tasks["t3"]["category_ids"] == ["ws-t-life"]
    # 兜底清单标记为 fallback，且不派生为分类。
    fallback_row = next(item for item in after["lists"] if item["id"] == all_list_id("ws-t"))
    assert fallback_row["fallback"] is True
    assert all(tag["kind"] == "category" for tag in after["tags"])
    assert all(tag["id"] != all_list_id("ws-t") for tag in after["tags"])
