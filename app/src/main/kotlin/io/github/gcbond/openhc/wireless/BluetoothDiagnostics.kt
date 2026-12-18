package io.github.gcbond.openhc.wireless

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import io.github.gcbond.openhc.connection.DeviceInfo
import io.github.gcbond.openhc.platform.bluetooth.BluetoothPower
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus
import io.github.gcbond.openhc.platform.bluetooth.RfcommListeners
import io.github.gcbond.openhc.platform.wifi.LegacyHotspot
import io.github.gcbond.openhc.settings.DiagnosticLog
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * 车机蓝牙诊断与数据采集（设置 → 诊断 →「蓝牙诊断」）：无线投屏用不了、读不到蓝牙地址时，一键把车机蓝牙
 * 的情况查一遍——开关能不能打开、地址能从哪些来源读到、每个来源读不到是卡在哪一步、安卓这层蓝牙里配过哪些
 * 手机、RFCOMM 监听给不给开、车机自己的蓝牙模块在哪儿、蓝牙相关的目录 / 进程 / 系统服务，以及**全部系统属性**
 * 的原文。每行结果同时写进诊断日志（[DiagnosticLog]，标签 OpenHC-BtDiag），车主导出日志发过来就能离线判断
 * 无线到底卡在哪一步，也不用再靠猜厂商把东西放在了哪个属性里。
 *
 * 会尝试直接把安卓这层蓝牙打开（见 [BluetoothPower]），这是诊断的一部分，也是无线要用的状态。
 * 必须在后台线程调用：打开蓝牙最多等 6 秒，监听自检和几条系统命令还要再几秒。
 */
object BluetoothDiagnostics {

    private const val TAG = "OpenHC-BtDiag"
    private const val ENABLE_TIMEOUT_MS = 6_000L

    /** 进程名里带这些字样的算蓝牙相关。 */
    private val PROCESS_KEYWORDS = listOf("bluetooth", "bluez", "rfcomm", "hci", "bt")

    /** 系统服务名里带这些字样的算蓝牙相关。 */
    private val SERVICE_KEYWORDS = listOf("bluetooth", "bt")

    /** 车机自己的蓝牙模块（不是安卓这层）常见的属性名。 */
    private val MODULE_PROPERTY_KEYS = listOf(
        "hw.bt.dev",
        "persist.bt.id",
        "persist.bt.name",
        "persist.bt.pin",
        "persist.bt.connected",
        "ro.bt.name",
    )

