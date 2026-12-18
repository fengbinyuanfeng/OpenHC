package io.github.gcbond.openhc.connection

import android.content.Context
import android.provider.Settings
import java.util.UUID

/**
 * 读不到车机蓝牙地址时代用的固定地址：由安卓 ID 推出，重装应用、重启车机都不变，工厂重置后才会变
 * （那一刻配对记录也没了，正好重新配对）。个别老系统安卓 ID 也读不到时，用偏好设置里存的一份随机种子。
 */
class FixedBluetoothAddress(context: Context) {
    private val app = context.applicationContext

    fun address(): String = BluetoothAddressPolicy.fallback(seed())

    private fun seed(): String {
        val androidId = try {
            Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
        } catch (e: RuntimeException) {
            null
        }
        if (!androidId.isNullOrBlank()) return "openhc-fixed-bt:$androidId"
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY_SEED, null)?.let { return it }
        val generated = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_SEED, generated).apply()
        return generated
    }

    private companion object {
        const val PREFS = "openhc-fixed-identity"
        const val KEY_SEED = "seed"
    }
}
