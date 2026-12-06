package com.todo.android.core.ai

/**
 * 剪贴板自动导入的判定规则。
 *
 * 背景：DeepSeek 网页的「复制」按钮只把回复正文写进剪贴板，**不附带任何标记**，
 * 系统也没有能区分剪贴板内容来源的 API。因此「自动导入」只能做成
 * 「剪贴板里出现了能解析成合法操作的内容就自动预览」——
 * 判定门槛尽量保守：宁可漏判（用户可手动再复制一次），也不要误判打扰。
 *
 * 放在 core:ai 而不是 feature:ai：这是纯业务判定，不依赖 Android 或 Compose，
 * 按 `安卓端设计文档.md` 的依赖方向，判定逻辑不能落在 feature 层。
 */
object ClipboardCandidate {
    /** 太短的内容不可能是完整的意图 JSON。 */
    const val MIN_LENGTH = 32

    /** 超长内容直接放弃，避免把巨型文本塞进解析器。 */
    const val MAX_LENGTH = 200_000

    /**
     * 廉价关键字前置过滤：意图输出一定是 JSON 对象，且必然带 `operations`
     * （新契约）或 `tasks`（旧格式兼容）。
     */
    private val KEYWORDS = listOf("\"operations\"", "\"tasks\"", "operations", "create_task")

    /**
     * @param text 当前剪贴板文本
     * @param lastSignature 上一次已处理过的文本签名（[signature]），null 表示还没处理过任何内容
     * @return 是否需要尝试解析
     */
    fun isCandidate(text: String?, lastSignature: Int?): Boolean {
        val clean = text?.trim().orEmpty()
        if (clean.length < MIN_LENGTH || clean.length > MAX_LENGTH) return false
        if (lastSignature != null && signature(clean) == lastSignature) return false
        return KEYWORDS.any { clean.contains(it, ignoreCase = true) }
    }

    /**
     * 内容签名：同一段文本无论读多少次都得到同一个值，
     * 用来保证「按一次复制只触发一次」，因此不用 [String.hashCode] 单独承担（碰撞概率更低）。
     */
    fun signature(text: String): Int = 31 * text.trim().hashCode() + text.trim().length

    /** 预览用的片段，仅在需要展示「导入失败」时使用。 */
    fun preview(text: String, limit: Int = 120): String =
        text.trim().replace(Regex("\\s+"), " ").take(limit)
}
