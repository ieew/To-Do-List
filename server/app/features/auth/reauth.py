"""失效会话的受限恢复及原子提交。"""

import asyncio
import hmac
import json
from collections import defaultdict
from dataclasses import replace

from app.core_domain.errors import AppError, OpRejected, error_payload
from app.core_domain.op import Op, validate_semantics
from app.core_domain.reducer import State
from app.db import ops as repo
from app.features.auth import usecase as auth
from app.features.auth.reauth_conflicts import cell, compare, ref, value
from app.features.auth.reauth_support import digest, encode, one, permission_epoch
from app.features.dsh.reminder import apply_op_index
from app.features.sync_push.usecase import _accept_op, _role_allows, _signal_data_change
from app.infra.clock import now_ms
from app.infra.security import create_access_token, new_id, new_opaque_token, verify_password

_TTL = 15 * 60 * 1000


def _key(services, purpose, attempt_id):
    return hmac.digest(
        services.settings.jwt_secret.encode(),
        f"reauth/v1/{purpose}/{attempt_id}".encode(),
        "sha256",
    ).hex()


async def _credential(services, payload):
    async with services.read.acquire() as conn:
        row = await auth._fetch_user_by_username(conn, payload.username.strip())
    if not row or not await asyncio.to_thread(
        verify_password, payload.password, row["password_hash"]
    ):
        raise AppError("invalid_credentials")
    if row["user_id"] != payload.expected_user_id:
        raise AppError("invalid_credentials")
    return row


async def _identity(conn, user_id, device_id):
    row = await auth.fetch_user(conn, user_id)
    if not row or row["disabled"]:
        raise AppError("account_disabled")
    device = await one(
        conn, "SELECT user_id, revoked FROM dsh_devices WHERE device_id = ?", (device_id,)
    )
    if device and (device["revoked"] or device["user_id"] != user_id):
        raise AppError("device_revoked")
    return row


async def _attempt(conn, services, payload, row, kind, fingerprint, state):
    if not payload.device_id.strip() or payload.device_id != payload.device_id.strip():
        raise AppError("invalid_request")
    user_id = row["user_id"]
    current = await _identity(conn, user_id, payload.device_id)
    epoch = digest(current["password_hash"])
    if current["password_hash"] != row["password_hash"]:
        raise AppError("invalid_credentials")
    old = await one(
        conn,
        "SELECT * FROM reauth_attempts WHERE user_id = ? AND device_id = ? AND request_id = ?",
        (user_id, payload.device_id, payload.request_id),
    )
    if old:
        if old["kind"] != kind or old["fingerprint"] != fingerprint:
            raise AppError("reauth_request_reused")
        if old["expires_at"] <= now_ms() or old["credential_epoch"] != epoch:
            raise AppError("reauth_expired")
        return old
    # 只保留短期请求，不保留明文凭证。
    await conn.execute("DELETE FROM reauth_attempts WHERE expires_at < ?", (now_ms() - _TTL,))
    attempt_id = new_opaque_token()
    await conn.execute(
        "INSERT INTO reauth_attempts VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL)",
        (
            attempt_id,
            user_id,
            payload.device_id,
            payload.request_id,
            kind,
            fingerprint,
            epoch,
            now_ms() + _TTL,
            encode(state),
        ),
    )
    return await one(conn, "SELECT * FROM reauth_attempts WHERE attempt_id = ?", (attempt_id,))


def _restricted(services, attempt):
    return attempt["attempt_id"] + "." + _key(services, attempt["kind"], attempt["attempt_id"])


async def _from_token(conn, services, token, kind):
    attempt_id, sep, mac = token.partition(".")
    if not sep or not hmac.compare_digest(mac.encode(), _key(services, kind, attempt_id).encode()):
        raise AppError("reauth_expired")
    attempt = await one(
        conn, "SELECT * FROM reauth_attempts WHERE attempt_id = ? AND kind = ?", (attempt_id, kind)
    )
    if not attempt or attempt["expires_at"] <= now_ms():
        raise AppError("reauth_expired")
    row = await _identity(conn, attempt["user_id"], attempt["device_id"])
    if digest(row["password_hash"]) != attempt["credential_epoch"]:
        raise AppError("reauth_expired")
    return attempt, row


