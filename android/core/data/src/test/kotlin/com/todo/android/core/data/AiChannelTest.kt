package com.todo.android.core.data.settings

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AI 通道偏好的回落规则。
 *
 * `AppSettings` 是整份 JSON 存在 `preferences` 表里的一条记录：
 * 新增字段必须能被旧 JSON 解析出来，否则整份设置会回落默认值（见类注释）。
 */
class AiChannelTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun acceptsKnownChannels() {
        assertEquals(AiChannels.API, AiChannels.normalize(AiChannels.API))
        assertEquals(AiChannels.WEB, AiChannels.normalize(AiChannels.WEB))
    }

    @Test
    fun fallsBackToApiOnGarbage() {
        assertEquals(AiChannels.API, AiChannels.normalize(null))
        assertEquals(AiChannels.API, AiChannels.normalize(""))
        assertEquals(AiChannels.API, AiChannels.normalize("WEB"))
        assertEquals(AiChannels.API, AiChannels.normalize("webview"))
    }

    @Test
    fun defaultChannelIsApi() {
        assertEquals(AiChannels.API, AppSettings().aiChannel)
    }

    @Test
    fun oldJsonWithoutChannelKeepsOtherFields() {
        // 旧版本存下来的设置：没有 aiChannel 字段，但有用户改过的密钥端点等。
        val legacy = """
            {"theme":"dark","aiEnabled":false,"aiEndpoint":"http://127.0.0.1:11434/v1",
             "aiRecallLimit":42,"aiConfirmThreshold":3}
        """.trimIndent()

        val parsed = json.decodeFromString(AppSettings.serializer(), legacy)

        // 关键：整份设置不能被回落成默认值。
        assertEquals("dark", parsed.theme)
        assertFalse(parsed.aiEnabled)
        assertEquals("http://127.0.0.1:11434/v1", parsed.aiEndpoint)
        assertEquals(42, parsed.aiRecallLimit)
        assertEquals(3, parsed.aiConfirmThreshold)
        // 新字段取默认值。
        assertEquals(AiChannels.API, parsed.aiChannel)
    }

    @Test
    fun channelSurvivesRoundTrip() {
        val saved = AppSettings(aiChannel = AiChannels.WEB)
        val encoded = json.encodeToString(AppSettings.serializer(), saved)
        assertTrue("应把通道写进 JSON", encoded.contains("\"aiChannel\":\"web\""))
        assertEquals(AiChannels.WEB, json.decodeFromString(AppSettings.serializer(), encoded).aiChannel)
    }

    @Test
    fun unknownChannelInJsonIsNormalizedByCaller() {
        // 反序列化不校验取值，统一由 AiChannels.normalize 收敛。
        val parsed = json.decodeFromString(AppSettings.serializer(), """{"aiChannel":"bogus"}""")
        assertEquals("bogus", parsed.aiChannel)
        assertEquals(AiChannels.API, AiChannels.normalize(parsed.aiChannel))
    }
}
