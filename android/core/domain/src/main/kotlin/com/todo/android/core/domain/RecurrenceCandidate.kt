package com.todo.android.core.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 「设备离线候选」的本地展开（协议 19.4 / 19.7）。
 *
 * 指定设备执行的重演计划不再让服务端展开任务树：设备在提交轮次前先在本地把
 * 计划来源的定义展开成本轮的任务树（`candidates`），并给出「模板内 node_id →
 * 本地任务/步骤 ID」的映射（`id_map`）。服务端会用同一套 `validate_definition`
 * 复核结构，采纳候选 ID 生成树，因此重试仍然幂等。
 *
 * 这里的全部逻辑都是纯函数：不读时钟、不碰网络与数据库，`referenceMs`（本轮触发
 * 时刻）与本地 ID 生成器都由调用方显式传入，便于单测与确定性重放。
 *
 * 展开规则（与服务端 `validate_definition` 对齐）：
 * - 恰好一个根节点，父引用必须存在且不成环，深度 ≤ 20、节点数 ≤ 200；
 * - 输出顺序是「父先子后」：先按深度、同深度保持定义里的书写顺序；
 * - 时间三种写法：`unset` 不输出该字段；`absolute` 原样保留；
 *   `relative` 以 [referenceMs] 为基准换算成 RFC 3339（UTC，秒精度）；
 * - 本地 ID 每个节点一个（`cand-<uuid>`），1–64 字符、互不重复。
 */

/** 本地展开后交给服务端的一轮候选树。 */
data class RecurrenceCandidate(
    /** 提交给服务端的 `candidates` 文档：`{"schema_version":1,"root_id":…,"nodes":[…]}`。 */
    val document: JsonObject,
    /** 模板内 `node_id` → 本地任务/步骤 ID，提交时作为 `id_map`。 */
    val idMap: Map<String, String>,
    /** 提交时作为 `candidate_revision`：模板来源为模板当前修订，其他来源为 0。 */
    val revision: Int,
    /** 展开使用的参考时刻（本轮触发时刻，UTC 毫秒）。 */
    val referenceMs: Long,
    /** 节点数量，供界面展示「本轮生成 N 个节点」。 */
    val nodeCount: Int,
) {
    /**
     * 候选文档文本。
     *
     * 只在本地草稿与排障时使用：**不得写入日志**，其中包含任务标题等正文。
     */
    fun documentText(): String = document.toString()
}

/** 本地展开的结果：要么可用，要么是可直接展示的领域错误。 */
sealed class CandidateBuildResult {
    data class Ready(val candidate: RecurrenceCandidate) : CandidateBuildResult()

    data class Invalid(val error: CandidateError) : CandidateBuildResult()
}

/**
 * 本地展开失败的领域错误。
 *
 * 继承 [DomainError.Terminal]：这是「这份定义本机就不该提交」的确定性结论，
 * 原样重试不会成功，必须修改计划来源或等待客户端升级。
 */
sealed class CandidateError(
    code: String,
    message: String,
) : DomainError.Terminal(code, message) {
    /** 计划来源没有可用的定义（模板来源缺少 `definition` 或模板已被删除）。 */
    object MissingDefinition :
        CandidateError("candidate_definition_missing", "计划来源没有可用的任务定义，本机无法生成候选")

    /** 定义版本不受支持（服务端约定 `schema_version = 1`）。 */
    object UnsupportedSchema :
        CandidateError("candidate_schema_unsupported", "任务定义版本不受支持，请升级客户端后重试")

    object EmptyNodes :
        CandidateError("candidate_nodes_empty", "任务定义没有任何节点，无法生成本轮候选")

    object TooManyNodes :
        CandidateError("candidate_too_large", "任务定义节点数超过上限 200，本机不生成候选")

    object TooDeep :
        CandidateError("candidate_too_deep", "任务定义层级超过上限 20 层，本机不生成候选")

    object MultipleRoots :
        CandidateError("candidate_multiple_roots", "任务定义必须恰好有一个根节点，本机不生成候选")

    object RootMismatch :
        CandidateError("candidate_root_mismatch", "任务定义的根节点与声明不一致，本机不生成候选")

    object MissingParent :
        CandidateError("candidate_parent_missing", "任务定义引用了不存在的父节点，本机不生成候选")

    object Cycle :
        CandidateError("candidate_cycle", "任务定义的父子关系成环，本机不生成候选")

    object InvalidNode :
        CandidateError("candidate_node_invalid", "任务定义中存在无法识别的节点，本机不生成候选")

    object UnknownField :
        CandidateError("candidate_field_unknown", "任务节点包含不支持的任务字段，本机不生成候选")

    object InvalidTime :
        CandidateError("candidate_time_invalid", "任务节点的时间写法无法识别，本机不生成候选")

    object InvalidLocalId :
        CandidateError("candidate_local_id_invalid", "本机生成的候选 ID 不合法（需 1–64 字符）")

    object DuplicateLocalId :
        CandidateError("candidate_local_id_duplicate", "本机生成的候选 ID 重复，请重试")
}