async def _success(conn, services, attempt, row, state, results, *, snapshot=None):
    at = now_ms()
    raw_refresh = _key(services, "refresh", attempt["attempt_id"])
    user_id = row["user_id"]
    if attempt["token_id"]:
        session = await one(
            conn, "SELECT * FROM refresh_tokens WHERE token_id = ?", (attempt["token_id"],)
        )
        if not session or session["revoked_at"] is not None or session["expires_at"] <= at:
            raise AppError("reauth_expired")
        access, expires = create_access_token(
            services.settings.jwt_secret,
            user_id,
            ttl_minutes=services.settings.access_ttl_minutes,
            now_ms=at,
        )
        tokens = {
            "token_type": "Bearer",
            "access_token": access,
            "access_expires_at": expires,
            "refresh_token": raw_refresh,
            "refresh_expires_at": session["expires_at"],
        }
    else:
        token_id, tokens = await auth._issue_tokens(
            conn,
            services,
            user_id=user_id,
            device_id=attempt["device_id"],
            at_ms=at,
            next_refresh=raw_refresh,
        )
        state["success"] = {
            "server_seq": snapshot["server_seq"] if snapshot else await repo.latest_seq(conn),
            "server_hlc": (
                snapshot["server_hlc"]
                if snapshot
                else (await repo.server_hlc_snapshot(conn)).to_wire()
            ),
            "results": results,
        }
        # 合并完成后不再保存本机原始内容。
        state.pop("ops", None)
        await conn.execute(
            "UPDATE reauth_attempts SET token_id = ?, state_json = ? WHERE attempt_id = ?",
            (token_id, encode(state), attempt["attempt_id"]),
        )
    return {
        "user": auth._user_out(row),
        "workspaces": await auth.list_workspaces(conn, user_id),
        "tokens": tokens,
        **state["success"],
    }


def _rejection(exc):
    return AppError("reauth_invalid_op", details={"code": exc.code})


