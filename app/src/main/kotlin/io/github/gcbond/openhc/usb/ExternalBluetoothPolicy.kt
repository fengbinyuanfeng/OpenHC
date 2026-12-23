package io.github.gcbond.openhc.usb

/**
 * 外置蓝牙自启时「什么时候才弹系统授权框」的纯逻辑（安卓 4.2.2 的权限框一旦在后台弹出会被界面盖住）。
 * 已有权限时完全不需要弹框；没权限时也先等系统的「默认应用」自动授权落地几秒，再考虑在前台补弹一次。
 */
object ExternalBluetoothPolicy {

    /** 两次自动申请 USB 权限之间的最小间隔。 */
    const val PERMISSION_COOLDOWN_MS = 25_000L

    /** 等一次权限申请结果的最长时间；超时没回调才允许再发，避免叠出一串授权框。 */
    const val PERMISSION_PENDING_TIMEOUT_MS = 60_000L

    /** 发现没权限后至少先复查几次（给系统「默认应用」静默授权留时间），再弹框。 */
    const val MIN_NO_PERMISSION_CHECKS = 3

    /** 自动起栈失败后再次自动拉起的间隔（协议栈内部还有 claim 重试，外层不能再密集 Reset 接收器）。 */
    const val AUTO_START_COOLDOWN_MS = 30_000L

    /** 开机自启补查间隔（覆盖 dongle 比应用晚几秒枚举到的情况）。 */
    const val TICK_WHEN_NOT_READY_MS = 4_000L

    fun shouldRequestPermission(
        nowMillis: Long,
        lastRequestAtMillis: Long,
        pendingSinceMillis: Long?,
        deniedThisForeground: Boolean,
        uiVisible: Boolean,
        busy: Boolean,
        hasPermission: Boolean,
        noPermissionChecks: Int,
    ): Boolean {
        if (hasPermission || busy || !uiVisible || deniedThisForeground) return false
        if (noPermissionChecks < MIN_NO_PERMISSION_CHECKS) return false
        if (pendingSinceMillis != null && nowMillis - pendingSinceMillis < PERMISSION_PENDING_TIMEOUT_MS) return false
        if (lastRequestAtMillis > 0L && nowMillis - lastRequestAtMillis < PERMISSION_COOLDOWN_MS) return false
        return true
    }

    fun canAutoStart(nowMillis: Long, lastAutoStartAtMillis: Long, busy: Boolean, hasPermission: Boolean): Boolean {
        if (busy || !hasPermission) return false
        if (lastAutoStartAtMillis > 0L && nowMillis - lastAutoStartAtMillis < AUTO_START_COOLDOWN_MS) return false
        return true
    }
}
