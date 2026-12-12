package com.todo.android.core.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模板错误码文案 + 实例化前置校验。
 *
 * 服务端仍会完整校验（`validate_definition` / `apply_overrides`），这里只保证
 * 界面给出的中文提示稳定、可测，不依赖 UI。
 */
class TemplateErrorTest {
    @Test
    fun `四个关键错误码都有中文文案`() {
        listOf(
            TemplateErrorCodes.INVALID_TEMPLATE,
            TemplateErrorCodes.TEMPLATE_NOT_FOUND,
            TemplateErrorCodes.REVISION_CONFLICT,
            TemplateErrorCodes.REQUEST_LIMIT,
        ).forEach { code ->
            val message = templateMessage(code)
            assertTrue("$code 缺少中文文案", message != null && message.isNotBlank())
        }
    }

    @Test
    fun `未知错误码返回 null，交给通用归类`() {
        assertNull(templateMessage("something_new"))
    }

    @Test
    fun `可翻译的错误码映射成不可重试的业务拒绝`() {
        val error = templateErrorFor(TemplateErrorCodes.REVISION_CONFLICT)
        assertTrue(error is DomainError.Terminal)
        assertEquals("模板已被其他设备修改，请刷新后重试", error.message)
    }

    @Test
    fun `未知错误码仍然给出可读提示`() {
        val error = templateErrorFor("unknown_code", "服务端拒绝了这次实例化")
        assertEquals("服务端拒绝了这次实例化", error.message)
    }

    // ---- 实例化前置校验 ----

    private val nodes = listOf(
        TemplateNode("root", null, "task", "耗材检查", depth = 0),
        TemplateNode("a", "root", "task", "准备工具", depth = 1),
        TemplateNode("b", "root", "checklist", "打印清单", depth = 1),
        TemplateNode("a1", "a", "task", "领取耗材", depth = 2),
    )

    @Test
    fun `清单必选`() {
        assertEquals("请选择目标清单", TemplateInstantiatePolicy.validate("标题", null, emptyList(), nodes, null))
        assertEquals("请选择目标清单", TemplateInstantiatePolicy.validate("标题", null, emptyList(), nodes, " "))
    }

    @Test
    fun `标题超长被拦下`() {
        val tooLong = "标".repeat(TemplateInstantiatePolicy.MAX_TITLE_LENGTH + 1)
        assertEquals(
            "标题最多 ${TemplateInstantiatePolicy.MAX_TITLE_LENGTH} 个字符",
            TemplateInstantiatePolicy.validate(tooLong, null, emptyList(), nodes, "list-1"),
        )
    }

    @Test
    fun `优先级必须在值域内`() {
        assertEquals(
            "优先级取值不合法",
            TemplateInstantiatePolicy.validate("标题", "urgent", emptyList(), nodes, "list-1"),
        )
        assertNull(TemplateInstantiatePolicy.validate("标题", "high", emptyList(), nodes, "list-1"))
    }

    @Test
    fun `跳过不存在的节点被拦下`() {
        assertEquals(
            "跳过的节点不在该模板里，请刷新模板后重试",
            TemplateInstantiatePolicy.validate("标题", null, listOf("nope"), nodes, "list-1"),
        )
    }

    @Test
    fun `不能跳过根节点`() {
        assertEquals(
            "不能跳过模板的根节点",
            TemplateInstantiatePolicy.validate("标题", null, listOf("root"), nodes, "list-1"),
        )
        assertNull(TemplateInstantiatePolicy.validate("标题", null, listOf("a"), nodes, "list-1"))
    }

    @Test
    fun `勾选父节点时连同子树一起跳过`() {
        val expanded = TemplateInstantiatePolicy.expandSkip(nodes, listOf("a"))
        assertEquals(listOf("a", "a1"), expanded)
        assertEquals(listOf("a", "a1"), TemplateInstantiatePolicy.expandSkip(nodes, listOf("a1", "a")))
        assertEquals(emptyList<String>(), TemplateInstantiatePolicy.expandSkip(nodes, emptyList()))
    }

    @Test
    fun `根节点不在可勾选列表里`() {
        assertEquals(listOf("a", "b", "a1"), TemplateInstantiatePolicy.skippableNodes(nodes).map { it.nodeId })
    }

    @Test
    fun `优先级文案与值域`() {
        assertEquals("高", TaskPriority.label("high"))
        assertEquals("中", TaskPriority.label("mid"))
        assertEquals("低", TaskPriority.label("low"))
        // 未知值回退到「中」，下拉永远有选中项。
        assertEquals(TaskPriority.MID, TaskPriority.fromCode("urgent"))
        assertEquals(TaskPriority.MID, TaskPriority.fromCode(null))
    }

    @Test
    fun `覆盖项为空时不提交 overrides`() {
        assertTrue(TemplateOverrides().isEmpty)
        assertFalse(TemplateOverrides(title = "新标题").isEmpty)
        assertFalse(TemplateOverrides(skipNodeIds = listOf("a")).isEmpty)
    }

    @Test
    fun `清单步骤节点用 text 回填标题`() {
        val step = nodes.first { it.nodeId == "b" }
        assertFalse(step.isTask)
        assertEquals("打印清单", step.title)
        assertFalse(step.isRoot)
    }
}