async def _merge(conn, services, attempt, row, state, choices):
    if attempt["token_id"]:
        scope = await permission_epoch(conn, row["user_id"])
        if any(ws not in scope for ws in state.get("committed_workspaces", [])):
            raise AppError("workspace_access_revoked")
        if choices is not None and state.get("resolved_choices") != choices:
            raise AppError("reauth_request_reused")
        return 200, await _success(
            conn, services, attempt, row, state, list(state.get("discarded") or [])
        ), []
    uid = row["user_id"]
    device = attempt["device_id"]
    at = now_ms()
    ops = [Op.from_wire(op) for op in state["ops"]]
    scope = await permission_epoch(conn, uid)
    base_seq = state["base_seq"]
    latest = await repo.latest_seq(conn)
    if ops and base_seq is not None and base_seq > latest:
        raise AppError("reauth_future_base")
    baseline = None
    if base_seq is not None:
        baseline = await one(
            conn,
            "SELECT permission_epoch FROM reauth_pull_baselines WHERE user_id = ? AND seq = ?",
            (uid, base_seq),
        )
    base_scope = json.loads(baseline[0]) if baseline else {}
    grouped = defaultdict(list)
    receipts = {}
    for op in ops:
        known = await one(
            conn,
            "SELECT * FROM reauth_op_receipts WHERE user_id = ? AND device_id = ? AND op_id = ?",
            (uid, device, op.op_id),
        )
        fingerprint = digest(op.to_wire(with_seq=False))
        if known:
            if known["fingerprint"] != fingerprint:
                raise AppError("reauth_request_reused")
            receipt = json.loads(known["receipt_json"])
            if op.workspace_id not in scope and receipt["status"] != "discarded":
                raise AppError("workspace_access_revoked")
            receipts[op.op_id] = receipt
            continue
        if op.workspace_id in scope:
            existing = await one(conn, "SELECT * FROM op_log WHERE op_id = ?", (op.op_id,))
            if existing:
                if digest(repo.row_to_op(existing).to_wire(with_seq=False)) != fingerprint:
                    raise AppError("reauth_invalid_op")
                receipts[op.op_id] = {
                    "op_id": op.op_id,
                    "status": "duplicate",
                    "seq": existing["seq"],
                }
                continue
        grouped[op.workspace_id].append(op)
    conflicts = []
    histories = {}
    for ws, pending in grouped.items():
        current = scope.get(ws)
        first = min(pending, key=lambda op: op.key)
        bootstrap = (
            not current
            and first.entity_type == "workspace"
            and first.field == "__created"
            and not await one(conn, "SELECT 1 FROM workspaces WHERE workspace_id = ?", (ws,))
        )
        history = await repo.load_ops(conn, workspace_id=ws) if current else []
        histories[ws] = history
        trusted = current is not None and list(current) == base_scope.get(ws)
        conflicts.extend(
            compare(
                ws,
                pending,
                history,
                base_seq if trusted else None,
                current[0] if current else None,
                uid,
                bootstrap=bootstrap,
                force_ops=set(state.get("conflicted_ops", [])),
            )
        )
    # 云端回到旧值时，不悄悄撤销曾经要求用户做出的选择。
    by_op = {oid: item for item in conflicts for oid in item.wire["op_ids"]}
    if conflicts and (
        choices is None
        or any(
            not (choice := choices.get(c.wire["id"]))
            or choice[0] != c.wire["version"]
            or (choice[1] == "local" and not c.wire["can_keep_local"])
            for c in conflicts
        )
    ):
        state["conflicted_ops"] = sorted(by_op)
        await conn.execute(
            "UPDATE reauth_attempts SET state_json = ? WHERE attempt_id = ?",
            (encode(state), attempt["attempt_id"]),
        )
        return (
            409,
            {
                "error": error_payload("reauth_conflict"),
                "resolution_token": _restricted(services, attempt),
                "conflicts": [c.wire for c in conflicts],
            },
            [],
        )
    if choices is not None:
        state["resolved_choices"] = choices
    caches = {key: {} for key in ("timelines", "creator", "has_membership", "role_ops", "users")}
    committed = []
    projections = {}
    for ws, history in histories.items():
        projections[ws] = State()
        projections[ws].apply_all(history)
    deleted_via_cloud = set()
    for op in sorted(ops, key=lambda o: o.key):
        if op.op_id in receipts:
            continue
        item = by_op.get(op.op_id)
        local = item is not None and choices[item.wire["id"]][1] == "local"
        projection = projections[op.workspace_id]
        dependency = ref(op)
        dependencies = {
            (op.entity_type, op.entity_id, "__deleted", None),
            ("workspace", op.workspace_id, "__deleted", None),
        }
        if dependency:
            dependencies.add(dependency)
        if (item and not local) or any(
            (op.workspace_id, key[:2]) in deleted_via_cloud for key in dependencies
        ):
            receipts[op.op_id] = {"op_id": op.op_id, "status": "discarded"}
            if (
                op.field == "__created"
                and projection.meta_for(op.entity_type, op.entity_id) is None
            ):
                deleted_via_cloud.add((op.workspace_id, (op.entity_type, op.entity_id)))
            continue
        try:
            if local:
                for rkind, rid, rfield, element in item.revive:
                    key = (rkind, rid, rfield, element)
                    if value(projection, key) == (rfield == "__subtask"):
                        continue
                    override = replace(
                        op,
                        entity_type=rkind,
                        entity_id=rid,
                        field=rfield,
                        operation="add" if element else "set",
                        value=element or False,
                    )
                    committed.append(
                        await _apply(
                            conn,
                            services,
                            uid,
                            override,
                            at,
                            caches,
                            projection,
                            rebase=True,
                        )
                    )
            # 单字段未冲突但时间被云端超过时，仍保证提交有效；相同值无需改写旧操作。
            key = cell(op)
            old = projection.fields.get(key[:3])
            element = (
                projection.collections.get(key[:3], {}).get(key[3]) if key[3] is not None else None
            )
            if old:
                newest = old.key
            elif element:
                newest = max((k for k in (element.add, element.remove) if k), default=None)
            else:
                newest = None
            desired = op.value if op.operation == "set" else op.operation == "add"
            rebase = local or (
                newest is not None and op.key <= newest and value(projection, key) != desired
            )
            applied = await _apply(conn, services, uid, op, at, caches, projection, rebase=rebase)
        except OpRejected as exc:
            raise _rejection(exc) from exc
        committed.append(applied)
        receipt = {
            "op_id": op.op_id,
            "status": "replaced" if rebase else "accepted",
            "seq": applied.seq,
        }
        if rebase:
            receipt["replacement_op_id"] = applied.op_id
        receipts[op.op_id] = receipt
    for op in ops:
        await conn.execute(
            "INSERT OR IGNORE INTO reauth_op_receipts VALUES (?, ?, ?, ?, ?)",
            (
                uid,
                device,
                op.op_id,
                digest(op.to_wire(with_seq=False)),
                encode(receipts[op.op_id]),
            ),
        )
    state["committed_workspaces"] = sorted(
        {o.workspace_id for o in ops if receipts[o.op_id]["status"] != "discarded"}
    )
    result = await _success(
        conn,
        services,
        attempt,
        row,
        state,
        [receipts[o.op_id] for o in ops] + list(state.get("discarded") or []),
    )
    return 200, result, committed


