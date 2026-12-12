"""任务模板：版本化定义校验与原子实例化。

模板以单个 LWW 文档存放在 `task_template.definition` 上；实例化在 Writer 的单个
事务内把整棵树写成标准 op（先 `__created`，再业务字段，按父先子后的顺序），
任何节点或引用不合法时整次提交失败。同一 `command_id` 重试返回同一棵新树。
"""

from __future__ import annotations

import hashlib
import json
from datetime import datetime
from typing import Any, Literal

import aiosqlite

from app.core_domain.errors import AppError
from app.core_domain.reducer import State
from app.db import groups as groups_repo
from app.db import ops as ops_repo
from app.features.seed.usecase import append_server_op
from app.features.task_template.port import ServicesPort as Services
from app.features.workspace_member.usecase import require_role
from app.infra.clock import now_ms

_EDIT_ROLES = {"owner", "editor"}

SCHEMA_VERSION = 1
MAX_NODES = 200
MAX_DEPTH = 20
MAX_DEFINITION_BYTES = 64_000
MAX_OPS = 2_000

TimeKind = Literal["unset", "absolute", "relative"]

# 模板任务节点允许携带的字段白名单：与 op 层的字段值域保持一致。
_TASK_FIELDS = (
    "notes",
    "priority",
    "start_at",
    "due_at",
    "remind_at",
    "assignee_id",
    "order",
    "branch_order",
)


def _rfc3339(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000).astimezone().isoformat(timespec="seconds")


def _stable_id(command_id: str, node_id: str) -> str:
    digest = hashlib.sha256(f"{command_id}:{node_id}".encode()).hexdigest()
    return f"tpl{digest[:24]}"


def _template_id(command_id: str) -> str:
    digest = hashlib.sha256(f"{command_id}:template".encode()).hexdigest()
    return f"tplm{digest[:23]}"


def _resolve_time(value: Any, reference_ms: int, *, field_name: str) -> str | None:
    """把 `unset / absolute / relative` 三种写法解析成 RFC 3339 或 None。"""
    if value is None:
        return None
    if not isinstance(value, dict):
        raise AppError("invalid_template", message=f"{field_name} 必须是时间对象")
    kind = value.get("kind")
    if kind == "unset":
        return None
    if kind == "absolute":
        raw = value.get("value")
        if not isinstance(raw, str):
            raise AppError("invalid_template", message=f"{field_name} 的绝对时间必须是字符串")
        return raw
    if kind == "relative":
        offset = value.get("offset_seconds")
        if isinstance(offset, bool) or not isinstance(offset, int):
            raise AppError("invalid_template", message=f"{field_name} 的相对偏移必须是整数秒")
        return _rfc3339(reference_ms + offset * 1000)
    raise AppError("invalid_template", message=f"{field_name} 的时间写法无法识别")


def _check_string(value: Any, *, field_name: str, max_len: int) -> str:
    if not isinstance(value, str) or not 1 <= len(value.strip()) <= max_len:
        raise AppError("invalid_template", message=f"{field_name} 需为 1–{max_len} 字符")
    return value


