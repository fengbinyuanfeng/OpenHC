package io.github.gcbond.openhc.platform.usb

import android.content.Context
import android.hardware.usb.UsbDevice
import android.os.Build
import android.os.IBinder
import android.os.Process
import java.lang.reflect.InvocationTargetException

/**
 * 试着自己给自己 USB 授权、并把自己记成这台设备的「默认应用」，好让插线时不再弹系统框。
 *
 * 原版安卓 4.2 里这两件事都要 MANAGE_USB（签名级）权限，普通应用会被拒；车机厂商改过的系统不一定还查，
 * 所以只「试一次」：成功了下次插线系统直接授权并拉起本应用，失败就照旧走授权框，连接行为不变。
 * 两件事都只针对本应用自己的包名和 uid，不碰别的应用。
 */
internal object UsbSilentGrant {

    /** 试一次，返回一句给日志看的话。 */
    fun tryApply(context: Context, device: UsbDevice): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1 ||
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP
        ) {
            return "安卓版本不在 4.2～4.4，不试"
        }
        val iface: Class<*>
        val proxy: Any
        try {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "usb") as? IBinder
                ?: return "拿不到 usb 服务"
            iface = Class.forName("android.hardware.usb.IUsbManager")
            proxy = Class.forName("android.hardware.usb.IUsbManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
                ?: return "usb 服务代理为空"
        } catch (t: Throwable) {
            return "拿不到 usb 服务（${describe(t)}）"
        }
        val granted = try {
            iface.getMethod("grantDevicePermission", UsbDevice::class.java, Integer.TYPE)
                .invoke(proxy, device, Process.myUid())
            "成功"
        } catch (t: Throwable) {
            "失败（${describe(t)}）"
        }
        val defaulted = try {
            iface.getMethod("setDevicePackage", UsbDevice::class.java, String::class.java, Integer.TYPE)
                .invoke(proxy, device, context.packageName, userId())
            "成功"
        } catch (t: Throwable) {
            "失败（${describe(t)}）"
        }
        return "给自己授权$granted，设成默认应用$defaulted"
    }

    private fun userId(): Int = try {
        Class.forName("android.os.UserHandle").getMethod("myUserId").invoke(null) as Int
    } catch (t: Throwable) {
        0
    }

    private fun describe(t: Throwable): String {
        val cause = if (t is InvocationTargetException && t.cause != null) t.cause!! else t
        return "${cause.javaClass.simpleName}: ${cause.message ?: "无消息"}"
    }
}
