package com.todo.android.core.sync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import com.todo.android.core.data.db.MetaDao
import com.todo.android.core.data.db.MetaEntity
import com.todo.android.core.domain.DeviceKeyProbe
import java.security.InvalidAlgorithmParameterException
import java.security.InvalidKeyException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.NoSuchAlgorithmException
import java.security.NoSuchProviderException
import java.security.PrivateKey
import java.security.ProviderException
import java.security.Signature
import java.security.SignatureException
import java.security.UnrecoverableKeyException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 设备持有证明的签名器。
 *
 * 只对外暴露「公钥」与「签名」：私钥生成在 AndroidKeyStore 中且不可导出，
 * **绝不写入数据库、日志或同步数据**。公钥的原始 32 字节会缓存一份到本地 meta 表，
 * 因为部分实现不返回 Ed25519 的证书链；公钥是公开值，缓存不影响安全性。
 */
interface DeviceSigner {
    /** 确保可用密钥存在，并返回探测结论。 */
    suspend fun ensureKey(): DeviceKeyProbe

    /** 32 字节 Ed25519 公钥的小写十六进制（64 位）；不可用时返回 null。 */
    suspend fun publicKeyHex(): String?

    /** 对 [message] 的 UTF-8 字节做 Ed25519 签名，返回 64 字节的小写十六进制（128 位）。 */
    suspend fun signHex(message: String): String?
}

/**
 * AndroidKeyStore 实现。
 *
 * Ed25519 在 AndroidKeyStore 中自 API 33 起可用（`KeyProperties.KEY_ALGORITHM_ED25519`）。
 * 更早的系统已在能力检测处拦下，不会走到这里；实现仍把失败分类返回，
 * 避免低版本或厂商定制实现的异常冒到界面。
 */
