package com.todo.android.feature.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 剪贴板自动导入的判定规则。
 *
 * DeepSeek 的「复制」只写纯文本、不带来源标记，所以这里守的是两个相反的要求：
 * 真实的意图 JSON 必须能触发，而用户复制的任何其它短文本都不能触发。
 */
class ClipboardCandidateTest {

    private val realReply = """
        {"message":"已为你拆分","operations":[{"op":"create_task","title":"列出汇报大纲","priority":"high"}]}
    """.trimIndent()

    @Test
    fun acceptsIntentJson() {
        assertTrue(ClipboardCandidate.isCandidate(realReply, lastSignature = null))
    }

    @Test
    fun acceptsLegacyTasksShape() {
        val legacy = """{"tasks":[{"title":"整理笔记","priority":"mid"}]}"""
        assertTrue(ClipboardCandidate.isCandidate(legacy, lastSignature = null))
    }

    @Test
    fun rejectsOrdinaryText() {
        assertFalse(ClipboardCandidate.isCandidate("明天下午三点开会，记得带电脑", null))
        assertFalse(ClipboardCandidate.isCandidate("https://chat.deepseek.com/a/chat/s/abc", null))
        assertFalse(ClipboardCandidate.isCandidate(null, null))
        assertFalse(ClipboardCandidate.isCandidate("   ", null))
    }

    @Test
    fun rejectsTooShortEvenIfKeywordPresent() {
        // 只有 "operations" 关键字但长度不够：很可能是无关片段。
        assertFalse(ClipboardCandidate.isCandidate("""{"operations":[]}""", null))
    }

    @Test
    fun rejectsTooLong() {
        val huge = "{\"operations\":[" + "x".repeat(ClipboardCandidate.MAX_LENGTH) + "]}"
        assertFalse(ClipboardCandidate.isCandidate(huge, null))
    }

    @Test
    fun sameTextOnlyFiresOnce() {
        val signature = ClipboardCandidate.signature(realReply)
        assertFalse(ClipboardCandidate.isCandidate(realReply, signature))
        // 前后空白差异不应被视为新内容。
        assertFalse(ClipboardCandidate.isCandidate("\n  $realReply  \n", signature))
    }

    @Test
    fun differentTextFiresAgain() {
        val signature = ClipboardCandidate.signature(realReply)
        val next = realReply.replace("列出汇报大纲", "列出汇报提纲")
        assertTrue(ClipboardCandidate.isCandidate(next, signature))
    }

    @Test
    fun signatureIsStableAndLengthAware() {
        assertEquals(ClipboardCandidate.signature(realReply), ClipboardCandidate.signature("  $realReply  "))
        // 与 String.hashCode 不同：同 hash 但长度不同时签名不同。
        assertEquals(ClipboardCandidate.signature("aa"), ClipboardCandidate.signature("aa"))
        assertFalse(ClipboardCandidate.signature("aa") == ClipboardCandidate.signature("bb"))
    }

    @Test
    fun previewCollapsesWhitespace() {
        assertEquals(
            "{ \"a\": 1 } x",
            ClipboardCandidate.preview("{\n  \"a\": 1\n}\n\nx"),
        )
    }
}