def validate_definition(definition: Any, *, reference_ms: int) -> list[dict[str, Any]]:
    """校验模板结构并展开为「按父先子后排序」的节点列表。

    返回的每个节点已解析出最终字段值，后续只做写库。
    """
    if not isinstance(definition, dict):
        raise AppError("invalid_template", message="模板定义必须是 JSON 对象")
    if (
        len(json.dumps(definition, ensure_ascii=False, separators=(",", ":")).encode())
        > MAX_DEFINITION_BYTES
    ):
        raise AppError("template_too_large", message="模板定义超过 64 KB")
    if definition.get("schema_version") != SCHEMA_VERSION:
        raise AppError("invalid_template", message="模板定义版本不受支持")
    raw_nodes = definition.get("nodes")
    if not isinstance(raw_nodes, list) or not raw_nodes:
        raise AppError("invalid_template", message="模板至少需要一个节点")
    if len(raw_nodes) > MAX_NODES:
        raise AppError("template_too_large", message=f"模板节点数超过上限 {MAX_NODES}")

    nodes: dict[str, dict[str, Any]] = {}
    for raw in raw_nodes:
        if not isinstance(raw, dict):
            raise AppError("invalid_template", message="模板节点必须是对象")
        node_id = raw.get("node_id")
        if not isinstance(node_id, str) or not 1 <= len(node_id) <= 64:
            raise AppError("invalid_template", message="模板节点 ID 必须是 1–64 字符")
        if node_id in nodes:
            raise AppError("invalid_template", message="模板节点 ID 重复")
        parent_id = raw.get("parent_node_id")
        if parent_id is not None and not isinstance(parent_id, str):
            raise AppError("invalid_template", message="父节点 ID 必须是字符串或 null")
        kind = raw.get("kind")
        if kind not in ("task", "checklist"):
            raise AppError("invalid_template", message="节点类型必须是 task 或 checklist")
        nodes[node_id] = {
            "node_id": node_id,
            "parent_node_id": parent_id,
            "kind": kind,
            "raw": raw,
        }

    root_id = definition.get("root_id")
    if root_id is not None and root_id not in nodes:
        raise AppError("invalid_template", message="模板根节点不存在")

    # 父引用必须存在，且不能成环；同时计算深度。
    depth: dict[str, int] = {}
    for node_id in nodes:
        chain: list[str] = []
        current: str | None = node_id
        while current is not None:
            if current in depth:
                break
            if current in chain:
                raise AppError("invalid_template", message="模板节点不能形成环")
            chain.append(current)
            parent = nodes[current]["parent_node_id"]
            if parent is not None and parent not in nodes:
                raise AppError("invalid_template", message="模板节点引用了不存在的父节点")
            current = parent
        base = depth.get(current, 0) if current is not None else 0
        for offset, item in enumerate(reversed(chain), start=1):
            depth[item] = base + offset
    if any(value > MAX_DEPTH for value in depth.values()):
        raise AppError("invalid_template", message=f"模板深度超过上限 {MAX_DEPTH}")

    roots = [node_id for node_id, node in nodes.items() if node["parent_node_id"] is None]
    if len(roots) != 1:
        raise AppError("invalid_template", message="模板必须恰好有一个根节点")
    if root_id is not None and roots[0] != root_id:
        raise AppError("invalid_template", message="模板根节点与声明不一致")

    # 父先子后：按深度稳定排序，同深度保持定义里的书写顺序。
    order_index = {node_id: index for index, node_id in enumerate(nodes)}
    ordered = sorted(nodes, key=lambda item: (depth[item], order_index[item]))

    resolved: list[dict[str, Any]] = []
    for node_id in ordered:
        node = nodes[node_id]
        raw = node["raw"]
        if node["kind"] == "checklist":
            text = raw.get("text")
            if not isinstance(text, str) or len(text) > 2_000:
                raise AppError("invalid_template", message="清单步骤文本最长 2000 字符")
            resolved.append(
                {
                    "node_id": node_id,
                    "parent_node_id": node["parent_node_id"],
                    "kind": "checklist",
                    "text": text,
                    "done": raw.get("done") is True,
                    "order": float(raw.get("order") or 0.0),
                }
            )
            continue

        title = _check_string(raw.get("title"), field_name="任务标题", max_len=500)
        tags = raw.get("tag_ids", [])
        if not isinstance(tags, list) or len(tags) > 200:
            raise AppError("invalid_template", message="标签必须是至多 200 项的列表")
        for tag_id in tags:
            _check_string(tag_id, field_name="标签 ID", max_len=64)
        fields: dict[str, Any] = {}
        raw_fields = raw.get("fields") or {}
        if not isinstance(raw_fields, dict):
            raise AppError("invalid_template", message="任务字段必须是对象")
        for spare in raw_fields:
            if spare not in _TASK_FIELDS:
                raise AppError("invalid_template", message=f"未知的任务字段 {spare}")
        for field_name in _TASK_FIELDS:
            if field_name not in raw_fields:
                continue
            value = raw_fields[field_name]
            if field_name in ("start_at", "due_at", "remind_at"):
                fields[field_name] = _resolve_time(value, reference_ms, field_name=field_name)
            else:
                fields[field_name] = value
        resolved.append(
            {
                "node_id": node_id,
                "parent_node_id": node["parent_node_id"],
                "kind": "task",
                "title": title,
                "branch_enabled": raw.get("branch_enabled") is not False,
                "branch_view_default": raw.get("branch_view_default"),
                "tag_ids": list(dict.fromkeys(tags)),
                "fields": fields,
                "order": float(raw_fields.get("order") or 0.0),
                "branch_order": float(raw_fields.get("branch_order") or 0.0),
            }
        )
    return resolved