@Singleton
class AndroidKeystoreDeviceSigner @Inject constructor(
    private val metaDao: MetaDao,
) : DeviceSigner {

    @Volatile
    private var probe: DeviceKeyProbe? = null

    override suspend fun ensureKey(): DeviceKeyProbe {
        probe?.let { return it }
        val result = probeKeystore()
        probe = result
        return result
    }

    override suspend fun publicKeyHex(): String? {
        if (ensureKey() != DeviceKeyProbe.SUPPORTED) return null
        cachedPublicKey()?.let { return it }
        val fromStore = readPublicKeyFromStore() ?: return null
        metaDao.put(MetaEntity(PUBLIC_KEY_CACHE, fromStore))
        return fromStore
    }

    override suspend fun signHex(message: String): String? {
        val privateKey = loadPrivateKey() ?: return null
        return signWith(privateKey, message.toByteArray(Charsets.UTF_8))?.toHex()
    }

    private suspend fun cachedPublicKey(): String? =
        metaDao.get(PUBLIC_KEY_CACHE)?.lowercase()?.takeIf { it.length == RAW_KEY_BYTES * 2 }

    /**
     * 探测并（必要时）生成密钥。
     *
     * 结论缓存在内存里：一次应用生命周期内无需反复生成，失败也不会每次都卡住界面。
     */
    private suspend fun probeKeystore(): DeviceKeyProbe = try {
        val existing = loadPrivateKey()
        if (existing != null) {
            // 能读到不等于能用：个别厂商实现在签名阶段才报错，这里用一次真实签名验证。
            if (signWith(existing, PROBE_MESSAGE) == null) {
                Log.w(TAG, "Ed25519 密钥存在但签名失败，本机不能作为执行设备")
                DeviceKeyProbe.FAILED
            } else {
                DeviceKeyProbe.SUPPORTED
            }
        } else {
            generateKeyPair()
            DeviceKeyProbe.SUPPORTED
        }
    } catch (e: NoSuchAlgorithmException) {
        Log.w(TAG, "系统密钥库不支持 Ed25519", e)
        DeviceKeyProbe.UNSUPPORTED
    } catch (e: KeyStoreException) {
        Log.w(TAG, "系统密钥库不可用", e)
        DeviceKeyProbe.UNSUPPORTED
    } catch (e: ProviderException) {
        Log.w(TAG, "系统密钥库提供方拒绝 Ed25519", e)
        DeviceKeyProbe.UNSUPPORTED
    } catch (e: InvalidAlgorithmParameterException) {
        Log.w(TAG, "生成 Ed25519 密钥的参数不被支持", e)
        DeviceKeyProbe.FAILED
    } catch (e: UnrecoverableKeyException) {
        Log.w(TAG, "已有设备密钥无法恢复", e)
        DeviceKeyProbe.FAILED
    }

    private fun keystore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun loadPrivateKey(): PrivateKey? = try {
        keystore().getKey(ALIAS, null) as? PrivateKey
    } catch (e: UnrecoverableKeyException) {
        // 别名存在但密钥损坏：让探测把它当成失败，避免反复读取。
        Log.w(TAG, "读取设备密钥失败", e)
        null
    } catch (e: KeyStoreException) {
        Log.w(TAG, "打开设备密钥库失败", e)
        null
    }

    /**
     * 生成密钥并把公钥缓存在本地。
     *
     * EdDSA 没有可配置的摘要，默认规格即可；个别实现要求显式 `DIGEST_NONE`，逐个尝试。
     * 一旦生成成功就立即保存公钥：之后即便系统不提供证书链也能展示/登记。
     */
    private suspend fun generateKeyPair() {
        val generator = KeyPairGenerator.getInstance(ALGORITHM, ANDROID_KEYSTORE)
        val specs = listOf(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN).build(),
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setDigests(KeyProperties.DIGEST_NONE)
                .build(),
        )
        var lastError: InvalidAlgorithmParameterException? = null
        for (spec in specs) {
            try {
                generator.initialize(spec)
                val pair = generator.generateKeyPair()
                rawEd25519(pair.public.encoded)?.toHex()?.let {
                    metaDao.put(MetaEntity(PUBLIC_KEY_CACHE, it))
                }
                return
            } catch (e: InvalidAlgorithmParameterException) {
                lastError = e
            }
        }
        throw lastError ?: InvalidAlgorithmParameterException("无法为 Ed25519 初始化 AndroidKeyStore")
    }

    /** 从 Keystore 的证书里取公钥编码；没有证书时返回 null（由本地缓存兜底）。 */
    private fun readPublicKeyFromStore(): String? = try {
        keystore().getCertificate(ALIAS)?.publicKey?.encoded?.let { rawEd25519(it) }?.toHex()
    } catch (e: KeyStoreException) {
        Log.w(TAG, "读取设备公钥失败", e)
        null
    }

    private fun signWith(privateKey: PrivateKey, message: ByteArray): ByteArray? {
        SIGNATURE_PROVIDERS.forEach { provider ->
            val signature = try {
                if (provider == null) {
                    Signature.getInstance(ALGORITHM)
                } else {
                    Signature.getInstance(ALGORITHM, provider)
                }
            } catch (e: NoSuchAlgorithmException) {
                return@forEach
            } catch (e: NoSuchProviderException) {
                return@forEach
            }
            try {
                signature.initSign(privateKey)
                signature.update(message)
                return signature.sign()
            } catch (e: InvalidKeyException) {
                // 该 Provider 不认 Keystore 里的密钥：换下一个。
                Log.d(TAG, "签名 Provider 不支持该密钥：${provider ?: "default"}")
            } catch (e: SignatureException) {
                Log.w(TAG, "Ed25519 签名失败", e)
            }
        }
        return null
    }

    private companion object {
        const val TAG = "DeviceSigner"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val ALGORITHM = "Ed25519"
        const val ALIAS = "todo-device-execution"

        /** 本地缓存公钥（公开值，非私钥）的 meta 键。 */
        const val PUBLIC_KEY_CACHE = "device_execution_public_key"

        const val RAW_KEY_BYTES = 32

        /** 先试默认 Provider，再试 Keystore 自带实现。 */
        val SIGNATURE_PROVIDERS: List<String?> =
            listOf(null, ANDROID_KEYSTORE, "AndroidKeyStoreBCWorkaround")

        val PROBE_MESSAGE = "device-execution-probe".toByteArray(Charsets.UTF_8)
    }
}

/** X.509 SubjectPublicKeyInfo 里 Ed25519 的固定前缀（OID 1.3.101.112）。 */
private val ED25519_SPKI_PREFIX = byteArrayOf(
    0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x70, 0x03, 0x21, 0x00,
)

/** 把公钥编码还原成 32 字节原始值；格式不认识时返回 null，交由上层降级。 */
internal fun rawEd25519(encoded: ByteArray): ByteArray? = when {
    encoded.size == 32 -> encoded
    encoded.size == 44 && encoded.copyOfRange(0, 12).contentEquals(ED25519_SPKI_PREFIX) ->
        encoded.copyOfRange(12, 44)

    else -> null
}

internal fun ByteArray.toHex(): String {
    val chars = CharArray(size * 2)
    forEachIndexed { index, byte ->
        val value = byte.toInt() and 0xFF
        chars[index * 2] = HEX_DIGITS[value ushr 4]
        chars[index * 2 + 1] = HEX_DIGITS[value and 0x0F]
    }
    return String(chars)
}

private const val HEX_DIGITS = "0123456789abcdef"
