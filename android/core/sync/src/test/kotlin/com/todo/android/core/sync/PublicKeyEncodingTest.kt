package com.todo.android.core.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 公钥编码与十六进制转换。
 *
 * 服务端 `/v1/devices/key` 要求 32 字节 Ed25519 公钥的 64 位十六进制，
 * 而系统给的公钥编码是 X.509 SubjectPublicKeyInfo（44 字节，12 字节前缀）。
 * 这两步错一步就会被服务端拒绝成 `invalid_public_key`，所以单独测。
 */
class PublicKeyEncodingTest {
    private val rawKey = ByteArray(32) { (it + 1).toByte() }

    /** 真实 Ed25519 SPKI 前缀：SEQUENCE → AlgorithmIdentifier(OID 1.3.101.112) → BIT STRING。 */
    private val spkiPrefix = byteArrayOf(
        0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00,
    )

    @Test
    fun `32 字节原始公钥原样使用`() {
        assertArrayEquals(rawKey, rawEd25519(rawKey))
    }

    @Test
    fun `X509 编码取后 32 字节`() {
        val encoded = spkiPrefix + rawKey
        assertEquals(44, encoded.size)
        assertArrayEquals(rawKey, rawEd25519(encoded))
    }

    @Test
    fun `不认识的长度或前缀返回 null 由上层降级`() {
        assertNull(rawEd25519(ByteArray(33)))
        assertNull(rawEd25519(ByteArray(0)))
        // 长度对但前缀不是 Ed25519（例如 RSA/EC 的公钥）不能猜。
        val wrongPrefix = ByteArray(44) { 0x00 }
        assertNull(rawEd25519(wrongPrefix))
    }

    @Test
    fun `十六进制为小写且补零`() {
        val key = ByteArray(32)
        assertEquals("0".repeat(64), key.toHex())

        val signature = ByteArray(64) { 0xFF.toByte() }
        val hex = signature.toHex()
        assertEquals(128, hex.length)
        assertEquals("f".repeat(128), hex)

        assertEquals("0102ff", byteArrayOf(0x01, 0x02, 0xFF.toByte()).toHex())
    }
}