async def _validate_tag_references(
    conn: aiosqlite.Connection, workspace_id: str, nodes: list[dict[str, Any]]
) -> None:
    for tag_id in sorted({tag_id for node in nodes for tag_id in node.get("tag_ids", [])}):
        owner = await ops_repo.get_entity_workspace(conn, "tag", tag_id)
        if owner != workspace_id:
            raise AppError("invalid_template", message=f"标签 {tag_id} 不在当前工作区")
        async with conn.execute(
            "SELECT value_json FROM op_log WHERE entity_type = 'tag' AND entity_id = ? "
            "AND field = '__deleted' ORDER BY physical_ms DESC, counter DESC, node_id DESC, "
            "op_id DESC LIMIT 1",
            (tag_id,),
        ) as cursor:
            tombstone = await cursor.fetchone()
        if tombstone is not None and json.loads(tombstone["value_json"]) is True:
            raise AppError("invalid_template", message=f"标签 {tag_id} 已删除，请更新模板")


def _estimate_instance_ops(nodes: list[dict[str, Any]]) -> int:
    return sum(
        4
        if node["kind"] == "checklist"
        else 8
        + sum(
            node["fields"].get(name) is not None
            for name in _TASK_FIELDS
            if name not in {"order", "branch_order"}
        )
        + (node.get("branch_view_default") in {"list", "graph"})
        + len(node.get("tag_ids", []))
        for node in nodes
    )