    /** 跑完整套诊断，返回给界面显示的行；同时逐行写进诊断日志。 */
    // 安卓 12 起读蓝牙名称/地址要「附近的设备」权限；这里每处调用都自己兜了异常，读不到就如实写进结果。
    @SuppressLint("MissingPermission")
    fun run(context: Context): List<String> {
        val lines = ArrayList<String>()
        fun line(text: String) {
            lines += text
            DiagnosticLog.log(TAG, text)
        }
        line("蓝牙诊断开始")
        line("车机：${Build.MANUFACTURER} ${Build.MODEL}，安卓 ${Build.VERSION.RELEASE}（SDK ${Build.VERSION.SDK_INT}）")

        var on = false
        var usableAddresses = emptyList<String>()
        val adapter = BluetoothStatus.adapter(context)
        if (adapter == null) {
            line("蓝牙适配器：没有。安卓这层没有蓝牙，无线连接用不了（数据线连接不受影响）。")
        } else {
            line("蓝牙名称：${runCatching { adapter.name }.getOrNull() ?: "（读不到）"}")
            val initialState = try {
                adapter.state
            } catch (e: RuntimeException) {
                BluetoothAdapter.ERROR
            }
            line("初始状态：${stateText(initialState)}")

            if (!BluetoothPower.isEnabled(adapter)) {
                val requested = try {
                    @Suppress("DEPRECATION")
                    adapter.enable()
                } catch (e: SecurityException) {
                    false
                } catch (e: RuntimeException) {
                    false
                }
                line("尝试直接打开蓝牙：enable() 返回 $requested，等它真正打开（最多 ${ENABLE_TIMEOUT_MS / 1000} 秒）…")
                val start = SystemClock.elapsedRealtime()
                var last = Int.MIN_VALUE
                while (SystemClock.elapsedRealtime() - start < ENABLE_TIMEOUT_MS) {
                    val state = try {
                        adapter.state
                    } catch (e: RuntimeException) {
                        BluetoothAdapter.ERROR
                    }
                    if (state != last) {
                        line("  +${SystemClock.elapsedRealtime() - start}ms：${stateText(state)}")
                        last = state
                    }
                    if (state == BluetoothAdapter.STATE_ON) break
                    try {
                        Thread.sleep(150)
                    } catch (e: InterruptedException) {
                        break
                    }
                }
            }
            on = BluetoothPower.isEnabled(adapter)
            line("蓝牙现在是：${if (on) "开着" else "关着"}")

            usableAddresses = collectCandidates(context, adapter, on, ::line)
            if (on) {
                line("已配对设备（安卓这层蓝牙里的）：${bondedSummary(adapter)}")
            }
            line("地址来源明细（逐个来源读一遍，连读不到的原因一起记）：")
            for (row in DeviceInfo.probeAddressSources(context)) line("  $row")
        }

        line("车机自己的蓝牙模块（厂商模块相关的属性）：")
        for (key in MODULE_PROPERTY_KEYS) {
            line("  $key：${DeviceInfo.systemProperty(key) ?: "没有这个属性（或值是空的）"}")
        }
        DeviceInfo.systemProperty("hw.bt.dev")?.let { line("  $it：${nodeState(it)}") }

        line("蓝牙相关的目录：")
        line("  ${listing("/sys/class/bluetooth", 10)}")
        line("  ${listing("/system/etc/bluetooth", 20)}")
        line("  ${listing("/dev", 10, "bt")}")

        line("安卓蓝牙的底子（决定无线有没有戏）：")
        for (row in feasibilityLines(context)) line("  $row")

        val allProps = DeviceInfo.getPropOutput()
        line("蓝牙相关系统属性：")
        for (prop in bluetoothPropLines(allProps)) line("  $prop")

        line("RFCOMM 监听自检：")
        val selfTest = try {
            RfcommListeners.selfTest(context)
        } catch (e: Exception) {
            "自检出错：${e.javaClass.simpleName}：${e.message}"
        }
        for (row in selfTest.lines()) line("  $row")

        line("蓝牙相关的进程（ps）：")
        for (row in linesMatching(runCommand("ps"), PROCESS_KEYWORDS, 20, "（读不到进程列表）")) line("  $row")

        line("系统里的蓝牙服务（service list）：")
        for (row in linesMatching(runCommand("service list"), SERVICE_KEYWORDS, 20, "（读不到服务列表）")) line("  $row")

        line("dumpsys bluetooth_adapter：")
        val dumpsys = runCommand("dumpsys bluetooth_adapter")
        for (row in linesMatching(dumpsys, null, 40, "（读不到，多半是这条命令要系统权限）")) line("  $row")

        line("全部系统属性：${if (allProps == null) "读不到" else "${allProps.lines().count { it.isNotBlank() }} 行，原文如下"}")
        if (allProps != null) {
            for (row in allProps.lines()) {
                if (row.isNotBlank()) line("  $row")
            }
        }

        line(conclusion(on, usableAddresses))
        line(wirelessVerdict())
        line("以上已写入诊断日志：到「诊断 → 导出日志」导出后发给开发者。")
        return lines
    }

