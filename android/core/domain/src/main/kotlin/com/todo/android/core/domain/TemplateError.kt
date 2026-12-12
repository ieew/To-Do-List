package com.todo.android.core.domain

/**
 * 任务模板（`/v1/templates*`）的错误码与界面文案。
 *
 * 约定与 [RecurrenceErrorCodes] 一致：只按服务端 `code` 分支，不解析 `message`；
 * 展示文案集中在这里，界面层不再各拼一套。模板命令走服务端的 Writer，属于普通
 * 业务命令而不是「控制实体」，因此这里只产出可直接展示的中文，不构造异常类型。
 */
object TemplateErrorCodes {
    /** 模板定义结构不合法：节点 ID/父引用/字段值域、或覆盖后没有剩余节点。 */
    const val INVALID_TEMPLATE = "invalid_template"

    /** 模板不存在、已被删除或不属于当前工作区。 */
    const val TEMPLATE_NOT_FOUND = "template_not_found"

    /** 结构编辑带了过期的 `expected_revision`：模板已被别处改过。 */
    const val REVISION_CONFLICT = "revision_conflict"

    /** 模板节点数超过上限（服务端 `template_too_large`）。 */
    const val TEMPLATE_TOO_LARGE = "template_too_large"

    /** 实例化目标清单不存在或不属于当前工作区。 */
    const val UNKNOWN_LIST = "unknown_list"

    /** 触发了请求频率限制（服务端 `request_limit` 或通用 `rate_limited`）。 */
    const val REQUEST_LIMIT = "request_limit"

    /** 通用限流码：与 [REQUEST_LIMIT] 同义，服务端两处都有可能出现。 */
    const val RATE_LIMITED = "rate_limited"
}

/** 模板相关错误码的中文文案；未收录的返回 null，交给通用分类处理。 */
fun templateMessage(code: String): String? = when (code) {
    TemplateErrorCodes.INVALID_TEMPLATE -> "模板结构不合法：请检查节点、字段与覆盖项"
    TemplateErrorCodes.TEMPLATE_NOT_FOUND -> "模板不存在或已被删除"
    TemplateErrorCodes.REVISION_CONFLICT -> "模板已被其他设备修改，请刷新后重试"
    TemplateErrorCodes.TEMPLATE_TOO_LARGE -> "模板节点过多，无法一次性实例化"
    TemplateErrorCodes.UNKNOWN_LIST -> "目标清单不存在或已被删除"
    TemplateErrorCodes.REQUEST_LIMIT,
    TemplateErrorCodes.RATE_LIMITED,
    -> "操作过于频繁，请稍后再试"
    else -> null
}

/**
 * 把服务端错误映射成领域错误。
 *
 * 模板命令是业务命令：能翻译的成功条目按「不可重试的业务拒绝」处理，
 * 其余交给 [DomainError.fromCode] 的通用归类（鉴权、权限、网络、5xx）。
 */
fun templateErrorFor(code: String, fallbackMessage: String? = null): DomainError {
    val mapped = templateMessage(code)
    if (mapped != null) {
        return TemplateRejected(code, mapped)
    }
    return DomainError.fromCode(code, fallbackMessage?.takeIf { it.isNotBlank() } ?: "请求失败（$code）")
}

/**
 * 模板命令的业务拒绝。
 *
 * 继承 [DomainError.Terminal]：服务端明确拒绝时重试同样的请求不会成功，
 * 必须由用户改输入（换标题、刷新模板、换清单）或等限流窗口过去。
 */
class TemplateRejected(
    val serverCode: String,
    message: String,
) : DomainError.Terminal(serverCode, message)

/** 模板定义里的一个任务节点；只要够界面展示与「跳过」勾选用。 */
data class TemplateNode(
    /** 模板内节点 ID，实例化时作为 `skip_node_ids` 的取值。 */
    val nodeId: String,
    val parentNodeId: String?,
    /** `task` 或 `checklist`。 */
    val kind: String,
    /** 任务标题；清单步骤用 `text` 字段回填。 */
    val title: String,
    /** 深度：根为 0，用于界面缩进。 */
    val depth: Int = 0,
    val branchEnabled: Boolean = true,
) {
    val isTask: Boolean get() = kind == "task"

    /** 根节点不能被跳过：跳过它等于没有可实例化的树。 */
    val isRoot: Boolean get() = parentNodeId == null
}

