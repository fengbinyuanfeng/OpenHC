package io.github.gcbond.openhc.platform.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.os.SystemClock

/**
 * 程序化打开车机蓝牙。
 *
 * 安卓 4.x / 5.x 上清单里的 BLUETOOTH_ADMIN 是安装即授予，`BluetoothAdapter.enable()` 直接可用、不弹系统框；
 * 老车机的系统确认框（ACTION_REQUEST_ENABLE）反应慢或干脆不响应，车主看到的是「一直正在打开」。
 * 安卓 13 起普通应用不能这样开（enable 返回 false），调用方要改用系统的请求框，本类在那类版本上如实返回失败。
 *
 * enable() 只是「请求」，真正的状态要等系统服务切过来，所以这里轮询到打开或超时；
 * 超时就当打不开——这台车机的蓝牙多半由车机自己的另一个模块管，安卓这边开不了。
 */
object BluetoothPower {

    /** 等蓝牙真正打开的上限：车机冷启动后蓝牙服务可能要几秒才就绪。 */
    const val DEFAULT_TIMEOUT_MS = 6_000L

    private const val DEFAULT_POLL_MILLIS = 200L

    /**
     * 蓝牙已经开着返回 true；否则调 `enable()` 并最多等 [timeoutMs]。
     * 没有适配器、系统拒绝（SecurityException）、安卓 13 起 enable 无效，都返回 false。
     */
    @Suppress("DEPRECATION")
    // 安卓 12 起需要「附近的设备」权限，调用方在开始连接前已经申请过；这里也兜了 SecurityException。
    @SuppressLint("MissingPermission")
    fun enableAndWait(adapter: BluetoothAdapter?, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Boolean {
        if (adapter == null) return false
        if (isEnabled(adapter)) return true
        val requested = try {
            adapter.enable()
        } catch (e: SecurityException) {
            false
        } catch (e: RuntimeException) {
            false
        }
        if (!requested) return false
        return waitUntil(
            timeoutMs = timeoutMs,
            pollMillis = DEFAULT_POLL_MILLIS,
            now = SystemClock::elapsedRealtime,
            sleep = Thread::sleep,
            isOn = { isEnabled(adapter) },
        )
    }

    /** 蓝牙开关状态；个别系统抛异常时按关着处理。 */
    fun isEnabled(adapter: BluetoothAdapter): Boolean = try {
        adapter.isEnabled
    } catch (e: RuntimeException) {
        false
    }

    /**
     * 轮询等 [isOn] 变 true，最多 [timeoutMs]；时钟和等待由调用方给，测试里换成假的。
     * 到点后再看一眼：系统可能刚好在最后一次等待里切过来。
     */
    fun waitUntil(
        timeoutMs: Long,
        pollMillis: Long,
        now: () -> Long,
        sleep: (Long) -> Unit,
        isOn: () -> Boolean,
    ): Boolean {
        if (isOn()) return true
        val deadline = now() + timeoutMs
        while (now() < deadline) {
            sleep(pollMillis)
            if (isOn()) return true
        }
        return isOn()
    }
}
