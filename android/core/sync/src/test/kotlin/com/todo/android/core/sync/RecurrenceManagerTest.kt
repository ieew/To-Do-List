package com.todo.android.core.sync

import com.todo.android.core.data.repository.WallClock
import com.todo.android.core.data.schedule.CandidateRecord
import com.todo.android.core.data.schedule.RecurrenceCandidateStore
import com.todo.android.core.domain.DeviceKeyProbe
import com.todo.android.core.domain.ExecutorKind
import com.todo.android.core.domain.PlanExecutor
import com.todo.android.core.domain.PlanStatus
import com.todo.android.core.domain.RecurrencePlan
import com.todo.android.core.domain.RecurrenceErrorCodes
import com.todo.android.core.network.ApiResult
import com.todo.android.core.network.JsonConverterFactory
import com.todo.android.core.network.api.DeviceApi
import com.todo.android.core.network.api.RecurrenceApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit

/**
 * 重演计划仓库的 HTTP 契约（真实 MockWebServer，不是 mock 掉网络层）。
 *
 * Keystore 在单测环境不可用，因此签名器用 fake：签名字节是假的，
 * 但「登记公钥 → 挑战 → 签名 → 换取证明 → 带证明提交」的顺序与头部都真实走 HTTP。
 */
class RecurrenceManagerTest {
    private val json = Json { ignoreUnknownKeys = false; encodeDefaults = true }
    private val server = MockWebServer()

    /** 离线候选结果的落点（local_prefs 的 fake），断言「冲突留草稿」。 */
    private val candidates = FakeCandidateStore()

    /** 模板来源（协议 19.4）的 fake：默认没有模板，模板用例自己设。 */
    private val templates = FakeTemplateSource()

    /** 本机时钟：手动轮的候选参考时刻。 */
    private var clockMs = 1_800_000_000_000L