/**
 * 一次实例化的临时调整（对应服务端 `overrides`）。
 *
 * 只作用于这一棵树，不写回模板；字段名与服务端 `InstanceOverrides` 一致。
 */
data class TemplateOverrides(
    val title: String? = null,
    val notes: String? = null,
    val priority: String? = null,
    val skipNodeIds: List<String> = emptyList(),
    val deactivateNodeIds: List<String> = emptyList(),
    val activateNodeIds: List<String> = emptyList(),
) {
    /** 只有真的有内容时才提交 `overrides`，避免给服务端塞一堆空数组。 */
    val isEmpty: Boolean
        get() = title.isNullOrBlank() &&
            notes.isNullOrBlank() &&
            priority.isNullOrBlank() &&
            skipNodeIds.isEmpty() &&
            deactivateNodeIds.isEmpty() && activateNodeIds.isEmpty()
}

/** 任务优先级：与协议 6.2 的值域一致。 */
enum class TaskPriority(val code: String, val label: String) {
    HIGH("high", "高"),
    MID("mid", "中"),
    LOW("low", "低"),
    ;

    companion object {
        val codes: List<String> = entries.map { it.code }

        /** 未知/空值回退到中优先级，界面下拉永远有选中项。 */
        fun fromCode(code: String?): TaskPriority =
            entries.firstOrNull { it.code == code?.trim() } ?: MID

        fun label(code: String?): String = fromCode(code).label
    }
}

/**
 * 实例化的本地前置校验（纯函数）。
 *
 * 服务端仍会完整校验一次（`validate_definition` + `apply_overrides`）；这里只是
 * 把「一定能被拒」的输入在界面上先拦住，避免用户填完一长串再看到失败。
 */
object TemplateInstantiatePolicy {
    const val MAX_TITLE_LENGTH = 500

    /** 校验失败返回中文原因，通过返回 null。 */
    fun validate(
        title: String,
        priority: String?,
        skipNodeIds: Collection<String>,
        nodes: List<TemplateNode>,
        listId: String?,
    ): String? {
        if (listId.isNullOrBlank()) return "请选择目标清单"
        val trimmed = title.trim()
        if (trimmed.length > MAX_TITLE_LENGTH) return "标题最多 $MAX_TITLE_LENGTH 个字符"
        if (priority != null && priority !in TaskPriority.codes) return "优先级取值不合法"
        if (skipNodeIds.isEmpty()) return null

        val known = nodes.map { it.nodeId }.toSet()
        if (skipNodeIds.any { it !in known }) {
            return "跳过的节点不在该模板里，请刷新模板后重试"
        }
        // 根节点连同整棵子树被跳过时服务端回 `invalid_template`；界面先拦下。
        val roots = nodes.filter { it.isRoot }.map { it.nodeId }
        if (skipNodeIds.containsAll(roots)) {
            return "不能跳过模板的根节点"
        }
        return null
    }

    /**
     * 把勾选的节点展开成「连同子树一起跳过」的 ID 列表。
     *
     * 服务端 `apply_overrides` 本来就会连带子节点，这里展开只是让本地状态与
     * 用户看到的结果一致（勾了父节点后，子节点也显示为跳过）。
     */
    fun expandSkip(nodes: List<TemplateNode>, selected: Collection<String>): List<String> {
        if (selected.isEmpty()) return emptyList()
        val children = nodes.groupBy { it.parentNodeId }
        val out = LinkedHashSet<String>()
        val queue = ArrayDeque(nodes.filter { it.nodeId in selected }.map { it.nodeId })
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            if (!out.add(id)) continue
            children[id].orEmpty().forEach { queue.addLast(it.nodeId) }
        }
        return out.toList()
    }

    /** 可勾选跳过的节点：根节点不允许跳过。 */
    fun skippableNodes(nodes: List<TemplateNode>): List<TemplateNode> = nodes.filterNot { it.isRoot }
}