async def instantiate_tx(
    conn: aiosqlite.Connection,
    *,
    workspace_id: str,
    nodes: list[dict[str, Any]],
    list_id: str,
    command_id: str,
    actor_id: str,
    at_ms: int,
    activate: bool = True,
    id_map: dict[str, str] | None = None,
    group_id: str | None = None,
    group_kind: str = "template_instantiate",
) -> dict[str, Any]:
    """在调用方的事务里写出一棵任务树；模板实例化与重演轮次共用同一实现。

    `nodes` 必须是 `validate_definition` 的返回值（父先子后）。返回
    `root_task_id`；同一 `command_id` 重试返回同一棵已存在的树。
    `id_map` 用于采纳设备离线生成的候选 ID（模板内 node_id → 任务/步骤 ID）。
    """
    if not command_id:
        raise AppError("invalid_request", message="缺少命令 ID")
    if not list_id:
        raise AppError("invalid_request", message="缺少目标清单")
    list_owner = await ops_repo.get_entity_workspace(conn, "list", list_id)
    if list_owner != workspace_id:
        raise AppError("unknown_list")
    if _estimate_instance_ops(nodes) > MAX_OPS:
        raise AppError("template_too_large")

    mapping = id_map or {}
    root_node = nodes[0]
    root_task_id = mapping.get(root_node["node_id"]) or _stable_id(command_id, root_node["node_id"])
    existing = await ops_repo.get_entity_workspace(conn, "task", root_task_id)
    if existing is not None:
        if existing != workspace_id:
            raise AppError("entity_workspace_mismatch")
        return {"root_task_id": root_task_id, "created": False, "task_count": 0}

    await _validate_tag_references(conn, workspace_id, nodes)
    before_seq = await groups_repo.seq_mark(conn)
    task_ids: dict[str, str] = {}
    for node in nodes:
        if node["kind"] != "task":
            continue
        task_id = mapping.get(node["node_id"]) or _stable_id(command_id, node["node_id"])
        task_ids[node["node_id"]] = task_id
        parent_node = node["parent_node_id"]
        parent_task: str | None = None
        if parent_node is not None:
            parent_task = task_ids.get(parent_node)
            if parent_task is None:
                raise AppError("invalid_template", message="父任务尚未生成")
        fields: dict[str, Any] = {
            "__created": _rfc3339(at_ms),
            "title": node["title"],
            "list_id": list_id,
            "status": "todo",
            "order": node["order"],
            "parent_task_id": parent_task,
            "branch_enabled": bool(node["branch_enabled"] and activate),
            "branch_order": node["branch_order"],
        }
        optional = node["fields"]
        for field_name in _TASK_FIELDS:
            if field_name in ("order", "branch_order"):
                continue
            value = optional.get(field_name)
            if value is not None:
                fields[field_name] = value
        if node["branch_view_default"] in ("list", "graph"):
            fields["branch_view_default"] = node["branch_view_default"]
        for field_name, value in fields.items():
            await append_server_op(
                conn,
                workspace_id=workspace_id,
                entity_type="task",
                entity_id=task_id,
                operation="set",
                field_name=field_name,
                value=value,
                actor_id=actor_id,
                now_ms=at_ms,
                source="human",
            )

        for tag_id in node.get("tag_ids", []):
            await append_server_op(
                conn,
                workspace_id=workspace_id,
                entity_type="task",
                entity_id=task_id,
                operation="add",
                field_name="__tag",
                value=tag_id,
                actor_id=actor_id,
                now_ms=at_ms,
                source="human",
            )

    # 清单步骤：集合元素 + 三个字段，挂到对应的任务节点上。
    for node in nodes:
        if node["kind"] != "checklist":
            continue
        parent_task = task_ids.get(str(node["parent_node_id"]))
        if parent_task is None:
            raise AppError("invalid_template", message="清单步骤必须挂在任务节点下")
        step_id = mapping.get(node["node_id"]) or _stable_id(command_id, node["node_id"])
        await append_server_op(
            conn,
            workspace_id=workspace_id,
            entity_type="task",
            entity_id=parent_task,
            operation="add",
            field_name="__subtask",
            value=step_id,
            actor_id=actor_id,
            now_ms=at_ms,
            source="human",
        )
        for field_name, value in (
            (f"__subtask:{step_id}:text", node["text"]),
            (f"__subtask:{step_id}:done", node["done"]),
            (f"__subtask:{step_id}:order", node["order"]),
        ):
            await append_server_op(
                conn,
                workspace_id=workspace_id,
                entity_type="task",
                entity_id=parent_task,
                operation="set",
                field_name=field_name,
                value=value,
                actor_id=actor_id,
                now_ms=at_ms,
                source="human",
            )

    if group_id:
        await groups_repo.record_range(
            conn,
            group_id=group_id,
            workspace_id=workspace_id,
            kind=group_kind,
            before_seq=before_seq,
            created_at_ms=at_ms,
        )
    return {"root_task_id": root_task_id, "created": True, "task_count": len(task_ids)}