/** 单个节点的重写结果（内部使用）。 */
private sealed class NodeRewrite {
    data class Ok(val value: JsonObject) : NodeRewrite()

    data class Invalid(val error: CandidateError) : NodeRewrite()
}

/** 时间字段的解析结果（内部使用）。 */
private sealed class TimeRewrite {
    data class Value(val value: JsonElement) : TimeRewrite()

    /** `unset`：不输出该字段。 */
    object Skipped : TimeRewrite()

    data class Invalid(val error: CandidateError) : TimeRewrite()
}

/**
 * 本地展开器。
 *
 * `referenceMs` 是「本轮触发时刻」：定时轮次用服务端给的 `next_due_ms`，
 * 手动轮次用本机当前时间。相对时间以它为基准换算，保证同一触发点重复展开得到同一棵树。
 */
object RecurrenceCandidateBuilder {
    const val SCHEMA_VERSION = 1

    /** 与服务端 `MAX_NODES` 一致。 */
    const val MAX_NODES = 200

    /** 与服务端 `MAX_DEPTH` 一致。 */
    const val MAX_DEPTH = 20

    /** 服务端要求模板内 `node_id` 为 1–64 字符。 */
    const val NODE_ID_MAX_LENGTH = 64

    /** 服务端要求 `id_map` 的值为 1–64 字符。 */
    const val LOCAL_ID_MAX_LENGTH = 64

    /** 相对偏移的保守上限（100 年），避免换算时整型溢出。 */
    private const val MAX_OFFSET_SECONDS = 100L * 365 * 24 * 60 * 60

    /** 任务节点允许的 `fields` 键，与服务端 `_TASK_FIELDS` 一致。 */
    private val TASK_FIELDS = setOf(
        "notes",
        "priority",
        "start_at",
        "due_at",
        "remind_at",
        "assignee_id",
        "order",
        "branch_order",
    )

    /** 需要解析 `unset / absolute / relative` 的时间字段。 */
    private val TASK_TIME_FIELDS = setOf("start_at", "due_at", "remind_at")