async def _apply(conn, services, uid, op, at, caches, projection, *, rebase):
    # 授权以当前成员缓存为准，再走常规推送的历史授权、绑定和值域检查。
    role = await one(
        conn,
        "SELECT role, removed FROM memberships WHERE user_id = ? AND workspace_id = ?",
        (uid, op.workspace_id),
    )
    if role and (role["removed"] or not _role_allows(role["role"], op, uid)):
        raise OpRejected("forbidden")
    if projection.deleted("workspace", op.workspace_id) or (
        op.field != "__deleted" and projection.deleted(op.entity_type, op.entity_id)
    ):
        raise OpRejected("forbidden")
    if await repo.find_op_seq(conn, op.op_id) is not None and not rebase:
        raise OpRejected("invalid_value")
    dependency = ref(op)
    if dependency and dependency[2] == "__deleted":
        bound = await repo.get_entity_workspace(conn, dependency[0], dependency[1])
        if bound != op.workspace_id or value(projection, dependency) is True:
            raise OpRejected("unknown_list" if dependency[0] == "list" else "invalid_value")
    if rebase:
        hlc = await repo.next_server_hlc(conn, at, workspace_id=op.workspace_id)
        op = replace(
            op,
            op_id=new_id("op", 32),
            physical_ms=hlc.physical_ms,
            counter=hlc.counter,
            node_id=hlc.node_id,
        )
    else:
        op = replace(op)
    await _accept_op(conn, services.settings, uid, op, at, caches)
    await apply_op_index(conn, op)
    projection.apply(op)
    return op


async def _merge_result(services, outcome):
    status, result, committed = outcome
    if committed:
        from app.features.history.usecase import schedule_snapshot_if_due

        for workspace_id in {op.workspace_id for op in committed}:
            schedule_snapshot_if_due(services, workspace_id)
        await _signal_data_change(
            services, result["user"]["user_id"], committed, result["server_seq"]
        )
    return status, result


def _op_rejection(op, payload, services) -> str | None:
    """单条待恢复操作不合法的原因；返回 None 表示可以参与合并。

    这些检查过去会让整批恢复以 400 失败，客户端又无法指出是哪条数据坏了，
    用户只能反复重试同一批操作。现在改为逐条隔离：坏操作以 discarded 回执返回，
    好操作照常合并，用户至少能完成重新登录。
    """
    if op.actor_id != payload.expected_user_id:
        return "actor_mismatch"
    if op.device_id != payload.device_id:
        return "device_mismatch"
    if op.physical_ms > now_ms() + services.settings.hlc_max_future_ms:
        return "hlc_too_far_ahead"
    if op.counter >= 2**31:
        return "counter_out_of_range"
    try:
        if op.field.startswith("__subtask:") and op.entity_type != "task":
            raise OpRejected("unknown_field")
        validate_semantics(op)
        encode(op.value)
    except (OpRejected, TypeError, ValueError):
        return "invalid_value"
    return None


async def start_merge(services, payload):
    if len(payload.ops) > services.settings.max_ops_per_push:
        raise AppError("payload_too_large")
    ops = [p.to_op() for p in payload.ops]
    ids = {op.op_id for op in ops}
    if len(ids) != len(ops):
        raise AppError("reauth_invalid_op")
    kept = []
    discarded = []
    for op in ops:
        reason = _op_rejection(op, payload, services)
        if reason is None:
            kept.append(op)
        else:
            discarded.append({"op_id": op.op_id, "status": "discarded", "reason": reason})
    row = await _credential(services, payload)
    initial = {
        "base_seq": payload.base_seq,
        "ops": [o.to_wire(with_seq=False) for o in kept],
        "discarded": discarded,
    }

    async def txn(conn):
        attempt = await _attempt(conn, services, payload, row, "merge", digest(initial), initial)
        return await _merge(conn, services, attempt, row, json.loads(attempt["state_json"]), None)

    return await _merge_result(services, await services.writer.submit(txn))


async def resolve(services, payload):
    choices = {c.id: [c.version, c.choice] for c in payload.choices}
    if len(choices) != len(payload.choices):
        raise AppError("invalid_request")

    async def txn(conn):
        attempt, row = await _from_token(conn, services, payload.resolution_token, "merge")
        return await _merge(
            conn, services, attempt, row, json.loads(attempt["state_json"]), choices
        )

    return await _merge_result(services, await services.writer.submit(txn))