def apply_overrides(
    nodes: list[dict[str, Any]], overrides: dict[str, Any] | None
) -> list[dict[str, Any]]:
    """把本次实例化的临时调整应用到展开后的节点列表。

    `skip_node_ids` 连同子树一起剔除；`deactivate_node_ids` 只把 `branch_enabled`
    置为 false（仍生成，之后可启用）；根节点的标题/备注/优先级可覆盖。
    """
    if not overrides:
        return nodes
    skip = {str(item) for item in overrides.get("skip_node_ids") or []}
    deactivate = {str(item) for item in overrides.get("deactivate_node_ids") or []}
    activate = {str(item) for item in overrides.get("activate_node_ids") or []}
    if skip:
        removed: set[str] = set()
        changed = True
        while changed:
            changed = False
            for node in nodes:
                node_id = node["node_id"]
                parent = node["parent_node_id"]
                if node_id in removed:
                    continue
                if node_id in skip or (parent is not None and parent in removed):
                    removed.add(node_id)
                    changed = True
        nodes = [node for node in nodes if node["node_id"] not in removed]
        if not nodes:
            raise AppError("invalid_template", message="覆盖后没有剩余节点")
    for node in nodes:
        if node["kind"] == "task":
            if node["node_id"] in deactivate:
                node["branch_enabled"] = False
            elif node["node_id"] in activate:
                node["branch_enabled"] = True
    root = nodes[0]
    if overrides.get("title"):
        root["title"] = str(overrides["title"])
    if root["kind"] == "task":
        fields = root.setdefault("fields", {})
        if overrides.get("notes") is not None:
            fields["notes"] = str(overrides["notes"])
        if overrides.get("priority"):
            fields["priority"] = str(overrides["priority"])
    return nodes


async def instantiate(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    template_id: str,
    command_id: str,
    list_id: str,
    reference_ms: int | None = None,
    activate: bool = True,
    overrides: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """把模板原子实例化为任务树，返回主任务 ID。

    `activate=False` 时生成整棵树但把分支关闭（模板预览后再决定是否启用）。
    """
    at_ms = now_ms()
    reference = reference_ms if reference_ms is not None else at_ms

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await require_role(conn, workspace_id, user_id, _EDIT_ROLES)
        if not command_id:
            raise AppError("invalid_request", message="缺少命令 ID")
        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))
        if state.deleted("task_template", template_id):
            raise AppError("template_not_found")
        definition = state.raw("task_template", template_id, "definition")
        if definition is None:
            raise AppError("template_not_found")
        revision = state.number("task_template", template_id, "revision", 1.0)
        nodes = validate_definition(definition, reference_ms=reference)
        nodes = apply_overrides(nodes, overrides)
        result = await instantiate_tx(
            conn,
            workspace_id=workspace_id,
            nodes=nodes,
            list_id=list_id,
            command_id=command_id,
            actor_id=user_id,
            at_ms=at_ms,
            activate=activate,
            group_id=f"template-instantiate:{command_id}",
        )
        result["template_revision"] = revision
        return result

    return await services.writer.submit(txn)


async def save_definition(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    template_id: str | None,
    name: str,
    definition: dict[str, Any],
    command_id: str,
    expected_revision: int | None = None,
) -> dict[str, Any]:
    """保存（新建或覆盖）模板定义；结构编辑带预期修订，过期写入整次拒绝。"""
    at_ms = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await require_role(conn, workspace_id, user_id, _EDIT_ROLES)
        if not command_id:
            raise AppError("invalid_request", message="缺少命令 ID")
        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))
        resolved_id = template_id or _template_id(command_id)
        deleted = state.deleted("task_template", resolved_id)
        current = state.raw("task_template", resolved_id, "definition")
        if expected_revision is not None:
            current_revision = int(state.number("task_template", resolved_id, "revision", 1.0))
            if current is not None and not deleted and current_revision != expected_revision:
                raise AppError("revision_conflict")
        if template_id is not None and (current is None or deleted):
            raise AppError("template_not_found")
        nodes = validate_definition(definition, reference_ms=at_ms)
        await _validate_tag_references(conn, workspace_id, nodes)
        revision = int(state.number("task_template", resolved_id, "revision", 0.0)) + 1
        fields: list[tuple[str, Any]] = []
        if current is None:
            fields.append(("__created", _rfc3339(at_ms)))
            fields.append(("workspace_id", workspace_id))
        fields.append(("name", name))
        fields.append(("definition", definition))
        fields.append(("revision", float(revision)))
        for field_name, value in fields:
            await append_server_op(
                conn,
                workspace_id=workspace_id,
                entity_type="task_template",
                entity_id=resolved_id,
                operation="set",
                field_name=field_name,
                value=value,
                actor_id=user_id,
                now_ms=at_ms,
                source="human",
            )
        return {"template_id": resolved_id, "revision": revision}

    return await services.writer.submit(txn)


