package com.todo.android.core.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设备离线候选的本地展开（纯函数）。
 *
 * 覆盖：单根与父先子后顺序、相对时间换算、`unset` / `absolute` 处理、
 * id_map 唯一性、多根与环、父缺失、超 200 节点、超深、内联与快照来源的修订传递。
 */
class RecurrenceCandidateTest {

    private val json = Json { ignoreUnknownKeys = false }

    /** 固定的本轮触发时刻：2026-12-11T09:00:00Z。 */
    private val referenceMs = 1_796_979_600_000L

    private fun definition(text: String): JsonObject = json.parseToJsonElement(text).jsonObject

    /** 确定性本地 ID：cand-1、cand-2 …，保证断言稳定。 */
    private fun sequentialIds(): Pair<() -> String, MutableList<String>> {
        var index = 0
        val issued = ArrayList<String>()
        val factory = {
            index += 1
            "cand-$index".also { issued += it }
        }
        return factory to issued
    }

    private fun ready(result: CandidateBuildResult): RecurrenceCandidate {
        assertTrue("期望展开成功，实际是 $result", result is CandidateBuildResult.Ready)
        return (result as CandidateBuildResult.Ready).candidate
    }

    private fun error(result: CandidateBuildResult): CandidateError {
        assertTrue("期望展开失败，实际是 $result", result is CandidateBuildResult.Invalid)
        return (result as CandidateBuildResult.Invalid).error
    }

    /** 统一的构建入口：本轮触发时刻固定，本地 ID 默认是确定性序列。 */
    private fun build(
        definition: JsonObject?,
        revision: Int = 0,
        newLocalId: () -> String = { "cand-auto-${++idSeq}" },
    ): CandidateBuildResult = RecurrenceCandidateBuilder.build(definition, referenceMs, revision, newLocalId)

    private var idSeq = 0

    @Test
    fun `单根父子结构按父先子后展开并生成 id_map`() {
        val def = definition(
            """
            {"schema_version":1,"root_id":"n0","nodes":[
              {"node_id":"n1","parent_node_id":"n0","kind":"checklist","text":"断电","done":false,"order":1},
              {"node_id":"n0","parent_node_id":null,"kind":"task","title":"设备维护","branch_enabled":true},
              {"node_id":"n2","parent_node_id":"n0","kind":"checklist","text":"上电","done":false,"order":2}
            ]}
            """.trimIndent(),
        )
        val (factory, issued) = sequentialIds()

        val candidate = ready(build(def, revision = 7, newLocalId = factory))

        val nodes = candidate.document["nodes"]!!.jsonArray.map { it.jsonObject }
        assertEquals("根节点必须排在最前", "n0", nodes.first()["node_id"]!!.jsonPrimitive.content)
        assertEquals(listOf("n0", "n1", "n2"), nodes.map { it["node_id"]!!.jsonPrimitive.content })
        assertEquals("n0", candidate.document["root_id"]!!.jsonPrimitive.content)
        assertEquals(1, candidate.document["schema_version"]!!.jsonPrimitive.content.toInt())
        assertEquals(3, candidate.nodeCount)
        assertEquals(7, candidate.revision)
        assertEquals(referenceMs, candidate.referenceMs)

        // 父先子后：ID 按展开顺序发号，根节点拿第一个。
        assertEquals(listOf("cand-1", "cand-2", "cand-3"), issued)
        assertEquals(mapOf("n0" to "cand-1", "n1" to "cand-2", "n2" to "cand-3"), candidate.idMap)
        assertEquals("id_map 的键必须与节点一一对应", nodes.size, candidate.idMap.size)
    }

    @Test
    fun `相对时间以触发时刻为基准换算成 RFC 3339`() {
        val def = definition(
            """
            {"schema_version":1,"root_id":"n0","nodes":[
              {"node_id":"n0","parent_node_id":null,"kind":"task","title":"设备维护",
               "fields":{
                 "due_at":{"kind":"relative","offset_seconds":172800},
                 "start_at":{"kind":"relative","offset_seconds":-3600},
                 "remind_at":{"kind":"absolute","value":"2026-12-20T09:00:00+08:00"},
                 "notes":"带正文的备注"
               }}
            ]}
            """.trimIndent(),
        )

        val candidate = ready(build(def))
        val fields = candidate.document["nodes"]!!.jsonArray[0].jsonObject["fields"]!!.jsonObject

        // referenceMs = 2026-12-11T09:00:00Z；+2 天 = 2026-12-13T09:00:00Z。
        assertEquals("absolute", fields["due_at"]!!.jsonObject["kind"]!!.jsonPrimitive.content)
        assertEquals("2026-12-13T09:00:00Z", fields["due_at"]!!.jsonObject["value"]!!.jsonPrimitive.content)
        assertEquals("2026-12-11T08:00:00Z", fields["start_at"]!!.jsonObject["value"]!!.jsonPrimitive.content)
        // absolute 原样保留：不改写 value 也不改成其它 kind。
        assertEquals("2026-12-20T09:00:00+08:00", fields["remind_at"]!!.jsonObject["value"]!!.jsonPrimitive.content)
        // 非时间字段原样保留。
        assertEquals("带正文的备注", fields["notes"]!!.jsonPrimitive.content)
    }

