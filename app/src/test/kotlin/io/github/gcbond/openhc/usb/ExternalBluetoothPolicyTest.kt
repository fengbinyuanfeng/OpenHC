package io.github.gcbond.openhc.usb

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExternalBluetoothPolicyTest {

    @Test
    fun autoStartRequiresPermissionAndNotBusyAndRespectsCooldown() {
        assertFalse(ExternalBluetoothPolicy.canAutoStart(nowMillis = 10_000, lastAutoStartAtMillis = 0, busy = false, hasPermission = false))
        assertFalse(ExternalBluetoothPolicy.canAutoStart(nowMillis = 10_000, lastAutoStartAtMillis = 0, busy = true, hasPermission = true))
        assertTrue(ExternalBluetoothPolicy.canAutoStart(nowMillis = 10_000, lastAutoStartAtMillis = 0, busy = false, hasPermission = true))
        assertFalse(ExternalBluetoothPolicy.canAutoStart(nowMillis = 20_000, lastAutoStartAtMillis = 10_000, busy = false, hasPermission = true))
        assertTrue(ExternalBluetoothPolicy.canAutoStart(nowMillis = 41_000, lastAutoStartAtMillis = 10_000, busy = false, hasPermission = true))
    }

    @Test
    fun permissionDialogNeverShowsInBackgroundOrWhileBusy() {
        assertFalse(
            ExternalBluetoothPolicy.shouldRequestPermission(
                nowMillis = 100_000, lastRequestAtMillis = 0, pendingSinceMillis = null,
                deniedThisForeground = false, uiVisible = false, busy = false,
                hasPermission = false, noPermissionChecks = 10,
            ),
        )
        assertFalse(
            ExternalBluetoothPolicy.shouldRequestPermission(
                nowMillis = 100_000, lastRequestAtMillis = 0, pendingSinceMillis = null,
                deniedThisForeground = false, uiVisible = true, busy = true,
                hasPermission = false, noPermissionChecks = 10,
            ),
        )
        assertFalse(
            ExternalBluetoothPolicy.shouldRequestPermission(
                nowMillis = 100_000, lastRequestAtMillis = 0, pendingSinceMillis = null,
                deniedThisForeground = false, uiVisible = true, busy = false,
                hasPermission = true, noPermissionChecks = 10,
            ),
        )
    }

    @Test
    fun permissionDialogWaitsForSystemAutoGrantAndRespectsCancelAndCooldown() {
        // 前两次没权限不弹：给系统「默认应用」静默授权留时间。
        assertFalse(
            ExternalBluetoothPolicy.shouldRequestPermission(
                nowMillis = 10_000, lastRequestAtMillis = 0, pendingSinceMillis = null,
                deniedThisForeground = false, uiVisible = true, busy = false,
                hasPermission = false, noPermissionChecks = 2,
            ),
        )
        val base = 100_000L
        assertTrue(
            ExternalBluetoothPolicy.shouldRequestPermission(
                nowMillis = base, lastRequestAtMillis = 0, pendingSinceMillis = null,
                deniedThisForeground = false, uiVisible = true, busy = false,
                hasPermission = false, noPermissionChecks = 3,
            ),
        )
        // 本次前台点过取消：不再自动弹。
        assertFalse(
            ExternalBluetoothPolicy.shouldRequestPermission(
                nowMillis = base + 60_000, lastRequestAtMillis = base, pendingSinceMillis = null,
                deniedThisForeground = true, uiVisible = true, busy = false,
                hasPermission = false, noPermissionChecks = 10,
            ),
        )
        // 结果一直没回来（pending 未超时）：不叠第二个框。
        assertFalse(
            ExternalBluetoothPolicy.shouldRequestPermission(
                nowMillis = base + 20_000, lastRequestAtMillis = base, pendingSinceMillis = base,
                deniedThisForeground = false, uiVisible = true, busy = false,
                hasPermission = false, noPermissionChecks = 10,
            ),
        )
        // 冷却期内不弹，冷却过后才允许。
        assertFalse(
            ExternalBluetoothPolicy.shouldRequestPermission(
                nowMillis = base + 10_000, lastRequestAtMillis = base, pendingSinceMillis = null,
                deniedThisForeground = false, uiVisible = true, busy = false,
                hasPermission = false, noPermissionChecks = 10,
            ),
        )
        assertTrue(
            ExternalBluetoothPolicy.shouldRequestPermission(
                nowMillis = base + 30_000, lastRequestAtMillis = base, pendingSinceMillis = null,
                deniedThisForeground = false, uiVisible = true, busy = false,
                hasPermission = false, noPermissionChecks = 10,
            ),
        )
    }
}
