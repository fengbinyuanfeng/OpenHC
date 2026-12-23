package io.github.gcbond.openhc.usb

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.gcbond.openhc.platform.compat.DiagLog
import io.github.gcbond.openhc.platform.usbbt.UsbBtDongles
import io.github.gcbond.openhc.platform.usbbt.UsbBtPermission
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.DiagnosticLog

/**
 * 外置蓝牙的自动维护：开机后、插上 / 拔掉 dongle 时把这条栈拉起来或收掉。
 *
 * 安卓 4.2.2 的 USB 权限机制（核对 AOSP 4.2.2 源码确认）：
 * - 临时权限只活在本次插入内（`deviceDetached` 时清掉），重启/断电必然重新算。
 * - `UsbManager.requestPermission` **不查**「默认应用」表，没临时权限就弹框。在 Application.onCreate 里后台弹框，
 *   会被随后拉起的界面盖住，表现就是「加电后外置蓝牙没加载，退出重进点一下才加载」。
 * - 只有 `UsbSettingsManager.deviceAttached` 走「默认应用」静默授权：要求接收器的属性匹配某个**已启用**的
 *   Manifest `USB_DEVICE_ATTACHED` 过滤器（`.UsbBtAttachAlias`），且用户勾过「默认用于该设备」存进了
 *   `/data/system/usb_device_manager.xml`。命中后系统在启动界面前就把权限授给我们并拉起界面。
 * - 后台直接调 `grantDevicePermission`/`setDevicePackage` 要签名权限 `MANAGE_USB`（v364 实测 SecurityException），
 *   所以不能由应用自己在后台硬写默认允许；默认应用一旦被系统记住，加电授权和起栈就全在后台自动完成。
 *
 * 本类负责剩下两种情况的兜底：dongle 比应用晚几秒枚举出来（定时复查到有权限就起栈），
 * 以及默认记录还没建立时（只在界面可见、从不在后台）补弹一次授权框，用户取消后本次前台不再反复弹。
 */
object ExternalBluetoothBootstrap {

    private const val TAG = "OpenHC-UsbBt"

    @Volatile
    private var installed = false

    private val main = Handler(Looper.getMainLooper())
    private var app: Application? = null
    private var pendingTick: Runnable? = null

    @Volatile
    private var uiVisible = false
    private var startedActivities = 0
    private var noPermissionChecks = 0
    private var lastPermissionRequestAt = 0L
    private var permissionPendingSince: Long? = null
    private var lastAutoStartAt = 0L

    /** 用户刚在这次前台使用里点了「取消」：不再自动弹，等他离开前台再回来或重新插 dongle 再说。 */
    @Volatile
    private var deniedThisForeground = false