    /**
     * 无线到底有没有戏，要看安卓这层蓝牙有没有「底子」：内核里有没有蓝牙驱动和 HCI 设备、系统里装没装蓝牙服务。
     * 只读，不动任何东西。
     */
    private fun feasibilityLines(context: Context): List<String> {
        val rows = ArrayList<String>()
        rows += if (File("/sys/class/bluetooth").isDirectory) {
            "内核蓝牙设备：有（/sys/class/bluetooth 存在）"
        } else {
            "内核蓝牙设备：没有（/sys/class/bluetooth 不存在）——没有 HCI 设备，安卓这层蓝牙永远起不来"
        }
        rows += "内核配置里的蓝牙项："
        for (row in kernelBluetoothConfigLines(kernelConfigText())) rows += "  $row"
        rows += "已加载的内核模块："
        for (row in linesMatching(readText("/proc/modules"), PROCESS_KEYWORDS, 20, "（没有加载蓝牙相关的内核模块）")) {
            rows += "  $row"
        }
        rows += "可用的内核模块文件："
        rows += "  ${listing("/system/lib/modules", 30, "bt")}"
        rows += "  ${listing("/system/vendor/lib/modules", 30, "bt")}"
        rows += "名字带 bluetooth 的应用："
        for (row in bluetoothPackages(context)) rows += "  $row"
        rows += "开机脚本里的蓝牙服务："
        for (row in initBluetoothLines()) rows += "  $row"
        rows += "车机自带热点：${if (LegacyHotspot.available()) "能开" else "开不了"}（无线连上手机后要靠它传画面）"
        rows += "WiFi 直连：${if (context.getSystemService(Context.WIFI_P2P_SERVICE) != null) "有" else "没有"}"
        return rows
    }

    /** 无线可行性的结论：只看内核里有没有蓝牙设备，其余细节在上面。 */
    private fun wirelessVerdict(): String =
        if (File("/sys/class/bluetooth").isDirectory) {
            "无线可行性：内核里有蓝牙设备。上面「蓝牙现在是」开着的话，无线就能用；打不开就把这份日志发出来。"
        } else {
            "无线可行性：这台车机内核里没有蓝牙设备，安卓这层蓝牙起不来，无线用不了（数据线连接不受影响）。"
        }

    /**
     * 内核配置里和蓝牙有关的行（`CONFIG_BT*`、`CONFIG_BLE*`、名字里带 BLUETOOTH 的），最多 [limit] 行；
     * 「is not set」的行也留着——它正好说明内核没带蓝牙。读不到配置时给一行说明。
     */
    fun kernelBluetoothConfigLines(config: String?, limit: Int = 20): List<String> {
        if (config == null) return listOf("（读不到内核配置）")
        val picked = config.lineSequence()
            .map { it.trim() }
            .filter {
                val name = it.removePrefix("#").trim()
                name.startsWith("CONFIG_BT") || name.startsWith("CONFIG_BLE") || it.contains("BLUETOOTH", ignoreCase = true)
            }
            .take(limit)
            .toList()
        return picked.ifEmpty { listOf("（内核配置里没有蓝牙相关的项）") }
    }

    /** 内核配置原文：优先 `/proc/config.gz`（gzip），其次 `/proc/config`；都读不到返回 null。 */
    private fun kernelConfigText(): String? {
        val gz = File("/proc/config.gz")
        if (gz.canRead()) {
            try {
                return GZIPInputStream(gz.inputStream()).bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                // 有的车机把 config.gz 打开了却读不出内容：接着试 /proc/config。
            }
        }
        return readText("/proc/config")
    }

