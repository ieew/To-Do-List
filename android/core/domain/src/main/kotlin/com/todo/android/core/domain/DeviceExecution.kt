package com.todo.android.core.domain

/**
 * 设备执行能力判定（纯函数，便于单测）。
 *
 * 只有能生成并持有 Ed25519 设备密钥的安装才有资格成为「重演计划的执行设备」：
 * AndroidKeyStore 里的 Ed25519 从 Android 13（API 33）开始提供，更早的系统
 * 无法给出不可导出的签名密钥，因此**不发放设备执行权**。
 *
 * 按实施手册 4.3 节第 4 点，这类设备仍然可以完成计划管理与手动请求，
 * 只是界面不允许把执行方切到本机、也不允许用本机提交轮次。
 *
 * 领域层不读 `Build.VERSION.SDK_INT`（架构门禁禁止依赖 android.*），
 * 版本号由界面层显式传入。
 */
enum class DeviceExecutionBlocker(val label: String) {
    /** 系统版本低于 API 33，AndroidKeyStore 没有 Ed25519。 */
    SDK_TOO_OLD("系统版本过低：本机需要 Android 13（API 33）及以上才能作为执行设备"),

    /** 版本够但系统 Keystore 提供方不支持 Ed25519。 */
    KEYSTORE_UNSUPPORTED("本机系统的密钥库不支持 Ed25519，不能作为执行设备"),

    /** 生成或读取密钥失败（部分厂商实现会抛异常）。 */
    KEY_GENERATION_FAILED("本机设备密钥生成失败，无法作为执行设备"),

    /** 还没做过能力探测。 */
    PROBE_PENDING("正在检查本机设备能力"),
}

/** 能力探测结果。由数据层用真实 Keystore 探测后传入 [DeviceExecution.evaluate]。 */
enum class DeviceKeyProbe {
    /** 尚未探测。 */
    NOT_PROBED,
    /** 已生成/读到可用的 Ed25519 密钥。 */
    SUPPORTED,
    /** 系统明确不支持（算法或 Provider 缺失）。 */
    UNSUPPORTED,
    /** 支持但生成失败。 */
    FAILED,
}

/** 本机能否承担设备执行。 */
sealed interface DeviceExecutionCapability {
    /** 可以做执行设备：登记公钥、签名、提交轮次。 */
    data object Available : DeviceExecutionCapability

    /** 不能做执行设备；[blocker] 给出可直接展示的中文原因。 */
    data class Unavailable(val blocker: DeviceExecutionBlocker) : DeviceExecutionCapability {
        val reason: String get() = blocker.label
    }

    val isAvailable: Boolean get() = this is Available

    /** 界面展示用的原因；可用时为空串。 */
    val reasonOrEmpty: String
        get() = (this as? Unavailable)?.reason.orEmpty()
}

object DeviceExecution {
    /** Ed25519 在 AndroidKeyStore 中可用的最低 API。 */
    const val MIN_ED25519_SDK = 33

    /**
     * 判定本机设备执行能力。
     *
     * 顺序有意如此：版本不够时**不再探测密钥**，避免低版本设备每次都跑一次必然失败的
     * KeyPairGenerator（既慢又会往日志里写无意义异常）。
     */
    fun evaluate(sdkInt: Int, keyProbe: DeviceKeyProbe): DeviceExecutionCapability = when {
        sdkInt < MIN_ED25519_SDK -> DeviceExecutionCapability.Unavailable(DeviceExecutionBlocker.SDK_TOO_OLD)
        keyProbe == DeviceKeyProbe.NOT_PROBED ->
            DeviceExecutionCapability.Unavailable(DeviceExecutionBlocker.PROBE_PENDING)
        keyProbe == DeviceKeyProbe.UNSUPPORTED ->
            DeviceExecutionCapability.Unavailable(DeviceExecutionBlocker.KEYSTORE_UNSUPPORTED)
        keyProbe == DeviceKeyProbe.FAILED ->
            DeviceExecutionCapability.Unavailable(DeviceExecutionBlocker.KEY_GENERATION_FAILED)
        else -> DeviceExecutionCapability.Available
    }
}