    @Test
    fun `unset 的时间字段不输出`() {
        val def = definition(
            """
            {"schema_version":1,"root_id":"n0","nodes":[
              {"node_id":"n0","parent_node_id":null,"kind":"task","title":"设备维护",
               "fields":{"due_at":{"kind":"unset"},"priority":2}}
            ]}
            """.trimIndent(),
        )

        val candidate = ready(build(def))
        val fields = candidate.document["nodes"]!!.jsonArray[0].jsonObject["fields"]!!.jsonObject

        assertNull("unset 不能变成 null 字段", fields["due_at"])
        assertEquals(2, fields["priority"]!!.jsonPrimitive.content.toInt())

        // 所有字段都是 unset 时，整个 fields 也不再输出（服务端读到空对象与缺字段等价，这里保持最小化）。
        val onlyUnset = definition(
            """
            {"schema_version":1,"root_id":"n0","nodes":[
              {"node_id":"n0","parent_node_id":null,"kind":"task","title":"设备维护",
               "fields":{"due_at":{"kind":"unset"}}}
            ]}
            """.trimIndent(),
        )
        val stripped = ready(build(onlyUnset))
        assertNull(stripped.document["nodes"]!!.jsonArray[0].jsonObject["fields"])
    }

    @Test
    fun `内联与快照来源直接使用计划定义且不带模板修订`() {
        val def = definition(
            """
            {"schema_version":1,"root_id":"n0","nodes":[
              {"node_id":"n0","parent_node_id":null,"kind":"task","title":"内联计划"}
            ]}
            """.trimIndent(),
        )

        // 内联 / 快照来源：definition 就在计划里，revision 传 0（不参与模板修订校验）。
        val inline = ready(build(def, revision = 0))
        assertEquals(0, inline.revision)
        assertEquals("内联计划", inline.document["nodes"]!!.jsonArray[0].jsonObject["title"]!!.jsonPrimitive.content)

        // 模板来源：同一份定义，但必须带上模板当前修订，供服务端比对。
        val template = ready(build(def, revision = 12))
        assertEquals(12, template.revision)
        assertEquals(inline.document, template.document)
    }

    @Test
    fun `多根定义返回可识别错误`() {
        val def = definition(
            """
            {"schema_version":1,"root_id":"n0","nodes":[
              {"node_id":"n0","parent_node_id":null,"kind":"task","title":"根一"},
              {"node_id":"n1","parent_node_id":null,"kind":"task","title":"根二"}
            ]}
            """.trimIndent(),
        )

        assertEquals(CandidateError.MultipleRoots, error(build(def)))
    }

    @Test
    fun `成环定义返回可识别错误而不是死循环`() {
        val def = definition(
            """
            {"schema_version":1,"root_id":"n0","nodes":[
              {"node_id":"n0","parent_node_id":"n1","kind":"task","title":"甲"},
              {"node_id":"n1","parent_node_id":"n0","kind":"task","title":"乙"}
            ]}
            """.trimIndent(),
        )

        assertEquals(CandidateError.Cycle, error(build(def)))
    }

    @Test
    fun `父节点缺失返回可识别错误`() {
        val def = definition(
            """
            {"schema_version":1,"root_id":"n0","nodes":[
              {"node_id":"n0","parent_node_id":null,"kind":"task","title":"根"},
              {"node_id":"n1","parent_node_id":"n9","kind":"checklist","text":"孤儿","done":false,"order":1}
            ]}
            """.trimIndent(),
        )

        assertEquals(CandidateError.MissingParent, error(build(def)))
    }

    @Test
    fun `超过 200 个节点直接拒绝`() {
        val nodes = (0 until 201).joinToString(",") { index ->
            val parent = if (index == 0) "null" else "\"n0\""
            """{"node_id":"n$index","parent_node_id":$parent,"kind":"task","title":"任务$index"}"""
        }
        val def = definition("""{"schema_version":1,"root_id":"n0","nodes":[$nodes]}""")

        assertEquals(CandidateError.TooManyNodes, error(build(def)))
    }

