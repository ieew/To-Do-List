package com.todo.android.core.domain

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 架构门禁 C1 / C2（**白名单**实现）。
 *
 * 早先是黑名单：列举 8 条禁止串去 grep，漏掉的违规一律放行。
 * `TimeZone.getDefault()` 就从这个缝里漏了过去 —— 它被设成默认参数，
 * 调用方不显式传值就会隐式读设备时区，使 `group`/`todayProgress` 这些本应纯粹的
 * 函数产生环境依赖，三端在同一份数据上可能算出不同的「今天」。
 *
 * 现改为白名单：只允许显式列出的 import 前缀；域层新增任何依赖都必须先来这里登记。
 * 这样「漏网」的默认结果是**失败**而不是**通过**。
 */
class ArchitectureTest {
    private val sourceRoot = File("src/main/kotlin")

    /** 领域层允许的 import 前缀。只有纯 Kotlin 标准库与领域内互相引用。 */
    private val allowedImportPrefixes = listOf(
        "kotlin.",
        "kotlinx.coroutines.flow.",
        // op 的 value 是不透明的 JSON：领域层必须能解析它，但不依赖任何 IO。
        "kotlinx.serialization.json.",
        // localOffsetMs 需要时区偏移；仅此一处，且不得用作默认参数（见下方专项门禁）。
        "java.util.TimeZone",
        "com.todo.android.core.domain.",
    )

    /**
     * 允许出现的时钟/时区 API。
     *
     * `TimeZone.getDefault()` 本身是正当的（[TaskScoping.localOffsetMs] 需要设备时区偏移），
     * 但它**不允许作为默认参数**：那会让调用方在不经意间读环境。
     * 因此单独放行 localOffsetMs 的实现，其余一律禁止。
     */
    private val forbiddenClockUsages = listOf(
        "System.currentTimeMillis",
        "System.nanoTime",
        "java.time",
        "kotlinx.datetime",
        "Instant.now",
        "Clock.System.now",
        "LocalDateTime.now",
        "ZonedDateTime.now",
    )

    @Test
    fun `领域层只依赖白名单内的包`() {
        val violations = ArrayList<String>()
        files().forEach { file ->
            file.readLines().forEachIndexed { index, line ->
                val trimmed = line.trim()
                if (!trimmed.startsWith("import ")) return@forEachIndexed
                val target = trimmed.removePrefix("import ").substringBefore(' ').trim()
                if (allowedImportPrefixes.none { target.startsWith(it) }) {
                    violations.add("${file.name}:${index + 1} $target")
                }
            }
        }
        assertTrue(
            "core/domain 出现未登记的 import（如需引入请先在白名单登记）: $violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun `领域层不读取物理时钟`() {
        val violations = ArrayList<String>()
        files().forEach { file ->
            val text = file.readText()
            forbiddenClockUsages.forEach { pattern ->
                if (text.contains(pattern)) violations.add("${file.name}: $pattern")
            }
        }
        assertTrue("core/domain 读取了物理时钟: $violations", violations.isEmpty())
    }

    /**
     * 时区只能来自显式参数：禁止 `offsetMs = localOffsetMs(...)` 这类默认值。
     * 这条是白名单思路的补充 —— 字符串层面能扫出来的环境依赖，就不再靠自觉。
     */
    @Test
    fun `时区偏移必须显式传入`() {
        val violations = ArrayList<String>()
        files().forEach { file ->
            file.readLines().forEachIndexed { index, line ->
                val text = line.trim()
                // 唯一允许的实现：localOffsetMs 内部读时区设置（不读时钟）。
                // 放行的是这一行具体实现，不是整条规则。
                val isAllowedImpl = text.startsWith("fun localOffsetMs(") &&
                    text.contains("TimeZone.getDefault()")
                if (isAllowedImpl) return@forEachIndexed
                if (line.contains("= localOffsetMs(") ||
                    line.contains("= TimeZone.getDefault()")
                ) {
                    violations.add("${file.name}:${index + 1} $text")
                }
            }
        }
        assertTrue(
            "时区偏移不得作为默认参数（会让纯函数隐式依赖设备环境）: $violations",
            violations.isEmpty(),
        )
    }

    private fun files(): List<File> {
        val found = sourceRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("未找到领域层源码目录 $sourceRoot", found.isNotEmpty())
        return found
    }
}