    /**
     * 展开一轮候选。
     *
     * @param definition 计划来源的定义（模板 `definition`、内联或快照定义）
     * @param referenceMs 本轮触发时刻（UTC 毫秒）
     * @param revision `candidate_revision`：模板来源传模板当前修订，其他来源传 0
     * @param newLocalId 本地 ID 生成器（生产用 `cand-<uuid>`，单测注入确定性序列）；
     *   领域层不依赖 UUID/时钟，因此必须由调用方显式提供
     */
    fun build(
        definition: JsonObject?,
        referenceMs: Long,
        revision: Int = 0,
        newLocalId: () -> String,
    ): CandidateBuildResult {
        if (definition == null) return CandidateBuildResult.Invalid(CandidateError.MissingDefinition)

        val schema = (definition["schema_version"] as? JsonPrimitive)?.let { primitive ->
            if (primitive.isString) null else primitive.longOrNull
        }
        if (schema != SCHEMA_VERSION.toLong()) {
            return CandidateBuildResult.Invalid(CandidateError.UnsupportedSchema)
        }

        val rawNodes = definition["nodes"] as? JsonArray
            ?: return CandidateBuildResult.Invalid(CandidateError.EmptyNodes)
        if (rawNodes.isEmpty()) return CandidateBuildResult.Invalid(CandidateError.EmptyNodes)
        if (rawNodes.size > MAX_NODES) {
            return CandidateBuildResult.Invalid(CandidateError.TooManyNodes)
        }

        val nodes = LinkedHashMap<String, JsonObject>(rawNodes.size)
        val parents = LinkedHashMap<String, String?>(rawNodes.size)
        val orderIndex = LinkedHashMap<String, Int>(rawNodes.size)
        for (index in rawNodes.indices) {
            val raw = rawNodes[index] as? JsonObject
                ?: return CandidateBuildResult.Invalid(CandidateError.InvalidNode)
            val nodeId = stringField(raw, "node_id")
                ?: return CandidateBuildResult.Invalid(CandidateError.InvalidNode)
            if (nodeId.isEmpty() || nodeId.length > NODE_ID_MAX_LENGTH) {
                return CandidateBuildResult.Invalid(CandidateError.InvalidNode)
            }
            if (nodes.containsKey(nodeId)) {
                return CandidateBuildResult.Invalid(CandidateError.InvalidNode)
            }
            val parentElement = raw["parent_node_id"]
            val parentId = when {
                parentElement == null || parentElement is JsonNull -> null
                parentElement is JsonPrimitive && parentElement.isString -> parentElement.content
                else -> return CandidateBuildResult.Invalid(CandidateError.InvalidNode)
            }
            val kind = stringField(raw, "kind")
            if (kind != "task" && kind != "checklist") {
                return CandidateBuildResult.Invalid(CandidateError.InvalidNode)
            }
            nodes[nodeId] = raw
            parents[nodeId] = parentId
            orderIndex[nodeId] = index
        }

        val depth = HashMap<String, Int>(nodes.size)
        for (nodeId in nodes.keys) {
            var current: String? = nodeId
            val chain = ArrayList<String>(4)
            while (current != null) {
                val known = depth[current]
                if (known != null) break
                if (chain.contains(current)) {
                    return CandidateBuildResult.Invalid(CandidateError.Cycle)
                }
                chain += current
                val parent = parents[current]
                if (parent != null && !nodes.containsKey(parent)) {
                    return CandidateBuildResult.Invalid(CandidateError.MissingParent)
                }
                current = parent
            }
            val base = current?.let { depth[it] } ?: 0
            chain.asReversed().forEachIndexed { offset, id -> depth[id] = base + offset + 1 }
        }
        if (depth.values.any { it > MAX_DEPTH }) {
            return CandidateBuildResult.Invalid(CandidateError.TooDeep)
        }

        val roots = nodes.keys.filter { parents[it] == null }
        if (roots.size != 1) {
            return CandidateBuildResult.Invalid(CandidateError.MultipleRoots)
        }
        val rootId = roots.first()
        val declaredRoot = stringField(definition, "root_id")
        if (declaredRoot != null && declaredRoot != rootId) {
            return CandidateBuildResult.Invalid(CandidateError.RootMismatch)
        }

        // 父先子后：深度优先、同深度保持定义顺序（与服务端一致）。
        val ordered = nodes.keys.sortedWith(
            compareBy({ depth[it] ?: 0 }, { orderIndex[it] ?: 0 }),
        )

        val idMap = LinkedHashMap<String, String>(ordered.size)
        val usedIds = HashSet<String>(ordered.size * 2)
        for (nodeId in ordered) {
            val localId = newLocalId().trim()
            if (localId.isEmpty() || localId.length > LOCAL_ID_MAX_LENGTH) {
                return CandidateBuildResult.Invalid(CandidateError.InvalidLocalId)
            }
            if (!usedIds.add(localId)) {
                return CandidateBuildResult.Invalid(CandidateError.DuplicateLocalId)
            }
            idMap[nodeId] = localId
        }

        val outNodes = ArrayList<JsonObject>(ordered.size)
        for (nodeId in ordered) {
            when (val rewritten = rewriteNode(nodes.getValue(nodeId), referenceMs)) {
                is NodeRewrite.Invalid -> return CandidateBuildResult.Invalid(rewritten.error)
                is NodeRewrite.Ok -> outNodes += rewritten.value
            }
        }

        val document = buildJsonObject {
            put("schema_version", SCHEMA_VERSION)
            put("root_id", rootId)
            put("nodes", JsonArray(outNodes))
        }
        return CandidateBuildResult.Ready(
            RecurrenceCandidate(
                document = document,
                idMap = idMap,
                revision = revision,
                referenceMs = referenceMs,
                nodeCount = outNodes.size,
            ),
        )
    }

