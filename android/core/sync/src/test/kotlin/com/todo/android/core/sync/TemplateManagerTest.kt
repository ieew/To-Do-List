package com.todo.android.core.sync

import com.todo.android.core.domain.TemplateOverrides
import com.todo.android.core.domain.templateMessage
import com.todo.android.core.network.ApiResult
import com.todo.android.core.network.JsonConverterFactory
import com.todo.android.core.network.api.TemplateApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit

/**
 * 模板仓库的 HTTP 契约（真实 MockWebServer）。
 *
 * 覆盖三件容易出错的约定：列表字段名、实例化请求体（`overrides` 只在非空时提交）、
 * 以及服务端错误码原样透传给界面翻译。
 */
class TemplateManagerTest {
    private val json = Json { ignoreUnknownKeys = false; encodeDefaults = true }
    private val server = MockWebServer()

    @Before
    fun setUp() {
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun manager(): TemplateManager {
        val retrofit = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .client(OkHttpClient.Builder().build())
            .addConverterFactory(JsonConverterFactory(json))
            .build()
        return TemplateManager(
            api = retrofit.create(TemplateApi::class.java),
            json = json,
        )
    }

    private fun templatesBody(): String =
        """
        {"workspace_id":"ws-1","templates":[
          {"id":"tpl-1","name":"耗材检查","revision":3,
           "definition":{"schema_version":1,"root_id":"n0","nodes":[
             {"node_id":"n0","parent_node_id":null,"kind":"task","title":"耗材检查"},
             {"node_id":"n1","parent_node_id":"n0","kind":"task","title":"准备工具"},
             {"node_id":"n2","parent_node_id":"n0","kind":"checklist","text":"打印清单"}]}},
          {"id":"tpl-2","name":"周报","revision":1,
           "definition":{"schema_version":1,"root_id":"r","nodes":[
             {"node_id":"r","parent_node_id":null,"kind":"task","title":"周报"}]}}]}
        """.trimIndent()

    @Test
    fun `列表解析出模板与节点，按服务端顺序`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(templatesBody()))

        val result = manager().loadTemplates("ws-1")

        val request = server.takeRequest()
        assertEquals("/v1/templates?workspace_id=ws-1", request.path)
        val templates = (result as ApiResult.Success).value
        assertEquals(listOf("tpl-1", "tpl-2"), templates.map { it.templateId })
        assertEquals("耗材检查", templates[0].name)
        assertEquals(3, templates[0].revision)
        // 父先子后：根节点在前，子节点带 depth。
        assertEquals(listOf("n0", "n1", "n2"), templates[0].nodes.map { it.nodeId })
        assertEquals(listOf(0, 1, 1), templates[0].nodes.map { it.depth })
        assertEquals(3, templates[0].nodeCount)
    }

    @Test
    fun `实例化提交 command_id 与覆盖项`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"root_task_id":"task-root","created":true,"task_count":2,"template_revision":3}""",
            ),
        )

        val result = manager().instantiate(
            workspaceId = "ws-1",
            templateId = "tpl-1",
            listId = "list-1",
            overrides = TemplateOverrides(
                title = "本月的耗材检查",
                priority = "high",
                skipNodeIds = listOf("n2", "n2"),
            ),
            commandId = "cmd-fixed",
        )

        val request = server.takeRequest()
        assertEquals("/v1/templates/tpl-1/instantiate", request.path)
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"workspace_id\":\"ws-1\""))
        assertTrue(body.contains("\"list_id\":\"list-1\""))
        assertTrue(body.contains("\"command_id\":\"cmd-fixed\""))
        assertTrue(body.contains("\"activate\":true"))
        assertTrue(body.contains("\"title\":\"本月的耗材检查\""))
        assertTrue(body.contains("\"priority\":\"high\""))
        // 去重后只出现一次。
        assertFalse(body.contains("\"skip_node_ids\":[\"n2\",\"n2\"]"))
        assertTrue(body.contains("\"skip_node_ids\":[\"n2\"]"))

        val instantiated = (result as ApiResult.Success).value
        assertEquals("task-root", instantiated.rootTaskId)
        assertEquals(2, instantiated.taskCount)
        assertTrue(instantiated.created)
        assertEquals(3, instantiated.templateRevision)
    }

    @Test
    fun `没有覆盖项时不提交 overrides`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"root_task_id":"task-root","created":true,"task_count":1,"template_revision":1}""",
            ),
        )

        manager().instantiate("ws-1", "tpl-1", "list-1", commandId = "cmd-1")

        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("\"overrides\":null") || !body.contains("\"overrides\":{"))
        assertFalse(body.contains("skip_node_ids"))
    }

    @Test
    fun `服务端错误码原样透传，由界面翻译`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(409).setBody(
                """{"error":{"code":"revision_conflict","message":"模板已被其他设备修改","retryable":false}}""",
            ),
        )

        val result = manager().instantiate("ws-1", "tpl-2", "list-1", commandId = "cmd-2")

        val failure = (result as ApiResult.Failure).failure
        assertEquals("revision_conflict", failure.code)
        assertFalse(failure.retryable)
    }

    @Test
    fun `未选模板时本地直接失败，不发请求`() = runBlocking {
        val result = manager().instantiate("ws-1", "  ", "list-1", commandId = "cmd-3")

        val failure = (result as ApiResult.Failure).failure
        assertEquals("template_not_found", failure.code)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `复制模板提交 workspace_id 与 command_id 并返回副本`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"template_id":"tpl-copy","source_template_id":"tpl-1","created":true,"revision":1}""",
            ),
        )

        val result = manager().copyTemplate("ws-1", "tpl-1", commandId = "cmd-fixed")

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/v1/templates/tpl-1/copy", request.path)
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"workspace_id\":\"ws-1\""))
        assertTrue(body.contains("\"command_id\":\"cmd-fixed\""))

        val copied = (result as ApiResult.Success).value
        assertEquals("tpl-copy", copied.templateId)
        assertEquals("tpl-1", copied.sourceTemplateId)
        assertTrue(copied.created)
        assertEquals(1, copied.revision)
    }

    @Test
    fun `复制模板的名称缺省时不提交自造的名字`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"template_id":"tpl-copy","source_template_id":"tpl-1","created":true,"revision":1}""",
            ),
        )

        manager().copyTemplate("ws-1", "tpl-1", name = "   ", commandId = "cmd-4")

        val body = server.takeRequest().body.readUtf8()
        // 空白名字要当成「没给」：服务端据此生成「原名（副本）」。
        assertTrue(body.contains("\"name\":null") || !body.contains("\"name\":\""))
    }

    @Test
    fun `复制不存在的模板时透传 template_not_found`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(404).setBody(
                """{"error":{"code":"template_not_found","message":"模板不存在","retryable":false}}""",
            ),
        )

        val result = manager().copyTemplate("ws-1", "tpl-missing", commandId = "cmd-5")

        val failure = (result as ApiResult.Failure).failure
        assertEquals("template_not_found", failure.code)
        // 界面据此显示「模板不存在或已被删除」，并禁用重试。
        assertEquals("模板不存在或已被删除", templateMessage(failure.code))
    }
}
