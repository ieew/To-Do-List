package com.todo.android.feature.tasks

import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

internal data class TemplateEditorNode(val data: JsonObject) {
    val id: String get() = data.text("node_id").orEmpty()
    val parentId: String? get() = data.text("parent_node_id")
    val isTask: Boolean get() = data.text("kind") == "task"
    val name: String get() = data.text(if (isTask) "title" else "text").orEmpty()
    val fields: JsonObject get() = data["fields"] as? JsonObject ?: JsonObject(emptyMap())
    val enabled: Boolean get() = (data["branch_enabled"] as? JsonPrimitive)?.booleanOrNull != false
    val done: Boolean get() = (data["done"] as? JsonPrimitive)?.booleanOrNull == true
    val tags: List<String>
        get() = (data["tag_ids"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
    val order: Double
        get() = ((if (isTask) fields["branch_order"] else data["order"]) as? JsonPrimitive)?.doubleOrNull ?: 0.0

    fun set(field: String, value: JsonElement) = TemplateEditorNode(JsonObject(data + (field to value)))

    fun setField(field: String, value: JsonElement) = set("fields", JsonObject(fields + (field to value)))

    fun rename(title: String) = set(if (isTask) "title" else "text", JsonPrimitive(title))

    fun reorder(order: Number) =
        if (isTask) setField("branch_order", JsonPrimitive(order)) else set("order", JsonPrimitive(order))

    companion object {
        fun create(parentId: String?, task: Boolean, id: String = UUID.randomUUID().toString()) =
            TemplateEditorNode(buildJsonObject {
                put("node_id", id)
                put("parent_node_id", parentId?.let(::JsonPrimitive) ?: JsonNull)
                put("kind", if (task) "task" else "checklist")
                put(if (task) "title" else "text", "")
            })
    }
}

internal data class EditorNodeRow(val node: TemplateEditorNode, val depth: Int)

internal data class TemplateEditorModel(
    val rootId: String,
    val nodes: List<TemplateEditorNode>,
) {
    fun children(parentId: String?): List<TemplateEditorNode> =
        nodes.filter { it.parentId == parentId }
            .sortedWith(compareBy({ it.order }, { it.isTask }, { it.id }))

    fun rows(parentId: String? = null, depth: Int = 0): List<EditorNodeRow> =
        children(parentId).flatMap { node ->
            listOf(EditorNodeRow(node, depth)) + if (node.isTask) rows(node.id, depth + 1) else emptyList()
        }

    fun subtree(id: String): Set<String> = rows(id).mapTo(mutableSetOf(id)) { it.node.id }

    fun add(parentId: String, task: Boolean): Pair<TemplateEditorModel, String> {
        val node = TemplateEditorNode.create(parentId, task).reorder((children(parentId).lastOrNull()?.order ?: -1.0) + 1)
        return copy(nodes = nodes + node) to node.id
    }

    fun replace(node: TemplateEditorNode): TemplateEditorModel =
        copy(nodes = nodes.map { if (it.id == node.id) node else it })

    fun remove(id: String): TemplateEditorModel {
        if (id == rootId) return this
        val removed = subtree(id)
        return copy(nodes = nodes.filterNot { it.id in removed })
    }

    fun move(id: String, parentId: String, position: Int? = null): TemplateEditorModel {
        val child = nodes.firstOrNull { it.id == id && it.parentId != null } ?: return this
        if (parentId in subtree(id) || nodes.none { it.id == parentId && it.isTask }) return this
        val siblings = children(parentId).filterNot { it.id == id }.toMutableList()
        siblings.add(position ?: siblings.size, child.set("parent_node_id", JsonPrimitive(parentId)))
        val positioned = siblings.mapIndexed { index, node -> node.reorder(index) }.associateBy { it.id }
        return copy(nodes = nodes.map { positioned[it.id] ?: it })
    }

    fun definition(): JsonObject = buildJsonObject {
        put("schema_version", 1)
        put("root_id", rootId)
        put("nodes", JsonArray(rows().map { it.node.data }))
    }

    fun validation(name: String): String? = when {
        name.isBlank() -> "请输入模板名称"
        nodes.size > 200 -> "模板最多可包含 200 个节点"
        rows().any { it.depth >= 20 } -> "模板最多可包含 20 层"
        nodes.any { it.name.isBlank() } -> "请填写所有任务和清单步骤的名称"
        nodes.any { node ->
            listOf("start_at", "due_at", "remind_at").any { field ->
                val value = node.fields[field] as? JsonObject
                when (value?.text("kind")) {
                    "absolute" -> value.text("value").isNullOrBlank()
                    "relative" -> (value["offset_seconds"] as? JsonPrimitive)?.intOrNull == null
                    else -> false
                }
            }
        } -> "请补齐节点的日期或时间偏移"
        else -> null
    }

    companion object {
        fun empty() = TemplateEditorModel("root", listOf(TemplateEditorNode.create(null, true, "root")))

        fun read(definition: JsonObject?): TemplateEditorModel? {
            if (definition == null || (definition["schema_version"] as? JsonPrimitive)?.intOrNull != 1) return null
            val rawNodes = definition["nodes"] as? JsonArray ?: return null
            val nodes = rawNodes.map { TemplateEditorNode(it as? JsonObject ?: return null) }
            if (nodes.any { it.id.isBlank() || it.data.text("kind") !in setOf("task", "checklist") }) return null
            if (nodes.map { it.id }.toSet().size != nodes.size) return null
            val root = nodes.singleOrNull { it.parentId == null && it.isTask } ?: return null
            if (definition.text("root_id")?.let { it != root.id } == true) return null
            val model = TemplateEditorModel(root.id, nodes)
            return model.takeIf { it.rows().size == nodes.size }
        }
    }
}

internal fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
