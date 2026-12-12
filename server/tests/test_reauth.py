from tests.conftest import auth, make_op, pull_ops, push_ops, register_user, task_create_ops


async def setup(client):
    account = await register_user(client)
    uid = account["user"]["user_id"]
    ws = account["default_workspace_id"]
    token = account["tokens"]["access_token"]
    ops = task_create_ops(
        workspace_id=ws, task_id="task-reauth", list_id=f"{ws}-today", actor_id=uid
    )
    pushed = await push_ops(client, token, ops)
    assert all(item["status"] == "accepted" for item in pushed.json()["results"])
    pulled = await pull_ops(client, token, limit=500)
    credentials = {
        "username": "alice",
        "password": "password123",
        "expected_user_id": uid,
        "device_id": "win-test",
        "request_id": "recover-123",
    }
    return credentials, pulled.json()["next_seq"], ws, token


def edit(uid, ws, op_id, field, value, *, counter=0):
    return make_op(
        op_id=op_id,
        workspace_id=ws,
        entity_type="task",
        entity_id="task-reauth",
        actor_id=uid,
        field=field,
        value=value,
        counter=counter,
    )


async def test_conflict_resolution_rechecks_only_changed_fields_and_replays(client):
    credentials, base, ws, normal = await setup(client)
    uid = credentials["expected_user_id"]
    local = [
        edit(uid, ws, "local-title", "title", "local"),
        edit(uid, ws, "local-notes", "notes", "local notes"),
        edit(uid, ws, "local-priority", "priority", "high"),
    ]
    await push_ops(
        client,
        normal,
        [
            edit(uid, ws, "cloud-title", "title", "cloud"),
            edit(uid, ws, "cloud-notes", "notes", "cloud notes"),
        ],
    )
    initial = await client.post(
        "/v1/auth/reauth", json={**credentials, "base_seq": base, "ops": local}
    )
    assert initial.status_code == 409, initial.text
    body = initial.json()
    restricted = body["resolution_token"]
    assert (await client.get("/v1/auth/me", headers=auth(restricted))).status_code == 401
    conflicts = {c["field"]: c for c in body["conflicts"]}
    assert set(conflicts) == {"title", "notes"}
    choices = [
        {
            "id": c["id"],
            "version": c["version"],
            "choice": "local" if field == "title" else "cloud",
        }
        for field, c in conflicts.items()
    ]
    assert (
        await client.post(
            "/v1/auth/reauth/resolve",
            json={"resolution_token": restricted, "choices": choices[:1]},
        )
    ).status_code == 409
    await push_ops(
        client, normal, [edit(uid, ws, "cloud-title-latest", "title", "latest", counter=10)]
    )
    payload = {"resolution_token": restricted, "choices": choices}
    stale = await client.post("/v1/auth/reauth/resolve", json=payload)
    assert stale.status_code == 409, stale.text
    newer = {c["field"]: c for c in stale.json()["conflicts"]}
    assert newer["title"]["version"] != conflicts["title"]["version"]
    assert newer["notes"]["version"] == conflicts["notes"]["version"]
    for choice in choices:
        if choice["id"] == newer["title"]["id"]:
            choice["version"] = newer["title"]["version"]
    result = await client.post("/v1/auth/reauth/resolve", json=payload)
    assert result.status_code == 200, result.text
    assert [r["status"] for r in result.json()["results"]] == ["replaced", "discarded", "accepted"]
    replay = await client.post("/v1/auth/reauth/resolve", json=payload)
    assert replay.json()["results"] == result.json()["results"]
    assert replay.json()["tokens"]["refresh_token"] == result.json()["tokens"]["refresh_token"]
    restarted = await client.post(
        "/v1/auth/reauth",
        json={
            **credentials,
            "request_id": "restart-after-resolution",
            "base_seq": base,
            "ops": local,
        },
    )
    assert restarted.status_code == 200, restarted.text
    assert restarted.json()["results"] == result.json()["results"]
    history = (await pull_ops(client, normal, since_seq=base)).json()["ops"]
    assert not {"local-title", "local-notes"} & {o["op_id"] for o in history}
    assert sum(o["op_id"] == result.json()["results"][0]["replacement_op_id"] for o in history) == 1


async def test_nonconflicting_offline_edits_resume_and_replay_across_attempts(client):
    credentials, base, ws, normal = await setup(client)
    uid = credentials["expected_user_id"]
    cloud = edit(uid, ws, "independent-cloud", "notes", "cloud notes")
    assert (await push_ops(client, normal, [cloud])).json()["results"][0]["status"] == "accepted"
    local = edit(uid, ws, "independent-local", "title", "offline title")
    payload = {**credentials, "base_seq": base, "ops": [local]}
    recovered = await client.post("/v1/auth/reauth", json=payload)
    assert recovered.status_code == 200, recovered.text
    result = recovered.json()
    assert [row["status"] for row in result["results"]] == ["accepted"]
    fresh_attempt = await client.post(
        "/v1/auth/reauth", json={**payload, "request_id": "restart-456"}
    )
    assert fresh_attempt.status_code == 200, fresh_attempt.text
    assert fresh_attempt.json()["results"] == result["results"]
    changes = (await pull_ops(client, result["tokens"]["access_token"], since_seq=base)).json()[
        "ops"
    ]
    assert [(row["op_id"], row["value"]) for row in changes] == [
        ("independent-cloud", "cloud notes"),
        ("independent-local", "offline title"),
    ]


