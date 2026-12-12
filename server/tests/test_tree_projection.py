"""复杂任务树的确定性投影：共享向量 + 收敛性 + 深树迭代遍历。"""

from __future__ import annotations

import json
import random

import pytest

from app.core_domain.op import Op
from app.core_domain.projection import build_projection
from app.core_domain.reducer import State
from app.core_domain.tree import build_task_tree

from .conftest import VECTOR_DIR

TREE_KEYS = (
    "parent_id",
    "parent_status",
    "branch_enabled",
    "effective_enabled",
    "progress_done",
    "progress_total",
)


def load_vector(name: str) -> dict:
    return json.loads((VECTOR_DIR / f"{name}.json").read_text(encoding="utf-8"))


def tree_view(ops: list[dict], workspace_id: str = "ws-t", user_id: str = "u-1") -> dict:
    projection = build_projection([Op.from_wire(item) for item in ops], workspace_id, user_id)
    return {task["id"]: {key: task[key] for key in TREE_KEYS} for task in projection["tasks"]}


@pytest.mark.parametrize("name", ["tree_structure", "tree_cycle"])
def test_tree_vectors(name: str) -> None:
    vector = load_vector(name)
    assert tree_view(vector["ops"]) == vector["expect"]["tree"]


@pytest.mark.parametrize("name", ["tree_structure", "tree_cycle"])
def test_tree_vectors_are_order_independent(name: str) -> None:
    """任意投递顺序、重复投递得到同一棵树。"""
    vector = load_vector(name)
    expected = vector["expect"]["tree"]
    ops = vector["ops"]
    rng = random.Random(20261101)
    for _ in range(5):
        shuffled = ops + ops[: len(ops) // 2]  # 叠加重复投递
        rng.shuffle(shuffled)
        assert tree_view(shuffled) == expected


def _task_op(
    op_id: str, task_id: str, field: str, value, ms: int, entity_type: str = "task"
) -> dict:
    return {
        "op_id": op_id,
        "workspace_id": "ws-deep",
        "entity_type": entity_type,
        "entity_id": task_id,
        "actor_id": "u-1",
        "device_id": "win-a",
        "operation": "set",
        "field": field,
        "value": value,
        "hlc": {"physical_ms": ms, "counter": 0, "node_id": "node-a"},
        "source": "human",
    }


def test_deep_tree_uses_iterative_traversal() -> None:
    """深树必须迭代遍历：1000 层链不递归、不断言栈深度。"""
    depth = 1000
    ops = [
        _task_op(
            "list-created",
            "list-deep",
            "__created",
            "2026-11-01T09:00:00+08:00",
            10,
            entity_type="list",
        ),
        _task_op("list-ws", "list-deep", "workspace_id", "ws-deep", 11, entity_type="list"),
        _task_op("list-name", "list-deep", "name", "深树", 12, entity_type="list"),
    ]
    for index in range(depth):
        task_id = f"deep-{index}"
        ops.append(
            _task_op(
                f"{task_id}-created",
                task_id,
                "__created",
                "2026-11-01T09:00:00+08:00",
                100 + index * 10,
            )
        )
        ops.append(_task_op(f"{task_id}-list", task_id, "list_id", "list-deep", 101 + index * 10))
        if index:
            ops.append(
                _task_op(
                    f"{task_id}-parent",
                    task_id,
                    "parent_task_id",
                    f"deep-{index - 1}",
                    102 + index * 10,
                )
            )

    state = State()
    state.apply_all([Op.from_wire(item) for item in ops])
    tree = build_task_tree(
        state,
        task_ids=[f"deep-{index}" for index in range(depth)],
        task_workspace={f"deep-{index}": "ws-deep" for index in range(depth)},
        workspace_id="ws-deep",
    )
    assert tree[f"deep-{depth - 1}"].parent_id == f"deep-{depth - 2}"
    assert all(info.effective_enabled for info in tree.values())


def test_progress_ignores_disabled_direct_children() -> None:
    """关闭的直接子项不计入分母；重新启用后恢复计数。"""
    base = [
        _task_op(
            "list-created",
            "list-p",
            "__created",
            "2026-11-01T09:00:00+08:00",
            10,
            entity_type="list",
        ),
        _task_op("list-ws", "list-p", "workspace_id", "ws-deep", 11, entity_type="list"),
        _task_op("list-name", "list-p", "name", "进度", 12, entity_type="list"),
        _task_op("root-created", "root", "__created", "2026-11-01T09:00:00+08:00", 100),
        _task_op("root-list", "root", "list_id", "list-p", 101),
        _task_op("kid-created", "kid", "__created", "2026-11-01T09:00:00+08:00", 200),
        _task_op("kid-list", "kid", "list_id", "list-p", 201),
        _task_op("kid-parent", "kid", "parent_task_id", "root", 202),
        _task_op("kid-status", "kid", "status", "done", 203),
    ]
    projection = build_projection([Op.from_wire(item) for item in base], "ws-deep", "u-1")
    root = next(task for task in projection["tasks"] if task["id"] == "root")
    assert (root["progress_done"], root["progress_total"]) == (1, 1)

    disabled = base + [_task_op("kid-enabled", "kid", "branch_enabled", False, 300)]
    projection = build_projection([Op.from_wire(item) for item in disabled], "ws-deep", "u-1")
    root = next(task for task in projection["tasks"] if task["id"] == "root")
    assert (root["progress_done"], root["progress_total"]) == (0, 0)
    kid = next(task for task in projection["tasks"] if task["id"] == "kid")
    assert kid["effective_enabled"] is False
    assert kid["status"] == "done"  # 关闭不改写自身完成状态