    @Before
    fun setUp() {
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun retrofit(): Retrofit = Retrofit.Builder()
        .baseUrl(server.url("/"))
        .client(OkHttpClient.Builder().build())
        .addConverterFactory(JsonConverterFactory(json))
        .build()

    private fun manager(signer: DeviceSigner): RecurrenceManager {
        val retrofit = retrofit()
        return RecurrenceManager(
            api = retrofit.create(RecurrenceApi::class.java),
            deviceApi = retrofit.create(DeviceApi::class.java),
            templates = templates,
            candidates = candidates,
            signer = signer,
            clock = WallClock { clockMs },
            json = json,
        )
    }

    /** 内联来源的定义：一个任务 + 一个清单步骤，任务带相对时间。 */
    private fun inlineDefinition(): JsonObject = Json.parseToJsonElement(
        """
        {"schema_version":1,"root_id":"n0","nodes":[
          {"node_id":"n0","parent_node_id":null,"kind":"task","title":"设备维护",
           "fields":{"due_at":{"kind":"relative","offset_seconds":86400}}},
          {"node_id":"n1","parent_node_id":"n0","kind":"checklist","text":"断电","done":false,"order":1}
        ]}
        """.trimIndent(),
    ).jsonObject

    /** 设备执行的重演计划；默认 inline 来源，候选直接用计划里的定义展开。 */
    private fun devicePlan(
        planId: String = "plan-1",
        sourceKind: String = "inline",
        sourceId: String? = null,
        definition: JsonObject? = inlineDefinition(),
    ): RecurrencePlan = RecurrencePlan(
        planId = planId,
        workspaceId = "ws-1",
        name = "设备维护",
        status = PlanStatus.ACTIVE,
        statusReason = null,
        executor = PlanExecutor(ExecutorKind.DEVICE, "dev-1", 1),
        pendingExecutor = null,
        countLimit = null,
        countUsed = 0,
        runCount = 0,
        nextDueAtMs = 1_800_000_000_000L,
        trigger = "cron",
        cron = "0 9 * * *",
        timezone = "Asia/Shanghai",
        mountTaskId = null,
        sourceKind = sourceKind,
        revision = 1,
        skipIfRunning = false,
        pausedAtMs = null,
        resumedAtMs = null,
        untilAt = null,
        sourceId = sourceId,
        definition = definition,
    )

    /** 证明链路（登记公钥 → 挑战 → 换取证明）的三个响应。 */
    private fun enqueueProof() {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","public_key":"${"1a".repeat(32)}","updated_at_ms":1}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","nonce":"nonce-1234567890","expires_at_ms":1800000000000}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","proof_token":"proof-abc","expires_at_ms":1800000600000}"""),
        )
    }

    /** 取第 [index] 次轮次提交（从 1 开始，跳过证明链路的三个请求）。 */
    private fun runBody(index: Int = 1): String {
        repeat(2 + index) { server.takeRequest() }
        return server.takeRequest().body.readUtf8()
    }

    @Test
    fun `设备提交带上本地展开的候选与 id_map`() = runBlocking {
        enqueueProof()
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"plan_id":"plan-1","run_id":"run-1","root_task_id":"cand-1","created":true,"status":"submitted"}""",
            ),
        )

        val result = manager(FakeSigner()).submitDeviceManualRun("ws-1", devicePlan(), "dev-1")

        assertTrue(result is ApiResult.Success)
        val body = runBody()
        // 协议 19.7：设备离线候选与 ID 映射随轮次一起提交。
        assertTrue("请求体必须带 candidates", body.contains("\"candidates\""))
        assertTrue("请求体必须带 id_map", body.contains("\"id_map\""))
        // inline 来源没有模板修订，字段为 null（服务端按「没有候选修订」处理）。
        assertTrue(body.contains("\"candidate_revision\":null"))
        // 相对时间已经在本地换算成绝对时间：不再出现 offset_seconds。
        assertTrue("相对时间必须已换算", body.contains("\"kind\":\"absolute\""))
        assertTrue("不能再提交 relative", !body.contains("\"offset_seconds\""))
        // 每个节点都映射到本地候选 ID。
        assertTrue(body.contains("\"n0\":\"cand-"))
        assertTrue(body.contains("\"n1\":\"cand-"))
        // 提交成功后本地记录为「已提交」。
        val record = candidates.saved["plan-1"]
        assertEquals(CandidateRecord.RESULT_SUBMITTED, record?.result)
        assertEquals(2, record?.nodeCount)
    }

    @Test
    fun `模板来源带 candidate_revision 并在 revision_conflict 后重试一次`() = runBlocking {
        templates.definition = inlineDefinition()
        templates.revision = 4
        enqueueProof()
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"error":{"code":"revision_conflict","message":"模板已被其他设备修改","retryable":false}}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"plan_id":"plan-1","run_id":"run-2","root_task_id":"cand-1","created":true,"status":"submitted"}""",
            ),
        )

        val plan = devicePlan(sourceKind = "template", sourceId = "tpl-1", definition = null)
        val result = manager(FakeSigner()).submitDeviceManualRun("ws-1", plan, "dev-1")

        assertTrue("重新取模板后应成功", result is ApiResult.Success)
        // 首次展开 + 冲突后重新展开，各取一次模板。
        assertEquals(2, templates.calls)
        val retryBody = runBody(2)
        assertTrue("模板来源必须带当前 revision", retryBody.contains("\"candidate_revision\":4"))
        val record = candidates.saved["plan-1"]
        assertEquals(CandidateRecord.RESULT_SUBMITTED, record?.result)
        assertTrue("记录里要能看出重试过", record?.retried == true)
    }

    @Test
    fun `candidate_conflict 保存草稿且不自动重试`() = runBlocking {
        enqueueProof()
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"error":{"code":"candidate_conflict","message":"离线候选 ID 冲突或已被占用","retryable":false}}""",
            ),
        )

        val result = manager(FakeSigner()).submitDeviceManualRun("ws-1", devicePlan(), "dev-1")

        assertTrue(result is ApiResult.Failure)
        assertEquals(
            RecurrenceErrorCodes.CANDIDATE_CONFLICT,
            (result as ApiResult.Failure).failure.code,
        )
        // 只提交一次：同一份 ID 自动重试一定还是冲突。
        assertEquals(4, server.requestCount)
        assertEquals("inline 来源不该去取模板", 0, templates.calls)
        val record = candidates.saved["plan-1"]
        assertEquals(CandidateRecord.RESULT_CANDIDATE_CONFLICT, record?.result)
        assertTrue("冲突必须留下草稿", record?.draft != null)
        assertTrue("草稿是候选文档", record?.draft!!.contains("\"nodes\""))
        assertTrue(record.isDraft)
    }

    private class FakeTemplateSource : TemplateSource {
        var definition: JsonObject? = null
        var revision: Int = 1
        var calls: Int = 0

        override suspend fun loadTemplate(
            workspaceId: String,
            templateId: String,
        ): ApiResult<TemplateSnapshot> {
            calls += 1
            return ApiResult.Success(TemplateSnapshot(templateId, revision, definition))
        }
    }

    private class FakeCandidateStore : RecurrenceCandidateStore {
        val saved = HashMap<String, CandidateRecord>()

        override suspend fun load(workspaceId: String): Map<String, CandidateRecord> = saved.toMap()

        override fun observe(workspaceId: String): Flow<Map<String, CandidateRecord>> =
            flowOf(saved.toMap())

        override suspend fun save(workspaceId: String, record: CandidateRecord) {
            saved[record.planId] = record
        }

        override suspend fun clear(workspaceId: String, planId: String) {
            saved.remove(planId)
        }
    }

    private class FakeSigner(
        private val probe: DeviceKeyProbe = DeviceKeyProbe.SUPPORTED,
        private val publicKey: String? = "1a".repeat(32),
        private val signature: String? = "2b".repeat(64),
    ) : DeviceSigner {
        val messages = mutableListOf<String>()

        override suspend fun ensureKey(): DeviceKeyProbe = probe

        override suspend fun publicKeyHex(): String? = publicKey

        override suspend fun signHex(message: String): String? {
            messages += message
            return signature
        }
    }

    @Test
    fun `计划列表按服务端字段解析为领域模型`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {"workspace_id":"ws-1","plans":[
                  {"plan":{
                     "plan_id":"plan-1","workspace_id":"ws-1","name":"耗材检查",
                     "source_kind":"inline","source_id":null,"list_id":"list-1",
                     "mount_task_id":null,"trigger":"cron","cron":"0 9 * * 1",
                     "timezone":"Asia/Shanghai","count_limit":5.0,"until_at":null,
                     "skip_if_running":false,"definition":{"nodes":[]},
                     "executor_kind":"device","executor_id":"dev-1","revision":2},
                   "status":"paused","status_reason":"用户暂停",
                   "executor_kind":"device","executor_id":"dev-1","executor_epoch":3,
                   "next_due_ms":null,"count_used":2,"runs":2,
                   "paused_at_ms":1700000000000,"resumed_at_ms":null,
                   "pending_executor_kind":null,"pending_executor_id":null}]}
                """.trimIndent(),
            ),
        )

        val result = manager(FakeSigner()).loadPlans("ws-1")

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/v1/recurrence/plans?workspace_id=ws-1", request.path)

        val plans = (result as ApiResult.Success).value
        assertEquals(1, plans.size)
        val plan = plans.first()
        assertEquals("plan-1", plan.planId)
        assertEquals("耗材检查", plan.name)
        assertEquals(PlanStatus.PAUSED, plan.status)
        assertEquals("用户暂停", plan.statusReason)
        assertEquals(ExecutorKind.DEVICE, plan.executor.kind)
        assertEquals("dev-1", plan.executor.id)
        assertEquals(3, plan.executor.epoch)
        assertEquals(5, plan.countLimit)
        assertEquals(2, plan.countUsed)
        assertEquals(3, plan.remainingQuota)
        assertEquals("0 9 * * 1", plan.cron)
        assertEquals(2, plan.revision)
        assertTrue(plan.isCron)
    }

    @Test
    fun `工作区批量请求一次取回并按计划分组`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {"workspace_id":"ws-1","requests":{
                  "plan-1":[
                    {"request_id":"req-b","plan_id":"plan-1","workspace_id":"ws-1",
                     "requested_by":"user-1","trigger_key":"manual:2","status":"pending",
                     "created_at_ms":200,"handled_at_ms":null,"run_id":null},
                    {"request_id":"req-a","plan_id":"plan-1","workspace_id":"ws-1",
                     "requested_by":"user-1","trigger_key":"manual:1","status":"pending",
                     "created_at_ms":100,"handled_at_ms":null,"run_id":null}],
                  "plan-2":[
                    {"request_id":"req-c","plan_id":"plan-2","workspace_id":"ws-1",
                     "requested_by":"user-2","trigger_key":"manual:3","status":"pending",
                     "created_at_ms":300,"handled_at_ms":null,"run_id":null}]}}
                """.trimIndent(),
            ),
        )

        val result = manager(FakeSigner()).loadWorkspaceRequests("ws-1")

        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/v1/recurrence/requests?workspace_id=ws-1&include_handled=false", request.path)

        val grouped = (result as ApiResult.Success).value
        assertEquals(setOf("plan-1", "plan-2"), grouped.keys)
        // 组内按创建时间升序：服务端顺序不保证，界面顺序必须稳定。
        assertEquals(listOf("req-a", "req-b"), grouped.getValue("plan-1").map { it.requestId })
        assertEquals("plan-2", grouped.getValue("plan-2").single().planId)
    }

    @Test
    fun `暂停恢复与额度追加走专用命令端点`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"plan_id":"plan-1","status":"paused"}"""))
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"plan_id":"plan-1","status":"active","next_due_ms":1800000000000}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"plan_id":"plan-1","count_limit":8,"status":"active"}"""),
        )
        val manager = manager(FakeSigner())

        manager.pause("ws-1", "plan-1")
        val pause = server.takeRequest()
        assertEquals("/v1/recurrence/plans/plan-1/status", pause.path)
        assertEquals("POST", pause.method)
        assertTrue(pause.body.readUtf8().contains("\"action\":\"pause\""))

        manager.resume("ws-1", "plan-1")
        val resume = server.takeRequest()
        assertEquals("/v1/recurrence/plans/plan-1/status", resume.path)
        assertTrue(resume.body.readUtf8().contains("\"action\":\"resume\""))

        val quota = manager.addQuota("ws-1", "plan-1", 3, resume = true)
        val quotaRequest = server.takeRequest()
        assertEquals("/v1/recurrence/plans/plan-1/quota", quotaRequest.path)
        val quotaBody = quotaRequest.body.readUtf8()
        assertTrue(quotaBody.contains("\"extra\":3"))
        assertTrue(quotaBody.contains("\"resume\":true"))
        assertEquals(8, (quota as ApiResult.Success).value.countLimit)
    }

    @Test
    fun `手动请求一轮带 request_id 且只触发一次`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"plan_id":"plan-1","run_id":"run-1","root_task_id":"task-1",
                   "created":true,"status":"submitted","count_used":1,"next_due_ms":null}""",
            ),
        )
        val manager = manager(FakeSigner())

        val result = manager.requestRun("ws-1", "plan-1", requestId = "req-fixed")

        val request = server.takeRequest()
        assertEquals("/v1/recurrence/plans/plan-1/run", request.path)
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"request_id\":\"req-fixed\""))
        val outcome = (result as ApiResult.Success).value
        assertTrue(outcome is ManualRunOutcome.Submitted)
        assertEquals("task-1", (outcome as ManualRunOutcome.Submitted).run.rootTaskId)
    }

    @Test
    fun `执行方是另一台设备时请求排队，不带设备证明`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"plan_id":"plan-1","request_id":"req-queued","queued":true,
                   "status":"pending","message":"执行方不在线时会等待处理"}""",
            ),
        )
        val manager = manager(FakeSigner())

        val result = manager.requestRun("ws-1", "plan-1", requestId = "req-queued")

        val request = server.takeRequest()
        assertEquals("/v1/recurrence/plans/plan-1/run", request.path)
        // 排队不是「执行方提交轮次」，不需要设备持有证明。
        assertNull(request.headers["X-Device-Proof"])
        val outcome = (result as ApiResult.Success).value
        assertTrue(outcome is ManualRunOutcome.Queued)
        assertEquals("req-queued", (outcome as ManualRunOutcome.Queued).requestId)
        assertEquals("pending", outcome.status)
        assertEquals("执行方不在线时会等待处理", outcome.message)
    }

    @Test
    fun `列出与取消手动请求`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"plan_id":"plan-1","requests":[
                     {"request_id":"req-2","plan_id":"plan-1","workspace_id":"ws-1",
                      "requested_by":"user-1","trigger_key":"req:req-2","status":"pending",
                      "created_at_ms":2000,"handled_at_ms":null},
                     {"request_id":"req-1","plan_id":"plan-1","workspace_id":"ws-1",
                      "requested_by":"user-1","trigger_key":"req:req-1","status":"pending",
                      "created_at_ms":1000,"handled_at_ms":null}]}""",
            ),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"request_id":"req-1","status":"cancelled","cancelled":true}"""),
        )
        val manager = manager(FakeSigner())

        val listed = manager.loadRequests("ws-1", "plan-1")
        val listRequest = server.takeRequest()
        assertEquals(
            "/v1/recurrence/plans/plan-1/requests?workspace_id=ws-1&include_handled=false",
            listRequest.path,
        )
        val requests = (listed as ApiResult.Success).value
        // 服务端按 created_at_ms 升序返回；manager 再排序保证稳定。
        assertEquals(listOf("req-1", "req-2"), requests.map { it.requestId })
        assertTrue(requests.all { it.pending })

        val cancelled = manager.cancelRequest("ws-1", "plan-1", "req-1")
        val cancelRequest = server.takeRequest()
        assertEquals(
            "/v1/recurrence/plans/plan-1/requests/req-1?workspace_id=ws-1",
            cancelRequest.path,
        )
        assertEquals(true, (cancelled as ApiResult.Success).value)
    }

    @Test
    fun `执行方交接按 request confirm abort 提交目标主体`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"plan_id":"plan-1","status":"transferring"}"""))
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(
                    """{"plan_id":"plan-1","status":"active","executor_kind":"device",
                       "executor_id":"dev-1","executor_epoch":4}""",
                ),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"plan_id":"plan-1","status":"active"}"""))
        val manager = manager(FakeSigner())

        manager.setExecutor("ws-1", "plan-1", "request", ExecutorKind.DEVICE, "dev-1")
        val requestCall = server.takeRequest()
        assertEquals("/v1/recurrence/plans/plan-1/executor", requestCall.path)
        val requestBody = requestCall.body.readUtf8()
        assertTrue(requestBody.contains("\"action\":\"request\""))
        assertTrue(requestBody.contains("\"executor_kind\":\"device\""))
        assertTrue(requestBody.contains("\"executor_id\":\"dev-1\""))

        val confirm = manager.setExecutor("ws-1", "plan-1", "confirm", ExecutorKind.DEVICE, "dev-1")
        server.takeRequest()
        assertEquals(4, (confirm as ApiResult.Success).value.executorEpoch)

        manager.setExecutor("ws-1", "plan-1", "abort", ExecutorKind.SERVER)
        val abort = server.takeRequest()
        assertTrue(abort.body.readUtf8().contains("\"action\":\"abort\""))
    }

    @Test
    fun `设备提交轮次先换证明再带 X-Device-Proof`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","public_key":"${"1a".repeat(32)}","updated_at_ms":1}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","nonce":"nonce-1234567890","expires_at_ms":1800000000000}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","proof_token":"proof-abc","expires_at_ms":1800000600000}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"plan_id":"plan-1","run_id":"run-9","root_task_id":"task-9",
                   "created":true,"status":"submitted"}""",
            ),
        )
        val signer = FakeSigner()
        val manager = manager(signer)

        val result = manager.submitDeviceManualRun("ws-1", devicePlan(), "dev-1")

        val keyCall = server.takeRequest()
        assertEquals("/v1/devices/key", keyCall.path)
        assertTrue(keyCall.body.readUtf8().contains("\"public_key\":\"${"1a".repeat(32)}\""))

        val challengeCall = server.takeRequest()
        assertEquals("/v1/devices/challenge", challengeCall.path)

        val proveCall = server.takeRequest()
        assertEquals("/v1/devices/prove", proveCall.path)
        val proveBody = proveCall.body.readUtf8()
        assertTrue(proveBody.contains("\"nonce\":\"nonce-1234567890\""))
        // 签名的原文必须严格是 `{device_id}:{nonce}`。
        assertEquals(listOf("dev-1:nonce-1234567890"), signer.messages)

        val runCall = server.takeRequest()
        assertEquals("/v1/recurrence/plans/plan-1/runs", runCall.path)
        assertEquals("proof-abc", runCall.getHeader("X-Device-Proof"))
        val runBody = runCall.body.readUtf8()
        assertTrue(runBody.contains("\"trigger_kind\":\"manual\""))
        // 协议 19.7 约定：手动触发的幂等键前缀是 `manual:`。
        assertTrue(runBody.contains("\"trigger_key\":\"manual:"))
        assertEquals("task-9", (result as ApiResult.Success).value.rootTaskId)
    }

    @Test
    fun `定时提交使用 cron 与 sched 幂等键`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","public_key":"${"1a".repeat(32)}","updated_at_ms":1}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","nonce":"nonce-abcdefghij","expires_at_ms":1800000000000}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","proof_token":"proof-cron","expires_at_ms":1800000600000}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"plan_id":"plan-1","run_id":"run-10","root_task_id":"task-10",
                   "created":true,"status":"submitted","count_used":2,
                   "next_due_ms":1800086400000}""",
            ),
        )
        val manager = manager(FakeSigner())

        val result = manager.submitScheduledRun("ws-1", devicePlan(), "dev-1", "sched:1800000000000", 1_800_000_000_000L)

        server.takeRequest()
        server.takeRequest()
        server.takeRequest()
        val runCall = server.takeRequest()
        assertEquals("proof-cron", runCall.getHeader("X-Device-Proof"))
        val body = runCall.body.readUtf8()
        assertTrue(body.contains("\"trigger_kind\":\"cron\""))
        assertTrue(body.contains("\"trigger_key\":\"sched:1800000000000\""))

        val ack = (result as ApiResult.Success).value
        assertTrue(ack.created)
        assertEquals(1800086400000L, ack.nextDueAtMs)
        assertEquals(2, ack.countUsed)
    }

    @Test
    fun `证明在有效期内被复用不重复换取`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","public_key":"${"1a".repeat(32)}","updated_at_ms":1}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","nonce":"nonce-1234567890","expires_at_ms":1800000000000}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","proof_token":"proof-abc","expires_at_ms":1800000600000}"""),
        )
        val manager = manager(FakeSigner())

        val first = manager.ensureProofToken("dev-1")
        val second = manager.ensureProofToken("dev-1")

        assertEquals("proof-abc", (first as ApiResult.Success).value)
        assertEquals("proof-abc", (second as ApiResult.Success).value)
        // 首次共 3 个请求；第二次命中缓存，队列里不应该再多出请求。
        assertEquals("/v1/devices/key", server.takeRequest().path)
        assertEquals("/v1/devices/challenge", server.takeRequest().path)
        assertEquals("/v1/devices/prove", server.takeRequest().path)
        assertNull(server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS))
    }

    @Test
    fun `低版本设备不发任何请求直接降级`() = runBlocking {
        val manager = manager(FakeSigner(probe = DeviceKeyProbe.UNSUPPORTED))

        val result = manager.submitDeviceManualRun("ws-1", devicePlan(), "dev-1")

        val failure = (result as ApiResult.Failure).failure
        assertEquals(RecurrenceErrorCodes.DEVICE_EXECUTION_UNAVAILABLE, failure.code)
        assertTrue(failure.message.contains("无法生成设备密钥"))
        assertTrue(!failure.retryable)
        assertNull(server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS))
    }

    @Test
    fun `网络失败后重试复用同一 trigger_key`() = runBlocking {
        // 证明链先成功一次，随后两次提交：第一次 500（可重试），第二次成功。
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","public_key":"${"1a".repeat(32)}","updated_at_ms":1}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","nonce":"nonce-1234567890","expires_at_ms":1800000000000}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","proof_token":"proof-abc","expires_at_ms":1800000600000}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(500)
                .setBody("""{"error":{"code":"internal_error","message":"boom","retryable":true}}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"plan_id":"plan-1","run_id":"run-1","root_task_id":"task-1",
                   "created":true,"status":"submitted"}""",
            ),
        )
        val manager = manager(FakeSigner())

        val first = manager.submitDeviceManualRun("ws-1", devicePlan(), "dev-1")
        val second = manager.submitDeviceManualRun("ws-1", devicePlan(), "dev-1")

        assertTrue(first is ApiResult.Failure)
        assertTrue(second is ApiResult.Success)

        // 跳过证明链的三个请求，比较两次提交的 trigger_key。
        repeat(3) { server.takeRequest() }
        val firstKey = keyOf(server.takeRequest().body.readUtf8())
        val secondKey = keyOf(server.takeRequest().body.readUtf8())
        assertEquals("网络失败后重试必须是同一次请求", firstKey, secondKey)
    }

    @Test
    fun `计划业务拒绝保留服务端错误码供界面翻译`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"error":{"code":"plan_exhausted","message":"计划额度已用尽","retryable":false}}""",
            ),
        )

        val result = manager(FakeSigner()).requestRun("ws-1", "plan-1", requestId = "req-1")

        val failure = (result as ApiResult.Failure).failure
        assertEquals(RecurrenceErrorCodes.PLAN_EXHAUSTED, failure.code)
        assertTrue(!failure.retryable)
    }

    @Test
    fun `公钥登记被清时会重新登记再换证明`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","public_key":"${"1a".repeat(32)}","updated_at_ms":1}"""),
        )
        // 第一次挑战报 device_key_missing：本地必须把「已登记」标记复位。
        server.enqueue(
            MockResponse().setResponseCode(409)
                .setBody("""{"error":{"code":"device_key_missing","message":"未登记公钥","retryable":false}}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","public_key":"${"1a".repeat(32)}","updated_at_ms":2}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","nonce":"nonce-abcdefghij","expires_at_ms":1800000000000}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","proof_token":"proof-new","expires_at_ms":1800000600000}"""),
        )
        val manager = manager(FakeSigner())

        val first = manager.ensureProofToken("dev-1")
        val second = manager.ensureProofToken("dev-1")

        assertEquals(RecurrenceErrorCodes.DEVICE_KEY_MISSING, (first as ApiResult.Failure).failure.code)
        assertEquals("proof-new", (second as ApiResult.Success).value)

        assertEquals("/v1/devices/key", server.takeRequest().path)
        assertEquals("/v1/devices/challenge", server.takeRequest().path)
        // 关键：第二次又来一次登记，而不是继续拿旧标记去挑战。
        assertEquals("/v1/devices/key", server.takeRequest().path)
        assertEquals("/v1/devices/challenge", server.takeRequest().path)
        assertEquals("/v1/devices/prove", server.takeRequest().path)
    }

    @Test
    fun `证明被拒后丢弃缓存并重新换取`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","public_key":"${"1a".repeat(32)}","updated_at_ms":1}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","nonce":"nonce-1234567890","expires_at_ms":1800000000000}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","proof_token":"proof-old","expires_at_ms":1800000600000}"""),
        )
        // 第一次提交被判定证明无效。
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"error":{"code":"invalid_signature","message":"签名无效","retryable":false}}"""),
        )
        // 第二次提交必须重新挑战并换到新证明。
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","nonce":"nonce-0987654321","expires_at_ms":1800000000000}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"device_id":"dev-1","proof_token":"proof-new","expires_at_ms":1800000600000}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"plan_id":"plan-1","run_id":"run-2","root_task_id":"task-2","created":true,"status":"submitted"}"""),
        )
        val manager = manager(FakeSigner())

        val rejected = manager.submitDeviceRun("ws-1", devicePlan(), "dev-1", "manual:fixed", triggerKind = "manual", referenceMs = 1_800_000_000_000L)
        val accepted = manager.submitDeviceRun("ws-1", devicePlan(), "dev-1", "manual:fixed", triggerKind = "manual", referenceMs = 1_800_000_000_000L)

        assertEquals(RecurrenceErrorCodes.INVALID_SIGNATURE, (rejected as ApiResult.Failure).failure.code)
        assertTrue(accepted is ApiResult.Success)

        assertEquals("/v1/devices/key", server.takeRequest().path)
        assertEquals("/v1/devices/challenge", server.takeRequest().path)
        assertEquals("/v1/devices/prove", server.takeRequest().path)
        val firstRun = server.takeRequest()
        assertEquals("/v1/recurrence/plans/plan-1/runs", firstRun.path)
        assertEquals("proof-old", firstRun.getHeader("X-Device-Proof"))
        // 重新走挑战与换取，并用新证明提交。
        assertEquals("/v1/devices/challenge", server.takeRequest().path)
        assertEquals("/v1/devices/prove", server.takeRequest().path)
        val secondRun = server.takeRequest()
        assertEquals("proof-new", secondRun.getHeader("X-Device-Proof"))
    }

    private fun keyOf(body: String): String =
        Regex("\"trigger_key\":\"([^\"]+)\"").find(body)?.groupValues?.get(1).orEmpty()
}
