package com.todo.android.core.network

import com.todo.android.core.network.wire.PullResponse
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * pull 响应的 `groups` 字段：新服务端必须能解析，旧服务端不带该字段也不能解码失败。
 *
 * 旧客户端忽略 `groups` 会逐条安装；新客户端一旦把字段漏进模型，
 * 整组语义就会静默降级，所以这里把两种响应都锁住。
 */
class PullResponseGroupsDecodeTest {
    private val json = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
    }

    @Test
    fun `旧服务端响应没有 groups 时解码为空列表`() {
        val raw = """
            {"ops":[{"op_id":"op-1","workspace_id":"ws-1","entity_type":"task","entity_id":"task-1",
              "actor_id":"u-1","device_id":"dev-1","operation":"set","field":"title","value":"A",
              "hlc":{"physical_ms":1,"counter":0,"node_id":"dev"},
              "source":"human","seq":1}],
             "next_seq":1,"has_more":false,"server_seq":1}
        """.trimIndent()

        val response = json.decodeFromString(PullResponse.serializer(), raw)

        assertEquals(1, response.ops.size)
        assertTrue(response.groups.isEmpty())
    }

    @Test
    fun `原子组边界可以完整解码`() {
        val raw = """
            {"ops":[{"op_id":"op-41","workspace_id":"ws-1","entity_type":"task","entity_id":"task-1",
              "actor_id":"u-1","device_id":"dev-1","operation":"set","field":"title","value":"A",
              "hlc":{"physical_ms":1,"counter":0,"node_id":"dev"},
              "source":"human","seq":41}],
             "next_seq":48,"has_more":false,"server_seq":48,
             "groups":[{"group_id":"promote-step:cmd-1","workspace_id":"ws-1","kind":"task_tree",
               "start_seq":41,"end_seq":48,"op_count":8}]}
        """.trimIndent()

        val response = json.decodeFromString(PullResponse.serializer(), raw)

        val group = response.groups.single()
        assertEquals("promote-step:cmd-1", group.groupId)
        assertEquals("ws-1", group.workspaceId)
        assertEquals("task_tree", group.kind)
        assertEquals(41L, group.startSeq)
        assertEquals(48L, group.endSeq)
        assertEquals(8, group.opCount)
    }
}
