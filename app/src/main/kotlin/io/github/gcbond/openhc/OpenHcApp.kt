package io.github.gcbond.openhc

import android.app.Application
import android.content.Context
import android.os.Build
import io.github.gcbond.openhc.connection.ConnectionController
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.connection.DeviceProfile
import io.github.gcbond.openhc.connection.Phase
import io.github.gcbond.openhc.platform.compat.DiagLog
import io.github.gcbond.openhc.settings.AppSettings
import io.github.gcbond.openhc.settings.CrashHandler
import io.github.gcbond.openhc.settings.DiagnosticLog
import io.github.gcbond.openhc.startup.BootStart
import io.github.gcbond.openhc.startup.ProjectionSurfacer
import io.github.gcbond.openhc.usb.ExternalBluetoothBootstrap
import io.github.gcbond.openhc.usb.UsbBluetooth
import io.github.gcbond.openhc.wireless.WirelessController

class OpenHcApp : Application() {

    /**
     * 安卓 4.1～4.4 要先装 MultiDex 才能加载第二个 dex（方法数超过 64K）。
     * 5.0 起系统自带多 dex，[MultiDex.install] 内部会自己跳过。
     */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        androidx.multidex.MultiDex.install(this)
    }

    /** 有线投屏的总调度，进程内唯一。 */
    val connection: ConnectionController by lazy { ConnectionController(this) }

    private val wirelessLazy = lazy {
        WirelessController(
            this,
            wiredActive = { connection.state.value.active },
            // 有线在准备或等插线、车机上又没插着手机：只是在等插线，认识的手机蓝牙连上时让给无线。
            wiredWaitingForPhone = {
                connection.state.value.phase in WIRED_WAITING_PHASES && !BootStart.phonePlugged(this)
            },
            stopWiredWaiting = { connection.stop() },
            resumeWiredWaiting = { connection.start() },
            phoneOnCable = { BootStart.phonePlugged(this) },
        ).also { controller ->
            controller.addHostListener { surfacer.onStateChanged() }
        }
    }

    /** 无线投屏的总调度，进程内唯一；和有线互斥（有线在进行时不开始）。 */
    val wireless: WirelessController by wirelessLazy

    /** 无线调度已经建了才返回它：只想看一眼状态时不为此去建。 */
    internal val wirelessIfCreated: WirelessController? get() = if (wirelessLazy.isInitialized()) wireless else null

    /** 本应用有没有界面在前台。 */
    internal val uiVisibility = UiVisibility()

    /** 开机静默连接：手机连上时把界面带到前台（静默关着时什么都不做）。 */
    private val surfacer by lazy { ProjectionSurfacer(this) }

    override fun onCreate() {
        super.onCreate()
        // 诊断日志要尽早初始化：后面各层的连接日志都往这个文件里写。
        DiagnosticLog.init(this)
        // 日志每行都带版本号：出问题时第一件事是确认跑的是哪个包（常有人拿旧包装上去试）。
        DiagnosticLog.setVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        DiagLog.setVersion(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        // 闪退堆栈也落进诊断日志：车机上普通应用读不到 logcat，不装这个最该看的现场反而拿不到。
        CrashHandler.install("${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})")
        // 进程启动标记：插线后常被别的应用（喵驾）抢前台，本应用退到后台被杀，什么都来不及记。
        // 记下「上次是否还活着」，下次启动就能直接看出上一次是被强杀的，不用靠「第 1 次连接」反复出现去猜。
        logProcessStart()
        // 平台层（USB、TUN、解码器、声音）的日志接到同一个文件上，有线连接的现场才拿得到。
        DiagLog.sink = DiagnosticLog::append
        // 「记录连接日志」开关也管平台层：关掉后那边连 logcat 都不打。
        DiagLog.enabled = DiagnosticLog.isEnabled()
        // 日志开头记下车机蓝牙的状态和各来源读到的地址：读不到地址时，对着日志就能看出是蓝牙没开、
        // 安卓系统里没有蓝牙，还是车机把地址放在了别处。
        logBluetoothEnvironment()
        registerActivityLifecycleCallbacks(uiVisibility)
        // 有线开始时无线让出等回连，有线结束后无线再回到等待。
        connection.addHostListener {
            wireless.onWiredChanged()
            surfacer.onStateChanged()
        }
        // 外置蓝牙：开关开着、dongle 插着、权限也在时，进程一起来就把它拉起来（不用每次去设置页点）。
        ExternalBluetoothBootstrap.install(this)
        // dongle 就绪后重算无线空闲说明：启动期留下的「外置蓝牙还没就绪」提示只靠界面刷新清不干净。
        UsbBluetooth.readyListener = { wirelessIfCreated?.onExternalBluetoothReady() }
        // 外置模式下手机连的是 dongle，系统不会发 ACTION_ACL_CONNECTED 广播，
        // 所以「手机连上就自动连接」这条链路靠 dongle 自己报的事件驱动（内置模式仍走系统广播）。
        UsbBluetooth.linkListener = object : UsbBluetooth.LinkListener {
            override fun onPhoneConnected(address: String) {
                wirelessIfCreated?.onPhoneBluetooth(true, address)
            }

            override fun onPhoneDisconnected(address: String) {
                wirelessIfCreated?.onPhoneBluetooth(false, address)
            }
        }
    }

    /**
     * 车机蓝牙环境和设备信息写进日志。要起 getprop 进程、读系统节点和反射，放后台线程做：
     * 以前在 onCreate 里同步跑，冷启动会白白多等一段（读不到地址的车机上尤其慢）。
     * 顺便把 [DeviceInfo] 里「翻全部属性」的结果预先算好，设置页第一次点「自动读取」也不卡。
     *
     * 设备信息（型号、系统版本、屏幕、解码器、版本类属性）每次启动都记一遍：车主只导出一份日志，
     * 里面就已经带着「这是什么车机」的全部底细，不用再让车主去车机设置里一页页抄。
     */
    private fun logBluetoothEnvironment() {
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            try {
                DiagLog.i("OpenHC-App", DeviceInfo.describeForLog(this))
            } catch (e: Exception) {
                // 写日志失败不影响应用启动。
            }
            try {
                DeviceProfile.log(this)
            } catch (e: Exception) {
                // 同上：读不到设备信息不影响启动。
            }
        }, "openhc-startup-info").apply { isDaemon = true }.start()
    }

    /**
     * 记一行进程启动日志，并判断上一次是不是被强杀的。
     *
     * 车机上插线后，喵驾这类同样盯着 USB 的应用会抢到前台，本应用退到后台；等用户切回来时进程可能已经被清掉了。
     * 那种死法什么都不留：没有崩溃堆栈、没有会话结束，日志上只剩「第 1 次连接」莫名其妙反复出现。
     * 这里记下 pid 和「上次是否还活着」，下次看日志一眼就能分辨是「连接失败」还是「进程被杀了」。
     */
    private fun logProcessStart() {
        val settings = AppSettings(this)
        val previousAlive = settings.processRunning
        val pid = android.os.Process.myPid()
        val head = if (previousAlive) {
            "进程启动（pid $pid）：上次没有正常退出，是被系统或别的应用杀掉的"
        } else {
            "进程启动（pid $pid）"
        }
        DiagLog.i("OpenHC-App", "$head；机型 ${Build.MANUFACTURER} ${Build.MODEL}，安卓 ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
        settings.processRunning = true
    }

    override fun onTerminate() {
        // 真机上从不调用（只有模拟器会），调用到了就说明是正常收尾，清掉标记。
        AppSettings(this).processRunning = false
        super.onTerminate()
    }

    companion object {
        /** 有线还没接上手机的阶段：准备中、等插线。 */
        private val WIRED_WAITING_PHASES = setOf(Phase.PREPARING, Phase.WAITING_FOR_PHONE)

        /**
         * 进程启动的时刻（Application 类一加载就记下）。界面打开时据此在日志里报启动用了多久，
         * 对着诊断日志就能确认「打开黑屏要等一会」是慢在进程/界面启动还是别的。
         */
        @JvmStatic
        val startUptime: Long = android.os.SystemClock.uptimeMillis()
    }
}