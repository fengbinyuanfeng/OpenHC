package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit
import io.github.gcbond.openhc.core.auth.StsComposition

/**
 * 免码回连失败（手机验签报错 17）后依次尝试的签名原文拼法（单独一个 SharedPreferences 文件）。
 * 每次失败换下一种，轮完回到原生拼法。只影响免码回连，不影响首次配对。任意线程可读写。
 */
class StsVariantPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 当前用的拼法编号（与 [StsComposition.fromCode] 对应）。 */
    fun current(): Int = prefs.getInt(KEY_VARIANT, 0).coerceIn(0, StsComposition.values().size - 1)

    /** 记录 [used] 被手机拒绝了，换成下一种；返回新的编号。 */
    fun advance(used: Int): Int {
        val next = (used.coerceAtLeast(0) + 1) % StsComposition.values().size
        prefs.edit { putInt(KEY_VARIANT, next) }
        return next
    }

    private companion object {
        const val FILE = "openhc-sts-variant"
        const val KEY_VARIANT = "variant"
    }
}
