package io.github.gcbond.openhc.settings

/**
 * 「自动连接手机」的两种模式（设置页两张卡片）。默认 [CLIENT]：车机主动去拨上次连成功的那台手机（快速回连）。
 *
 * 纯逻辑，JVM 单元测试覆盖；接线见 WirelessPreferences、WirelessController。
 */
enum class AutoConnectMode {
    /** 车机客户端模式：应用启动 / 回到前台时，车机主动去拨上次连成功的那台手机。 */
    CLIENT,

    /** 关闭：不做任何自动连接，只能手动扫码或点「快速回连」。 */
    OFF,
    ;

    /** 会自动连（不是 [OFF]）。 */
    val enabled: Boolean get() = this != OFF

    companion object {
        /** 存储里的默认值：车机客户端模式。 */
        val DEFAULT = CLIENT

        /**
         * 按名字取，认不出（旧版本写的、被改坏）时按默认。旧版本的「自动」「BLE 广播」也按默认回落到车机客户端模式
         * （那两种模式依赖 BLE 广播，已经删掉）。
         */
        fun fromName(name: String?): AutoConnectMode =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}
