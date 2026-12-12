"""对真实拉取基线执行三方比较；不以客户端 HLC 决定冲突。"""

from collections import defaultdict
from dataclasses import dataclass

from app.core_domain.op import parse_subtask_field
from app.core_domain.reducer import State
from app.features.auth.reauth_support import digest
from app.features.sync_push.usecase import _role_allows


def cell(op):
    return (op.entity_type, op.entity_id, op.field, op.value if op.operation != "set" else None)


def value(state, key):
    kind, ident, field, item = key
    if item is not None:
        return item in state.elements(kind, ident, field)
    return state.raw(kind, ident, field)


def ref(op):
    subtask = parse_subtask_field(op.field)
    if op.entity_type == "task":
        if op.field == "list_id":
            return ("list", op.value, "__deleted", None)
        if op.field == "__tag" and op.operation == "add":
            return ("tag", op.value, "__deleted", None)
        if subtask:
            return ("task", op.entity_id, "__subtask", subtask[0])
    return None


def refers_to(op, deletion, state):
    if deletion.field == "__subtask":
        return ref(op) == cell(deletion)
    if op.entity_type == "task" and deletion.entity_type == "list":
        return (
            op.field == "list_id"
            and op.value == deletion.entity_id
            and value(state, ("task", op.entity_id, "list_id", None)) == deletion.entity_id
            and not state.deleted("task", op.entity_id)
        )
    if op.entity_type == "task" and deletion.entity_type == "tag":
        return (
            op.field == "__tag"
            and op.operation == "add"
            and op.value == deletion.entity_id
            and value(state, ("task", op.entity_id, "__tag", deletion.entity_id))
            and not state.deleted("task", op.entity_id)
        )
    return False


@dataclass
class Conflict:
    wire: dict
    revive: tuple = ()


def compare(workspace_id, ops, history, base_seq, role, user_id, *, bootstrap=False, force_ops=()):
    base, cloud, local = State(), State(), State()
    old = [op for op in history if base_seq is not None and op.seq <= base_seq]
    base.apply_all(old)
    cloud.apply_all(history)
    # Local intent should not disappear because its HLC precedes the server baseline.
    local.apply_all(ops)
    delta = [op for op in history if base_seq is None or op.seq > base_seq]
    delta_cells = defaultdict(list)
    delta_entities = defaultdict(list)
    for op in delta:
        delta_cells[cell(op)].append(op)
        delta_entities[(op.entity_type, op.entity_id)].append(op)
    grouped = defaultdict(list)
    for op in ops:
        grouped[cell(op)].append(op)
    pending_creations = {(o.entity_type, o.entity_id) for o in ops if o.field == "__created"}
    results = []
    for key, items in grouped.items():
        kind, ident, field, item = key
        chosen_local = value(local, key)
        seen = delta_cells[key]
        local_delete = (field == "__deleted" and chosen_local is True) or (
            field == "__subtask" and chosen_local is False
        )
        reference_keys = {r for op in items if (r := ref(op)) is not None}
        tomb = (kind, ident, "__deleted", None)
        relevant = list(seen)
        revive = []
        reason = None
        permitted = bootstrap or (
            role is not None and all(_role_allows(role, op, user_id) for op in items)
        )
        if not permitted:
            reason = "permission_denied"
            relevant = []
        else:
            workspace_tomb = ("workspace", workspace_id, "__deleted", None)
            for deleted_key in sorted(({tomb, workspace_tomb} | reference_keys) - {key}):
                deleted = value(cloud, deleted_key)
                is_subtask = deleted_key[2] == "__subtask"
                if not deleted if is_subtask else deleted is True:
                    if not is_subtask or delta_cells[deleted_key]:
                        if is_subtask and value(local, deleted_key) is True:
                            continue
                        reason = (
                            "delete_edit"
                            if deleted_key in {tomb, workspace_tomb}
                            else "delete_reference"
                        )
                        relevant.extend(delta_cells[deleted_key])
                        revive.append(deleted_key)
            if local_delete:
                deletion = items[-1]
                peers = delta_entities[(kind, ident)]
                changes = [
                    o for o in peers if cell(o) != key and (field != "__subtask" or ref(o) == key)
                ]
                refs = [o for o in delta if cell(o) != key and refers_to(o, deletion, cloud)]
                if changes or refs:
                    reason = "delete_reference" if refs else "delete_edit"
                    relevant.extend(changes + refs)
            if not reason and base_seq is None and not bootstrap:
                if (kind, ident) not in pending_creations or cloud.meta_for(kind, ident):
                    reason = "unknown_base"
            if not reason and (kind, ident) in pending_creations and cloud.meta_for(kind, ident):
                reason = "entity_exists"
                relevant.extend(delta_entities[(kind, ident)])
            if not reason and value(cloud, key) != chosen_local:
                if value(base, key) != value(cloud, key) and chosen_local != value(base, key):
                    reason = "field_changed"
                elif seen and chosen_local == value(base, key):
                    reason = "cloud_changed"
        if reason is None:
            if not any(o.op_id in force_ops for o in items):
                continue
            reason = "cloud_changed"
        # A local selection cannot implicitly reopen a workspace, or restore an entity the role
        # may no longer edit. Do not disclose its value in a disabled item.
        for rkind, _, _, _ in revive:
            if rkind == "workspace" or (role != "owner" and rkind != "task"):
                permitted = False
        if reason == "entity_exists" or (reason == "delete_reference" and local_delete):
            permitted = False
        ids = [o.op_id for o in items]
        wire = {
            "id": digest([workspace_id, key]),
            "version": digest(
                [
                    reason,
                    permitted,
                    sorted({o.seq for o in relevant}),
                    value(cloud, key) if permitted else None,
                    sorted(revive),
                ]
            ),
            "reason": reason,
            "workspace_id": workspace_id,
            "entity_type": kind,
            "entity_id": ident,
            "field": field,
            "op_ids": ids,
            "can_keep_local": permitted,
        }
        if permitted:
            wire.update(
                base_value=value(base, key), local_value=chosen_local, cloud_value=value(cloud, key)
            )
            name_field = "title" if kind == "task" else "name"
            name = cloud.raw(kind, ident, name_field) or local.raw(kind, ident, name_field)
            if isinstance(name, str):
                wire["entity_name"] = name
        results.append(Conflict(wire, tuple(sorted(revive))))
    return results