async def test_failed_operation_rolls_back_batch_and_formal_session(client):
    credentials, base, ws, normal = await setup(client)
    uid = credentials["expected_user_id"]
    local = [
        edit(uid, ws, "valid-rollback", "title", "would be written"),
        edit(uid, ws, "invalid-list", "list_id", "missing-list", counter=20),
    ]
    response = await client.post(
        "/v1/auth/reauth", json={**credentials, "base_seq": base, "ops": local}
    )
    assert response.status_code == 400, response.text
    assert (await pull_ops(client, normal, since_seq=base)).json()["ops"] == []
    sessions = await client.get("/v1/auth/sessions", headers=auth(normal))
    assert len(sessions.json()["sessions"]) == 1


async def test_cloud_is_fixed_and_requires_all_pages(client):
    credentials, _, ws, normal = await setup(client)
    uid = credentials["expected_user_id"]
    response = await client.post("/v1/auth/reauth/cloud", json={**credentials, "limit": 1})
    assert response.status_code == 200, response.text
    first = response.json()
    assert first["has_more"]
    snapshot = {"snapshot_token": first["snapshot_token"]}
    early = await client.post("/v1/auth/reauth/cloud/activate", json=snapshot)
    assert early.status_code == 409
    await push_ops(client, normal, [edit(uid, ws, "after-snapshot", "title", "later")])
    page = first
    while page["has_more"]:
        response = await client.post(
            "/v1/auth/reauth/cloud", json={**snapshot, "after_seq": page["next_after_seq"]}
        )
        assert response.status_code == 200, response.text
        page = response.json()
        assert page["server_seq"] == first["server_seq"]
        assert all(
            op["seq"] <= first["server_seq"] and op["op_id"] != "after-snapshot"
            for op in page["ops"]
        )
    activated = await client.post("/v1/auth/reauth/cloud/activate", json=snapshot)
    assert activated.status_code == 200, activated.text
    assert activated.json()["server_seq"] == first["server_seq"]
    assert activated.json()["results"] == []
    replay = await client.post("/v1/auth/reauth/cloud/activate", json=snapshot)
    assert replay.json()["tokens"]["refresh_token"] == activated.json()["tokens"]["refresh_token"]


async def test_cloud_scope_drift_and_disabled_merge_do_not_leak_values(client):
    credentials, base, ws, normal = await setup(client)
    uid = credentials["expected_user_id"]
    first = (await client.post("/v1/auth/reauth/cloud", json={**credentials, "limit": 1})).json()
    services = client.app.state.services

    async def remove_access(conn):
        await conn.execute(
            "UPDATE memberships SET removed = 1 WHERE workspace_id = ? AND user_id = ?",
            (ws, uid),
        )

    await services.writer.submit(remove_access)
    snapshot = {"snapshot_token": first["snapshot_token"]}
    page = await client.post(
        "/v1/auth/reauth/cloud", json={**snapshot, "after_seq": first["next_after_seq"]}
    )
    assert page.status_code == 409 and page.json()["error"]["code"] == "reauth_snapshot_stale"
    activated = await client.post("/v1/auth/reauth/cloud/activate", json=snapshot)
    assert activated.status_code == 409
    assert activated.json()["error"]["code"] == "reauth_snapshot_stale"
    op = edit(uid, ws, "revoked-edit", "title", "local text")
    merged = await client.post(
        "/v1/auth/reauth",
        json={**credentials, "request_id": "revoked-test", "base_seq": base, "ops": [op]},
    )
    assert merged.status_code == 409, merged.text
    item = merged.json()["conflicts"][0]
    assert item["reason"] == "permission_denied" and item["can_keep_local"] is False
    assert not {"base_value", "cloud_value", "local_value", "entity_name"} & item.keys()


async def test_cloud_delete_vs_local_edit_requires_a_choice(client):
    credentials, base, ws, normal = await setup(client)
    uid = credentials["expected_user_id"]
    await push_ops(client, normal, [edit(uid, ws, "delete-task", "__deleted", True, counter=20)])
    op = edit(uid, ws, "edit-deleted-task", "title", "keep this")
    response = await client.post(
        "/v1/auth/reauth", json={**credentials, "base_seq": base, "ops": [op]}
    )
    assert response.status_code == 409, response.text
    item = response.json()["conflicts"][0]
    assert item["reason"] == "delete_edit" and item["can_keep_local"] is True
    result = await client.post(
        "/v1/auth/reauth/resolve",
        json={
            "resolution_token": response.json()["resolution_token"],
            "choices": [{"id": item["id"], "version": item["version"], "choice": "local"}],
        },
    )
    assert result.status_code == 200, result.text
    history = (await pull_ops(client, normal, since_seq=base)).json()["ops"]
    assert any(op["field"] == "__deleted" and op["value"] is False for op in history)


async def test_unsafe_bases_and_account_mismatch(client):
    credentials, base, ws, _ = await setup(client)
    uid = credentials["expected_user_id"]
    op = edit(uid, ws, "unknown-base-edit", "title", "unconfirmed")
    response = await client.post(
        "/v1/auth/reauth", json={**credentials, "base_seq": None, "ops": [op]}
    )
    assert response.status_code == 409
    assert response.json()["conflicts"][0]["reason"] == "unknown_base"
    response = await client.post(
        "/v1/auth/reauth",
        json={**credentials, "request_id": "future", "base_seq": base + 200, "ops": [op]},
    )
    assert response.status_code == 400 and response.json()["error"]["code"] == "reauth_future_base"
    response = await client.post(
        "/v1/auth/reauth",
        json={**credentials, "expected_user_id": "other", "base_seq": None, "ops": []},
    )
    assert response.status_code == 401
    response = await client.post(
        "/v1/auth/reauth",
        json={**credentials, "request_id": "empty", "base_seq": None, "ops": []},
    )
    assert response.status_code == 200, response.text