async def copy_template(
    services: Services,
    user_id: str,
    *,
    workspace_id: str,
    template_id: str,
    name: str | None,
    command_id: str,
) -> dict[str, Any]:
    """复制一份模板。

    只复制模板自身（名称与定义），**不复制**引用它的重演计划：计划各自绑定
    `source_id`，副本没有任何计划指向它，避免一次复制凭空多出定时任务。
    """
    at_ms = now_ms()

    async def txn(conn: aiosqlite.Connection) -> dict[str, Any]:
        await require_role(conn, workspace_id, user_id, _EDIT_ROLES)
        if not command_id:
            raise AppError("invalid_request", message="缺少命令 ID")
        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))
        if state.deleted("task_template", template_id) or (
            state.text("task_template", template_id, "workspace_id") != workspace_id
        ):
            raise AppError("template_not_found")
        definition = state.raw("task_template", template_id, "definition")
        if definition is None:
            raise AppError("template_not_found")
        copied = json.loads(json.dumps(definition))
        nodes = validate_definition(copied, reference_ms=at_ms)
        await _validate_tag_references(conn, workspace_id, nodes)

        new_id = _template_id(command_id)
        if state.text("task_template", new_id, "__created") is not None and not state.deleted(
            "task_template", new_id
        ):
            return {
                "template_id": new_id,
                "source_template_id": template_id,
                "created": False,
                "revision": int(state.number("task_template", new_id, "revision", 1.0)),
            }
        source_name = state.text("task_template", template_id, "name") or "未命名模板"
        fields: list[tuple[str, Any]] = [
            ("__created", _rfc3339(at_ms)),
            ("workspace_id", workspace_id),
            ("name", name or f"{source_name}（副本）"),
            ("definition", copied),
            ("revision", 1.0),
        ]
        for field_name, value in fields:
            await append_server_op(
                conn,
                workspace_id=workspace_id,
                entity_type="task_template",
                entity_id=new_id,
                operation="set",
                field_name=field_name,
                value=value,
                actor_id=user_id,
                now_ms=at_ms,
                source="human",
            )
        return {
            "template_id": new_id,
            "source_template_id": template_id,
            "created": True,
            "revision": 1,
        }

    return await services.writer.submit(txn)


async def list_templates(services: Services, user_id: str, *, workspace_id: str) -> dict[str, Any]:
    """列出工作区内未删除的模板，按修订号倒序。"""
    async with services.read.acquire() as conn:
        await require_role(conn, workspace_id, user_id, None)
        state = State()
        state.apply_all(await ops_repo.load_ops(conn, workspace_id=workspace_id))

    templates: list[dict[str, Any]] = []
    for template_id in state.entities("task_template"):
        if state.deleted("task_template", template_id):
            continue
        if state.text("task_template", template_id, "workspace_id") != workspace_id:
            continue
        definition = state.raw("task_template", template_id, "definition")
        if definition is None:
            continue
        templates.append(
            {
                "id": template_id,
                "name": state.text("task_template", template_id, "name") or "未命名模板",
                "revision": int(state.number("task_template", template_id, "revision", 1.0)),
                "definition": definition,
            }
        )
    templates.sort(key=lambda item: (item["revision"], item["id"]), reverse=True)
    return {"workspace_id": workspace_id, "templates": templates}