    /** 系统里名字带 bluetooth 的应用（安卓这层蓝牙服务通常叫 com.android.bluetooth）。 */
    private fun bluetoothPackages(context: Context): List<String> {
        val pm = context.packageManager
        val packages = try {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0)
        } catch (e: Exception) {
            return listOf("（读不到已安装的应用列表）")
        }
        val rows = packages
            .filter { it.packageName.contains("bluetooth", ignoreCase = true) }
            .map { info ->
                val disabled = try {
                    pm.getApplicationEnabledSetting(info.packageName) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                } catch (e: Exception) {
                    false
                }
                info.packageName + if (disabled) "（已停用）" else ""
            }
        return rows.ifEmpty { listOf("（没有名字带 bluetooth 的应用：安卓这层蓝牙服务可能没装）") }
    }

    /** 开机脚本（`/init.rc`、`/system/etc/init*.rc`）里带 bluetooth 的行。 */
    private fun initBluetoothLines(): List<String> {
        val files = ArrayList<File>()
        files += File("/init.rc")
        for (dir in listOf("/", "/system/etc")) {
            val names = try {
                File(dir).list()
            } catch (e: RuntimeException) {
                null
            } ?: continue
            for (name in names.filter { it.startsWith("init") && it.endsWith(".rc") }) files += File(dir, name)
        }
        val rows = ArrayList<String>()
        for (file in files.distinct()) {
            val text = readText(file.path) ?: continue
            val matched = text.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && it.contains("bluetooth", ignoreCase = true) }
                .take(10)
                .toList()
            for (row in matched) {
                if (rows.size >= 20) return rows
                rows += "${file.path}：$row"
            }
        }
        return rows.ifEmpty { listOf("（开机脚本里没有蓝牙相关的行，或者脚本读不到）") }
    }

    private fun readText(path: String): String? = try {
        val file = File(path)
        if (!file.isFile || !file.canRead()) null else file.readText()
    } catch (e: Exception) {
        null
    }

    /**
     * 读地址候选并记日志；返回可用的候选地址。
     *
     * 蓝牙关着也照读：属性、地址文件、系统设置这几类来源不依赖蓝牙服务（这台比亚迪车机的安卓蓝牙永远打不开，
     * 靠的就是它们）；只有公开接口的 `address` 在安卓 6 以前蓝牙关着时读不到，所以那时不读那一项。
     */
    @SuppressLint("MissingPermission")
    private fun collectCandidates(
        context: Context,
        adapter: BluetoothAdapter,
        on: Boolean,
        line: (String) -> Unit,
    ): List<String> {
        if (on) {
            val address = try {
                adapter.address
            } catch (e: SecurityException) {
                "（没有权限：${e.message}）"
            } catch (e: RuntimeException) {
                "（出错：${e.message}）"
            }
            line("公开接口 address：$address")
        } else {
            line("公开接口 address：跳过（安卓 6 以前蓝牙关着时读不到）。属性、地址文件、系统设置这几类来源不依赖蓝牙，照读。")
        }
        val candidates = DeviceInfo.bluetoothAddressCandidates(context)
        if (candidates.isEmpty()) {
            line("地址候选：各来源都没有值")
        } else {
            line("地址候选（共 ${candidates.size} 个）：")
            for (candidate in candidates) {
                line("  ${candidate.address} ← ${candidate.source}${if (candidate.usable) "" else "（不可用）"}")
            }
        }
        return candidates.filter { it.usable }.map { it.address }
    }

    /** 结论：按「蓝牙能不能开、地址读没读到」给一句话，监听自检结果在上面单独列着。 */
    private fun conclusion(on: Boolean, usable: List<String>): String = when {
        !on ->
            "结论：安卓这层蓝牙打不开。车机蓝牙多半由另一个模块管理（手机蓝牙音乐走的就是那个模块），" +
                "无线投屏在这台车机上用不了——就算读到了地址也没用，无线要求安卓这层蓝牙开着并接受手机的连接；" +
                "数据线连接不受影响。"
        usable.isEmpty() ->
            "结论：蓝牙能开，但读不到可用的车机蓝牙地址。无线连接要真实地址，可在「设置 → 车机蓝牙地址」" +
                "里对照上面的候选手填；是否真能用还要看上面的监听自检结果。"
        else ->
            "结论：蓝牙能开，也读到了候选地址（${usable.joinToString("、")}）；能否无线还要看监听自检是否通过。"
    }

    private fun bondedSummary(adapter: BluetoothAdapter): String {
        val devices = try {
            adapter.bondedDevices
        } catch (e: SecurityException) {
            return "没有权限读（${e.message}）"
        } catch (e: RuntimeException) {
            return "读取出错：${e.message}"
        } ?: return "读不到"
        if (devices.isEmpty()) return "没有已配对的手机"
        val names = devices.take(10).joinToString("、") { device ->
            try {
                "${device.name ?: "（无名）"} ${device.address}"
            } catch (e: SecurityException) {
                "（没有权限）"
            }
        }
        return if (devices.size > 10) "$names…共 ${devices.size} 台" else names
    }

    /**
     * 从 getprop 输出里挑名字像蓝牙、但不是 WiFi/以太网的属性（值可能是地址，也可能只是开关、名字），
     * 诊断要看到全部；最多 [limit] 行。拿不到属性时给一行说明。
     */
    fun bluetoothPropLines(output: String?, limit: Int = 40): List<String> {
        if (output == null) return listOf("（读不到系统属性）")
        val picked = output.lineSequence().filter { line ->
            val name = line.removePrefix("[").substringBefore("]").lowercase()
            listOf("bt", "bluetooth", "bdaddr", "bd_addr").any { it in name } &&
                listOf("wifi", "wlan", "eth").none { it in name }
        }.take(limit).toList()
        return picked.ifEmpty { listOf("（没有名字像蓝牙的属性）") }
    }

    /**
     * 从一段命令输出里挑出含关键字的行（[keywords] 为 null 时全部都要），去掉空行，最多 [limit] 行；
     * 命令没跑成、或一行都没挑到时给 [emptyNote]。
     */
    fun linesMatching(output: String?, keywords: List<String>?, limit: Int = 20, emptyNote: String): List<String> {
        if (output == null) return listOf(emptyNote)
        val picked = output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filter { row -> keywords == null || keywords.any { row.contains(it, ignoreCase = true) } }
            .take(limit)
            .toList()
        return picked.ifEmpty { listOf(emptyNote) }
    }

    /** 跑一条系统命令，返回它的输出（含出错信息）；跑不起来返回 null。 */
    private fun runCommand(command: String): String? = try {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        output
    } catch (e: Exception) {
        null
    }

    /** 列一个目录里有什么（[nameFilter] 非空时只留名字里带它的），最多 [limit] 项。 */
    private fun listing(path: String, limit: Int, nameFilter: String? = null): String {
        val dir = File(path)
        if (!dir.isDirectory) return "$path：没有这个目录"
        val names = try {
            dir.list()?.sorted()
        } catch (e: RuntimeException) {
            null
        } ?: return "$path：列不出来（多半是没有权限）"
        val picked = if (nameFilter == null) names else names.filter { it.contains(nameFilter, ignoreCase = true) }
        if (picked.isEmpty()) {
            return if (nameFilter == null) "$path：空目录" else "$path：里面没有名字带 $nameFilter 的文件"
        }
        val shown = picked.take(limit).joinToString("、")
        return if (picked.size > limit) "$path：$shown…共 ${picked.size} 项" else "$path：$shown"
    }

    private fun nodeState(path: String): String {
        val file = File(path)
        if (!file.exists()) return "节点不存在"
        return "节点在（可读 ${file.canRead()}，可写 ${file.canWrite()}，${file.length()} 字节）"
    }

    private fun stateText(state: Int): String = when (state) {
        BluetoothAdapter.STATE_OFF -> "关着（OFF）"
        BluetoothAdapter.STATE_TURNING_ON -> "正在打开（TURNING_ON）"
        BluetoothAdapter.STATE_ON -> "开着（ON）"
        BluetoothAdapter.STATE_TURNING_OFF -> "正在关闭（TURNING_OFF）"
        else -> "未知（$state）"
    }
}
