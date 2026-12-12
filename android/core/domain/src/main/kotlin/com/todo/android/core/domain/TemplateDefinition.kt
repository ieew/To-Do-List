package com.todo.android.core.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 模板定义（`definition`）的本地解析（纯函数，便于单测）。
 *
 * 服务端 `validate_definition` 是权威校验器：这里只把 `definition` 解成
 * 「可展示、可勾选跳过」的节点列表，任何结构问题都退化成空列表 —— 界面仍然
 * 允许直接实例化（由服务端报 `invalid_template`），不会因为本地解析失败而禁用入口。
 *
 * 定义结构（协议 19.4）：
 * ```json
 * {
 *   "schema_version": 1,
 *   "root_id": "n0",
 *   "nodes": [
 *     {"node_id": "n0", "parent_node_id": null, "kind": "task", "title": "耗材检查"},
 *     {"node_id": "n1", "parent_node_id": "n0", "kind": "checklist", "text": "打印清单"}
 *   ]
 * }
 * ```
 */
object TemplateDefinitionParser {
    /** 与服务端一致的深度上限：超过这个深度的定义本来就会被拒。 */
    private const val MAX_DEPTH = 20

    /**
     * 解析节点；父先子后排序，`depth` 由父引用推出。
     *
     * 父引用指向不存在的节点时按「顶层节点」处理（服务端会拒绝这种定义，
     * 但界面仍要能把它列出来让用户看到问题）。解析不出任何节点时返回空列表。
     */
    fun parse(definition: JsonObject?): List<TemplateNode> {
        val rawNodes = (definition?.get("nodes") as? JsonArray) ?: return emptyList()
        val parsed = LinkedHashMap<String, Raw>()
        rawNodes.forEachIndexed { index, element ->
            val raw = element as? JsonObject ?: return@forEachIndexed
            val nodeId = raw.string("node_id")?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
            if (parsed.containsKey(nodeId)) return@forEachIndexed
            parsed[nodeId] = Raw(
                nodeId = nodeId,
                parentNodeId = raw.string("parent_node_id"),
                kind = raw.string("kind") ?: "task",
                title = raw.string("title") ?: raw.string("text").orEmpty(),
                order = index,
                branchEnabled = raw["branch_enabled"] != JsonPrimitive(false),
            )
        }
        if (parsed.isEmpty()) return emptyList()

        // 深度沿父链计数；父引用成环时按已访问集合截断，绝不无限递归。
        val depth = HashMap<String, Int>(parsed.size)
        for (nodeId in parsed.keys) {
            var current = parsed[nodeId]?.parentNodeId
            val seen = HashSet<String>()
            seen.add(nodeId)
            var value = 0
            while (current != null && seen.add(current)) {
                value++
                current = parsed[current]?.parentNodeId
            }
            depth[nodeId] = value.coerceAtMost(MAX_DEPTH)
        }

        return parsed.values
            .map { raw ->
                TemplateNode(
                    nodeId = raw.nodeId,
                    parentNodeId = raw.parentNodeId?.takeIf { it in parsed },
                    kind = raw.kind,
                    title = raw.title,
                    depth = depth[raw.nodeId] ?: 0,
                    branchEnabled = raw.branchEnabled,
                )
            }
            .sortedWith(compareBy({ depth[it.nodeId] ?: 0 }, { parsed.getValue(it.nodeId).order }))
    }

    /** 定义里声明的根节点 ID；缺失或不在节点集合里时回退到「没有父节点的第一个节点」。 */
    fun rootId(definition: JsonObject?, nodes: List<TemplateNode>): String? {
        val declared = definition?.string("root_id")?.takeIf { id -> nodes.any { it.nodeId == id } }
        return declared ?: nodes.firstOrNull { it.isRoot }?.nodeId
    }

    /** 可展示的标题：清单步骤用 `text`，任务用 `title`；都缺时给占位文案。 */
    fun labelOf(node: TemplateNode): String =
        node.title.takeIf { it.isNotBlank() } ?: if (node.isTask) "未命名任务" else "未命名步骤"

    /** 模板节点总数（列表页的「N 个节点」摘要）。 */
    fun nodeSummary(nodes: List<TemplateNode>): String {
        val tasks = nodes.count { it.isTask }
        val steps = nodes.size - tasks
        return buildString {
            append("$tasks 个任务")
            if (steps > 0) {
                append(" · ")
                append("$steps 个步骤")
            }
        }
    }

    private data class Raw(
        val nodeId: String,
        val parentNodeId: String?,
        val kind: String,
        val title: String,
        val order: Int,
        val branchEnabled: Boolean,
    )

    /** 只接受字符串字面量：数字/布尔/对象在 `title` 位置上是无效定义。 */
    private fun JsonObject.string(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return if (primitive.isString) primitive.content else null
    }
}
