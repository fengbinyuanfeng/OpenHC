package io.github.gcbond.openhc.platform.usb

import android.hardware.usb.UsbDeviceConnection

/**
 * 安卓 4.x 的 usbfs ioctl 垫片（C 源码见 `platform/native/usbioctl.c`）。
 *
 * 安卓 4.x 没有 `UsbDeviceConnection.setInterface`（API 21 才有），OpenHC 原来用标准请求
 * SET_INTERFACE 走 `controlTransfer` 代替。问题：手机收到请求会照做，但**内核 usbfs 的端点表
 * 不更新**——`dev->ep_in[] / dev->ep_out[]` 只在 `usb_set_interface()` 里填，标准请求绕过了它。
 * 表里还认为这个备用设置没有端点，之后每次 `bulkTransfer` 都立刻返回 -1（-ENOENT，耗时 0ms）。
 * 用户态唯一的入口是 `USBDEVFS_SETINTERFACE`；API 21 起官方把它包成了 `setInterface`，
 * 再往下只能自己发 ioctl——这个类就是为它做的 JNI 桥。
 *
 * 全部用裸系统调用，不依赖 libc（-nostdlib），安卓 4.1+ 各 ABI 都能加载。
 * 库不可用（ABI 没打进包、反射拿不到 fd 等）时各方法返回 null，调用方退回标准请求。
 */
internal object UsbIoctl {

    /** 加载失败的原因；null 表示可用。 */
    val loadError: String? = try {
        System.loadLibrary("openhc_usbioctl")
        null
    } catch (t: Throwable) {
        "${t.javaClass.simpleName}${t.message?.let { ": $it" } ?: ""}"
    }

    val isAvailable: Boolean get() = loadError == null

    /**
     * `UsbDeviceConnection.getFileDescriptor()` 是隐藏方法（安卓 4.x～7.x 都在）。
     * 只在 API < 21 使用，那时还没有隐藏 API 黑名单，反射没问题。
     */
    private val getFileDescriptor: java.lang.reflect.Method? = try {
        UsbDeviceConnection::class.java.getDeclaredMethod("getFileDescriptor")
            .apply { isAccessible = true }
    } catch (t: Throwable) {
        null
    }

    /** `USBDEVFS_SETINTERFACE`：让内核执行 `usb_set_interface()`（更新端点表后切备用设置）。0 成功；负数为 -errno；null 表示垫片不可用。 */
    fun setInterface(connection: UsbDeviceConnection, ifNumber: Int, alternateSetting: Int): Int? =
        fileDescriptorOf(connection)?.let { nativeSetInterface(it, ifNumber, alternateSetting) }

    /** `USBDEVFS_CLEAR_HALT`：内核的 `usb_clear_halt()`（同时复位数据翻转位）。0 成功；负数为 -errno；null 表示垫片不可用。 */
    fun clearHalt(connection: UsbDeviceConnection, endpointAddress: Int): Int? =
        fileDescriptorOf(connection)?.let { nativeClearHalt(it, endpointAddress) }

    /** `USBDEVFS_GET_INTERFACE`：内核记录的备用设置号（>=0）；负数为 -errno；null 表示垫片不可用。 */
    fun getInterface(connection: UsbDeviceConnection, ifNumber: Int): Int? =
        fileDescriptorOf(connection)?.let { nativeGetInterface(it, ifNumber) }

    /** 把 ioctl 的 0/负返回值写成日志友好的样子。 */
    fun describe(result: Int): String = if (result == 0) "成功" else errnoName(result)

    /** 把 ioctl 返回值原样写成 "0" 或 "-16（EBUSY）"。 */
    fun describeValue(result: Int): String = if (result >= 0) "$result" else errnoName(result)

    private fun fileDescriptorOf(connection: UsbDeviceConnection): Int? {
        if (!isAvailable) return null
        return try {
            getFileDescriptor?.invoke(connection) as? Int
        } catch (t: Throwable) {
            null
        }
    }

    private fun errnoName(code: Int): String {
        if (code >= 0) return "$code"
        val errno = -code
        val name = when (errno) {
            1 -> "EPERM"
            2 -> "ENOENT"
            9 -> "EBADF"
            16 -> "EBUSY"
            19 -> "ENODEV"
            22 -> "EINVAL"
            25 -> "ENOTTY"
            32 -> "EPIPE"
            110 -> "ETIMEDOUT"
            else -> null
        }
        return if (name == null) "-$errno" else "-$errno（$name）"
    }

    private external fun nativeSetInterface(fd: Int, ifNumber: Int, alternateSetting: Int): Int
    private external fun nativeClearHalt(fd: Int, endpointAddress: Int): Int
    private external fun nativeGetInterface(fd: Int, ifNumber: Int): Int
}
