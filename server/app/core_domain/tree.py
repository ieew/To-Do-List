"""确定性任务树投影：父边过滤、查环裁决、有效启用与直接子项进度。

纯函数，不依赖框架、数据库与系统时钟。规则与
`windows/src-tauri/src/core_domain.rs` 的 `build_task_tree` 及
安卓 `Projection.kt` 的 `buildTaskTree` 逐条对齐，三端共读
`shared/testvectors/tree_structure.json`。

父边来自任务自己的 `parent_task_id` 字段（字段级 LWW 胜出值）。以下边在投影期
直接被判为无效，并记录派生原因；投影不回头追加任何解绑 op：

- `self`：父引用指向自身
- `missing`：父任务在当前 op 集合中不存在
- `tombstoned`：父任务已删除
- `cross_workspace`：父任务属于其他工作区
- `cycle`：组合成环时，按父字段写入键 `(physical_ms, counter, node_id, op_id)`
  最小者（再以子任务 ID 收尾）丢边
"""

from __future__ import annotations

from collections.abc import Iterable, Mapping
from dataclasses import dataclass

from app.core_domain.reducer import State

PARENT_OK = "ok"
PARENT_SELF = "self"
PARENT_MISSING = "missing"
PARENT_TOMBSTONED = "tombstoned"
PARENT_CROSS_WORKSPACE = "cross_workspace"
PARENT_CYCLE = "cycle"


@dataclass(slots=True)
class TreeInfo:
    """单个任务在树投影中的派生信息。"""

    parent_id: str | None
    parent_status: str | None
    branch_enabled: bool
    effective_enabled: bool
    branch_order: float
    progress_done: int
    progress_total: int


def branch_enabled_of(state: State, task_id: str) -> bool:
    """节点自身开关，缺省视为启用（旧数据无需补写 op）。"""
    if state.raw("task", task_id, "branch_enabled") is None:
        return True
    return state.flag("task", task_id, "branch_enabled")


def _parent_ref(state: State, task_id: str) -> str | None:
    value = state.raw("task", task_id, "parent_task_id")
    return value if isinstance(value, str) and value else None


def _parent_order_key(state: State, task_id: str) -> tuple[int, int, str, str, str]:
    """父字段写入键全序；缺失单元格时排在最前（不可达，防御用）。"""
    cell = state.field_cell("task", task_id, "parent_task_id")
    if cell is None:
        return (0, 0, "", "", task_id)
    physical_ms, counter, node_id, op_id = cell
    return (physical_ms, counter, node_id, op_id, task_id)


def _find_cycle(edges: Mapping[str, str]) -> list[str] | None:
    """按子任务 ID 升序确定性地找出一个环；返回环上的子任务 ID 列表。"""
    finished: set[str] = set()
    for start in sorted(edges):
        if start in finished:
            continue
        path: list[str] = []
        position: dict[str, int] = {}
        node: str | None = start
        while node is not None and node in edges and node not in finished:
            seen = position.get(node)
            if seen is not None:
                return path[seen:]
            position[node] = len(path)
            path.append(node)
            node = edges[node]
        finished.update(path)
    return None


def _resolve_edges(
    state: State,
    task_ids: Iterable[str],
    task_workspace: Mapping[str, str | None],
    workspace_id: str,
) -> tuple[dict[str, str], dict[str, str]]:
    """返回有效父边与无效原因；无效原因键为子任务 ID。"""
    alive = set(task_ids)
    edges: dict[str, str] = {}
    rejected: dict[str, str] = {}
    for task_id in sorted(alive):
        parent = _parent_ref(state, task_id)
        if parent is None:
            continue
        if parent == task_id:
            rejected[task_id] = PARENT_SELF
            continue
        if parent not in alive:
            if state.deleted("task", parent):
                rejected[task_id] = PARENT_TOMBSTONED
            elif task_workspace.get(parent) not in (None, workspace_id):
                rejected[task_id] = PARENT_CROSS_WORKSPACE
            else:
                rejected[task_id] = PARENT_MISSING
            continue
        if task_workspace.get(parent) not in (None, workspace_id):
            rejected[task_id] = PARENT_CROSS_WORKSPACE
            continue
        edges[task_id] = parent

    while True:
        cycle = _find_cycle(edges)
        if cycle is None:
            break
        victim = min(cycle, key=lambda child: _parent_order_key(state, child))
        rejected[victim] = PARENT_CYCLE
        edges.pop(victim, None)
    return edges, rejected


def build_task_tree(
    state: State,
    *,
    task_ids: Iterable[str],
    task_workspace: Mapping[str, str | None],
    workspace_id: str,
) -> dict[str, TreeInfo]:
    """构造当前工作区的树投影。

    `task_ids` 是所有存活任务 ID（必须先于「今天」过滤、已完成截断与分页完成）；
    `task_workspace` 给出任务归属的工作区，`None` 表示归属未知（兼容旧数据）。
    """
    alive = sorted(set(task_ids))
    edges, rejected = _resolve_edges(state, alive, task_workspace, workspace_id)

    children: dict[str, list[str]] = {task_id: [] for task_id in alive}
    roots: list[str] = []
    for task_id in alive:
        parent = edges.get(task_id)
        if parent is None:
            roots.append(task_id)
        else:
            children[parent].append(task_id)
    for bucket in children.values():
        bucket.sort()

    # 迭代遍历，避免深树递归溢出；effective = 自身开关 && 父级有效状态。
    effective: dict[str, bool] = {}
    stack = list(roots)
    while stack:
        task_id = stack.pop()
        own = branch_enabled_of(state, task_id)
        parent = edges.get(task_id)
        parent_effective = True if parent is None else effective.get(parent, True)
        effective[task_id] = own and parent_effective
        stack.extend(children[task_id])

    infos: dict[str, TreeInfo] = {}
    for task_id in alive:
        status: str | None = None
        if task_id in rejected:
            status = rejected[task_id]
        elif task_id in edges:
            status = PARENT_OK
        done = 0
        total = 0
        for child in children[task_id]:
            if not effective.get(child, True):
                continue
            total += 1
            if state.text("task", child, "status") == "done":
                done += 1
        for step_id in state.elements("task", task_id, "__subtask"):
            total += 1
            if state.flag("task", task_id, f"__subtask:{step_id}:done"):
                done += 1
        infos[task_id] = TreeInfo(
            parent_id=edges.get(task_id),
            parent_status=status,
            branch_enabled=branch_enabled_of(state, task_id),
            effective_enabled=effective.get(task_id, True),
            branch_order=state.number(
                "task", task_id, "branch_order", state.number("task", task_id, "order", 0.0)
            ),
            progress_done=done,
            progress_total=total,
        )
    return infos