    fun install(application: Application) {
        if (installed) return
        installed = true
        app = application
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                try {
                    when (intent?.action) {
                        UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                            // 系统对「默认应用」是先发广播、几十～一百毫秒后才授权并拉起界面，隔一小会儿再查权限。
                            deniedThisForeground = false
                            scheduleCheck(300L, "收到设备接入广播")
                        }
                        UsbManager.ACTION_USB_DEVICE_DETACHED -> onDetached(application)
                    }
                } catch (t: Throwable) {
                    logError("处理 USB 插拔出错", t)
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                application.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                application.registerReceiver(receiver, filter)
            }
        } catch (t: Throwable) {
            logError("注册 USB 插拔监听失败", t)
        }
        try {
            application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: Activity) {
                    startedActivities++
                    if (startedActivities == 1) {
                        uiVisible = true
                        deniedThisForeground = false
                        scheduleCheck(600L, "界面进入前台")
                    }
                }

                override fun onActivityStopped(activity: Activity) {
                    if (startedActivities > 0) startedActivities--
                    if (startedActivities == 0) {
                        uiVisible = false
                        deniedThisForeground = false
                    }
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
                override fun onActivityResumed(activity: Activity) = Unit
                override fun onActivityPaused(activity: Activity) = Unit
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
                override fun onActivityDestroyed(activity: Activity) = Unit
            })
        } catch (t: Throwable) {
            logError("注册前台可见性监听失败", t)
        }
        // 开机时 dongle 可能还没枚举完，也可能稍后才拿到系统静默授权：定时复查直到就绪。
        scheduleCheck(0L, "进程启动自启检查")
    }

    /** 系统按「默认应用」拉起界面（MainActivity 收到 dongle 的 USB_DEVICE_ATTACHED）时调用。 */
    fun onSystemAttach(context: Context) {
        deniedThisForeground = false
        val application = (context.applicationContext as? Application) ?: app
        if (application != null && !installed) install(application)
        scheduleCheck(100L, "系统按默认应用拉起接收器")
    }

    private fun scheduleCheck(delayMs: Long, reason: String) {
        val application = app ?: return
        main.post {
            try {
                pendingTick?.let { main.removeCallbacks(it) }
                val r = Runnable {
                    pendingTick = null
                    tick(application, reason)
                }
                pendingTick = r
                main.postDelayed(r, delayMs)
            } catch (t: Throwable) {
                logError("安排自启检查失败", t)
            }
        }
    }

    private fun tick(application: Application, reason: String) {
        try {
            if (!AppSettings(application).externalBluetooth) return
            if (UsbBluetooth.isReady()) return
            val dongle = UsbBtDongles.find(application) ?: run {
                noPermissionChecks = 0
                if (!UsbBluetooth.busy) UsbBluetooth.markDongleGone()
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (UsbBtPermission.has(application, dongle.device)) {
                noPermissionChecks = 0
                permissionPendingSince = null
                if (ExternalBluetoothPolicy.canAutoStart(now, lastAutoStartAt, UsbBluetooth.busy, true)) {
                    lastAutoStartAt = now
                    DiagnosticLog.appendAlways(TAG, "外置蓝牙自动加载：$reason（USB 权限已就绪，后台起协议栈）")
                    UsbBluetooth.autoStart(application)
                }
            } else {
                noPermissionChecks++
                UsbBluetooth.markWaitingPermission()
                if (ExternalBluetoothPolicy.shouldRequestPermission(
                        nowMillis = now,
                        lastRequestAtMillis = lastPermissionRequestAt,
                        pendingSinceMillis = permissionPendingSince,
                        deniedThisForeground = deniedThisForeground,
                        uiVisible = uiVisible,
                        busy = UsbBluetooth.busy,
                        hasPermission = false,
                        noPermissionChecks = noPermissionChecks,
                    )
                ) {
                    lastPermissionRequestAt = now
                    permissionPendingSince = now
                    DiagnosticLog.appendAlways(TAG, "外置蓝牙还没有 USB 默认权限，在界面前台申请一次（$reason）")
                    UsbBtPermission.request(application, dongle.device) { granted ->
                        main.post {
                            permissionPendingSince = null
                            DiagnosticLog.appendAlways(TAG, "外置蓝牙 USB 权限申请结果：$granted")
                            if (granted) {
                                lastAutoStartAt = SystemClock.elapsedRealtime()
                                UsbBluetooth.autoStart(application)
                            } else {
                                deniedThisForeground = true
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            logError("自启检查异常", t)
        } finally {
            try {
                if (!UsbBluetooth.isReady() && AppSettings(application).externalBluetooth) {
                    scheduleCheck(ExternalBluetoothPolicy.TICK_WHEN_NOT_READY_MS, "定时补查")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "安排下一次自启检查失败：${t.message}")
            }
        }
    }

    /** dongle 拔掉：栈用不了了，收掉并说明原因，免得无线流程拿着一个空壳等回连。 */
    private fun onDetached(application: Application) {
        if (UsbBtDongles.find(application) != null) return // 插拔的是别的设备
        noPermissionChecks = 0
        if (!UsbBluetooth.isReady() && !UsbBluetooth.busy) return
        DiagLog.i(TAG, "dongle 被拔掉，停掉外置蓝牙")
        UsbBluetooth.stop()
        UsbBluetooth.markDongleGone()
    }

    private fun logError(what: String, t: Throwable) {
        Log.w(TAG, "$what：${t.javaClass.name}：${t.message}")
        DiagnosticLog.appendAlways(TAG, "$what：\n" + android.util.Log.getStackTraceString(t))
    }
}