    @Test
    fun `恰好 200 个节点可以展开`() {
        val nodes = (0 until 200).joinToString(",") { index ->
            val parent = if (index == 0) "null" else "\"n0\""
            """{"node_id":"n$index","parent_node_id":$parent,"kind":"task","title":"任务$index"}"""
        }
        val def = definition("""{"schema_version":1,"root_id":"n0","nodes":[$nodes]}""")

        val candidate = ready(build(def))
        assertEquals(200, candidate.nodeCount)
        assertEquals(200, candidate.idMap.size)
        assertEquals(
            "id_map 的值必须互不重复",
            200,
            candidate.idMap.values.toSet().size,
        )
    }

    @Test
    fun `超过 20 层深度拒绝`() {
        val nodes = (0..20).joinToString(",") { index ->
            val parent = if (index == 0) "null" else "\"n${index - 1}\""
            """{"node_id":"n$index","parent_node_id":$parent,"kind":"task","title":"层级$index"}"""
        }
        val def = definition("""{"schema_version":1,"root_id":"n0","nodes":[$nodes]}""")

        assertEquals(CandidateError.TooDeep, error(build(def)))
    }

    @Test
    fun `本地 ID 重复时拒绝而不是提交冲突映射`() {
        val def = definition(
            """
            {"schema_version":1,"root_id":"n0","nodes":[
              {"node_id":"n0","parent_node_id":null,"kind":"task","title":"根"},
              {"node_id":"n1","parent_node_id":"n0","kind":"checklist","text":"步骤","done":false,"order":1}
            ]}
            """.trimIndent(),
        )

        val result = build(def, newLocalId = { "cand-same" })
        assertEquals(CandidateError.DuplicateLocalId, error(result))
    }

    @Test
    fun `未知任务字段与非法时间写法都被拦下`() {
        val unknownField = definition(
            """
            {"schema_version":1,"root_id":"n0","nodes":[
              {"node_id":"n0","parent_node_id":null,"kind":"task","title":"根","fields":{"mystery":1}}
            ]}
            """.trimIndent(),
        )
        assertEquals(
            CandidateError.UnknownField,
            error(build(unknownField)),
        )

        val badTime = definition(
            """
            {"schema_version":1,"root_id":"n0","nodes":[
              {"node_id":"n0","parent_node_id":null,"kind":"task","title":"根",
               "fields":{"due_at":{"kind":"relative","offset_seconds":"两天"}}}
            ]}
            """.trimIndent(),
        )
        assertEquals(
            CandidateError.InvalidTime,
            error(build(badTime)),
        )
    }

    @Test
    fun `缺少定义或版本不支持时返回对应错误`() {
        assertEquals(
            CandidateError.MissingDefinition,
            error(build(null)),
        )

        val futureVersion = definition("""{"schema_version":2,"root_id":"n0","nodes":[]}""")
        assertEquals(
            CandidateError.UnsupportedSchema,
            error(build(futureVersion)),
        )
    }

    @Test
    fun `声明的根节点与实际根不一致时拒绝`() {
        val def = definition(
            """
            {"schema_version":1,"root_id":"n1","nodes":[
              {"node_id":"n0","parent_node_id":null,"kind":"task","title":"根"}
            ]}
            """.trimIndent(),
        )

        assertEquals(CandidateError.RootMismatch, error(build(def)))
    }

    @Test
    fun `RFC 3339 换算为 UTC 秒精度`() {
        assertEquals("2026-12-11T09:00:00Z", RecurrenceCandidateBuilder.rfc3339Utc(referenceMs))
        assertEquals("1970-01-01T00:00:00Z", RecurrenceCandidateBuilder.rfc3339Utc(0L))
        // 节点 JSON 里不出现本地时区偏移，避免设备时区影响服务端解析。
        val def = definition(
            """
            {"schema_version":1,"root_id":"n0","nodes":[
              {"node_id":"n0","parent_node_id":null,"kind":"task","title":"根",
               "fields":{"due_at":{"kind":"relative","offset_seconds":0}}}
            ]}
            """.trimIndent(),
        )
        val candidate = ready(build(def))
        val value = candidate.document["nodes"]!!.jsonArray[0].jsonObject["fields"]!!
            .jsonObject["due_at"]!!.jsonObject["value"]!!.jsonPrimitive.content
        assertEquals("2026-12-11T09:00:00Z", value)
        assertTrue("不得带时区偏移", value.endsWith("Z"))
        // 节点顺序与定义里的书写顺序无关（这里只有一个节点），断言 JsonArray 可用。
        assertTrue(candidate.document["nodes"] is JsonArray)
    }
}