    /** 从 JSON 对象取字符串字段；缺失、非字符串或空串都返回 `null`。 */
    private fun stringField(source: JsonObject, name: String): String? {
        val primitive = source[name] as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    /** 按来源类型解析节点：任务节点改写 `fields` 里的时间，清单步骤原样保留。 */
    private fun rewriteNode(raw: JsonObject, referenceMs: Long): NodeRewrite {
        val kind = stringField(raw, "kind")
        if (kind != "task") return NodeRewrite.Ok(raw)

        val fieldsElement = raw["fields"]
        if (fieldsElement == null || fieldsElement is JsonNull) return NodeRewrite.Ok(raw)
        val fields = fieldsElement as? JsonObject
            ?: return NodeRewrite.Invalid(CandidateError.InvalidNode)

        val resolved = LinkedHashMap<String, JsonElement>(fields.size * 2)
        for ((name, value) in fields) {
            if (name !in TASK_FIELDS) return NodeRewrite.Invalid(CandidateError.UnknownField)
            if (name !in TASK_TIME_FIELDS) {
                resolved[name] = value
                continue
            }
            when (val time = rewriteTime(value, referenceMs)) {
                is TimeRewrite.Invalid -> return NodeRewrite.Invalid(time.error)
                is TimeRewrite.Skipped -> Unit
                is TimeRewrite.Value -> resolved[name] = time.value
            }
        }

        val copy = LinkedHashMap<String, JsonElement>(raw.size + 1)
        copy.putAll(raw)
        if (resolved.isEmpty()) {
            copy.remove("fields")
        } else {
            copy["fields"] = JsonObject(resolved)
        }
        return NodeRewrite.Ok(JsonObject(copy))
    }

    /** `unset` → 跳过；`absolute` → 原样；`relative` → 参考时刻 + 偏移，换算为 RFC 3339。 */
    private fun rewriteTime(element: JsonElement, referenceMs: Long): TimeRewrite {
        val time = element as? JsonObject ?: return TimeRewrite.Invalid(CandidateError.InvalidTime)
        val kind = stringField(time, "kind") ?: return TimeRewrite.Invalid(CandidateError.InvalidTime)
        return when (kind) {
            "unset" -> TimeRewrite.Skipped

            "absolute" -> {
                val value = time["value"] as? JsonPrimitive
                if (value == null || !value.isString || value.content.isBlank()) {
                    TimeRewrite.Invalid(CandidateError.InvalidTime)
                } else {
                    TimeRewrite.Value(time)
                }
            }

            "relative" -> {
                val offsetElement = time["offset_seconds"] as? JsonPrimitive
                    ?: return TimeRewrite.Invalid(CandidateError.InvalidTime)
                // 布尔、字符串、浮点都不能当偏移秒数：服务端同样只接受整数。
                val offset = if (offsetElement.isString) {
                    return TimeRewrite.Invalid(CandidateError.InvalidTime)
                } else {
                    offsetElement.longOrNull
                        ?: return TimeRewrite.Invalid(CandidateError.InvalidTime)
                }
                if (offset > MAX_OFFSET_SECONDS || offset < -MAX_OFFSET_SECONDS) {
                    return TimeRewrite.Invalid(CandidateError.InvalidTime)
                }
                TimeRewrite.Value(
                    buildJsonObject {
                        put("kind", "absolute")
                        put("value", rfc3339Utc(referenceMs + offset * 1000L))
                    },
                )
            }

            else -> TimeRewrite.Invalid(CandidateError.InvalidTime)
        }
    }

    /**
     * 毫秒时间戳 → RFC 3339（UTC，秒精度），例如 `2026-12-11T09:00:00Z`。
     *
     * 领域层不允许 JDK 时间库（架构门禁），这里用 Howard Hinnant 的
     * `civil_from_days` 算法把「自纪元起的天数」换算成公历日期；
     * 输出与设备时区无关，与服务端 `_rfc3339` 的秒级精度一致。
     */
    internal fun rfc3339Utc(epochMs: Long): String {
        val seconds = floorDiv(epochMs, 1_000L)
        val days = floorDiv(seconds, 86_400L)
        val secondOfDay = floorMod(seconds, 86_400L)
        val (year, month, day) = civilFromDays(days)
        return buildString(20) {
            append(pad(year, 4))
            append('-')
            append(pad(month, 2))
            append('-')
            append(pad(day, 2))
            append('T')
            append(pad(secondOfDay / 3_600L, 2))
            append(':')
            append(pad((secondOfDay % 3_600L) / 60L, 2))
            append(':')
            append(pad(secondOfDay % 60L, 2))
            append('Z')
        }
    }

    /** 自 1970-01-01 起的天数 → 公历（年、月、日）。 */
    private fun civilFromDays(days: Long): Triple<Long, Long, Long> {
        val z = days + 719_468L
        val era = (if (z >= 0L) z else z - 146_096L) / 146_097L
        val doe = z - era * 146_097L
        val yoe = (doe - doe / 1_460L + doe / 36_524L - doe / 146_096L) / 365L
        val year = yoe + era * 400L
        val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
        val mp = (5L * doy + 2L) / 153L
        val day = doy - (153L * mp + 2L) / 5L + 1L
        val month = if (mp < 10L) mp + 3L else mp - 9L
        return Triple(if (month <= 2L) year + 1L else year, month, day)
    }

    private fun floorDiv(a: Long, b: Long): Long {
        var quotient = a / b
        if (a % b != 0L && (a < 0L) != (b < 0L)) quotient -= 1L
        return quotient
    }

    private fun floorMod(a: Long, b: Long): Long = a - floorDiv(a, b) * b

    private fun pad(value: Long, width: Int): String {
        val text = value.toString()
        return if (text.length >= width) text else "0".repeat(width - text.length) + text
    }
}
