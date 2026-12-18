package io.github.gcbond.openhc.connection

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import io.github.gcbond.openhc.platform.bluetooth.BluetoothStatus
import io.github.gcbond.openhc.platform.media.DisplayRefreshRate
import java.io.File
import java.io.IOException

/**
 * 一个蓝牙地址候选值，以及它是从哪儿读到的（只用于设置页诊断展示）。
 *
 * [usable] 为 false 表示读到了、但值不能直接用于二维码（占位值或格式不对），界面上会标出来。
 */
internal data class BluetoothAddressCandidate(
    val address: String,
    val source: String,
    val usable: Boolean = true,
)

/** 从系统读车机的蓝牙地址和屏幕参数。 */
internal object DeviceInfo {

    /**
     * 依次尝试各种能读到本机蓝牙地址的地方，返回第一个像真实地址的值；都读不到返回 null。
     *
     * 安卓 6.0 起普通应用拿不到本机蓝牙地址（公开接口一律给 `02:00:00:00:00:00`），但车机厂商通常会在系统属性
     * 或系统设置里留一份，所以这里按「最可能是真地址」的顺序逐个试：
     * 1. 蓝牙服务的内部接口（安卓 6 以前蓝牙开着时是真地址）和蓝牙芯片在系统里的节点；
     * 2. 存本机地址的文件（`ro.bt.bdaddr_path` 指向的那个和几个通用路径，蓝牙没开也读得到）；
     * 3. 一批常见的蓝牙地址系统属性（不同方案商写法不同，[BluetoothAddressPolicy.PROPERTY_KEYS] 里都列了）；
     * 4. `Settings.Global` / `Settings.Secure` 里几个常见的键（部分车机系统把地址写在这里，普通应用可读）；
     * 5. 公开的 `BluetoothAdapter.getAddress()`（安卓 6 之前是真地址，之后多半是占位值，试一下不吃亏）；
     * 6. 前面都没读到时，把 `getprop` 列出的全部属性翻一遍，找名字像蓝牙、值像地址的（厂商自创的属性名）。
     *
     * 每个候选值都过一遍 [BluetoothAddressPolicy.normalize]，占位值（全 0、全 F、`02:00:00:00:00:00`）和格式不对的
     * 直接跳过，所以这里返回的一定是能直接用的地址。全都读不到时返回 null，界面上让车主手填。
     *
     * 安卓 6 以前蓝牙关着时，蓝牙服务没有连上系统，1、5 两条都读不到；2、3、4 不依赖蓝牙服务，
     * 车机把地址写在这些地方的话，蓝牙关着也读得到。
     */
    fun systemBluetoothAddress(context: Context? = null): String? {
        // 反射蓝牙服务内部接口拿到的地址是最可靠的（实测某车机只有这条路读到的是「关于本机」里的真地址），
        // 所以放在最前面；读不到再退回芯片节点、地址文件、属性、Settings、公开接口。
        usable(internalServiceAddress())?.let { return it }
        sysfsAddresses().firstNotNullOfOrNull { usable(it) }?.let { return it }
        addressFiles().firstNotNullOfOrNull { usable(it.first) }?.let { return it }
        for (key in BluetoothAddressPolicy.PROPERTY_KEYS) {
            usable(systemProperty(key))?.let { return it }
        }
        if (context != null) {
            for (key in BluetoothAddressPolicy.SETTINGS_KEYS) {
                usable(settingsValue(context, key))?.let { return it }
            }
        }
        usable(adapterAddress())?.let { return it }
        for ((_, value) in scannedProperties) {
            usable(value)?.let { return it }
        }
        return null
    }

    /**
     * 反射 `BluetoothAdapter.mService`（`IBluetooth` 接口）直接调它的无参 `getAddress()`。
     *
     * 公开的 `BluetoothAdapter.getAddress()` 走的是另一条路，安卓 6 起会给普通应用换成占位值；而蓝牙服务本身
     * 在不少车机 ROM 上没有这个限制，返回的是真实地址。字段名 `mService` 从安卓 4.2 一直到 13 都没改过。
     *
     * 这是隐藏接口，只在读不到时静默失败：调用方拿不到就继续试别的来源。
     */
    @SuppressLint("PrivateApi", "HardwareIds")
    private fun internalServiceAddress(): String? = try {
        val adapter = Class.forName("android.bluetooth.BluetoothAdapter")
            .getMethod("getDefaultAdapter")
            .invoke(null) ?: return null
        val serviceField = adapter.javaClass.getDeclaredField("mService").apply { isAccessible = true }
        val service = serviceField.get(adapter) ?: return null
        val getAddress = Class.forName("android.bluetooth.IBluetooth").getMethod("getAddress")
        (getAddress.invoke(service) as? String)?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    } catch (e: RuntimeException) {
        null
    } catch (e: LinkageError) {
        null
    }

    /**
     * 蓝牙芯片在系统里的节点（`/sys/class/bluetooth/hci0/address` 一类）里写的地址，按 hci0、hci1… 的顺序。
     * 用标准蓝牙栈的车机上有，普通应用能读；蓝牙不在安卓手里（由另一个模块管）的车机上没有，返回空列表。
     */
    private fun sysfsAddresses(): List<String> {
        val values = ArrayList<String>()
        for (index in 0 until SYSFS_HCI_COUNT) {
            val value = try {
                File("/sys/class/bluetooth/hci$index/address").readText().trim()
            } catch (e: IOException) {
                continue
            } catch (e: RuntimeException) {
                continue
            }
            if (value.isNotEmpty()) values += value
        }
        return values
    }

    /**
     * 存本机蓝牙地址的文件：先读系统属性 [BluetoothAddressPolicy.BDADDR_PATH_KEY] 指向的那个（各家方案商自己指定），
     * 再读几个通用路径。返回 (地址文本, 来源说明)。
     *
     * 这些文件不依赖蓝牙服务，蓝牙关着、甚至安卓这层蓝牙根本打不开时也读得到——这台比亚迪车机就是这种情况
     * （蓝牙由另一个模块管，安卓这层的蓝牙永远停在「关着」），所以这条路值得单独试。
     * 文件不存在或没有权限读就跳过；文件里除了地址还有别的字也不要紧，取第一段像地址的。
     */
    private fun addressFiles(): List<Pair<String, String>> {
        val values = ArrayList<Pair<String, String>>()
        val paths = ArrayList<Pair<String, String>>()
        systemProperty(BluetoothAddressPolicy.BDADDR_PATH_KEY)?.let { path ->
            paths += path.trim() to "属性 ${BluetoothAddressPolicy.BDADDR_PATH_KEY} 指向的文件"
        }
        for (path in BluetoothAddressPolicy.ADDRESS_FILES) {
            paths += path to "地址文件 $path"
        }
        for ((path, source) in paths) {
            val text = try {
                File(path).readText()
            } catch (e: IOException) {
                continue
            } catch (e: RuntimeException) {
                continue
            }
            BluetoothAddressPolicy.firstAddressIn(text)?.let { values += it to source }
        }
        return values
    }

    /**
     * `getprop` 列出的全部属性里名字像蓝牙的（[BluetoothAddressPolicy.scanGetProp]）。
     * 要起一个进程，比读固定几个属性慢，所以只在前面那些来源都没读到时才用；结果进程里只取一次。
     */
    private val scannedProperties: List<Pair<String, String>> by lazy {
        val output = getPropOutput() ?: return@lazy emptyList()
        BluetoothAddressPolicy.scanGetProp(output)
    }

    /** `getprop` 的全部输出（一行一条 `[属性名]: [值]`）；起不了进程时返回 null。 */
    fun getPropOutput(): String? = try {
        val process = Runtime.getRuntime().exec(arrayOf("/system/bin/getprop"))
        val output = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        output
    } catch (e: Exception) {
        null
    }

    /**
     * 诊断日志用：蓝牙开关状态，加上每个来源读到的原始值（含占位值）。读不到地址时记一笔，
     * 对着日志就能看出车机把地址放在了哪里、或者只是蓝牙没开。
     */
    fun describeForLog(context: Context): String {
        val state = when (BluetoothStatus.state(BluetoothStatus.adapter(context))) {
            BluetoothStatus.State.ON -> "开着"
            BluetoothStatus.State.OFF -> "关着"
            BluetoothStatus.State.UNSUPPORTED -> "不可用"
        }
        val candidates = bluetoothAddressCandidates(context)
        val listed = if (candidates.isEmpty()) {
            "各来源都没有值"
        } else {
            candidates.joinToString("、") { "${it.address}←${it.source}${if (it.usable) "" else "（不可用）"}" }
        }
        return "车机蓝牙$state；读到的候选：$listed"
    }

    private fun usable(raw: String?): String? = BluetoothAddressPolicy.normalize(raw)

    /**
     * 把所有能读到的蓝牙地址候选都列出来（含来源名），给设置页「自动读取」做诊断用。
     *
     * [systemBluetoothAddress] 只返回第一个能用的值；一旦那个值其实是错的（例如某个厂商属性里存的是别的设备的地址），
     * 车主没法知道错在哪、也没法判断该手填哪个。这里把每个来源的值都摊开，车主可以对着「关于本机」挑正确的那个。
     *
     * 同一个地址可能被好几个属性重复记录，这里按地址去重，来源名用「、」连起来，列表才不会太长。
     * 占位值（全 0、全 F、`02:00:00:00:00:00`）和格式不对的值也会列出来，但标记为不可用——车主能看出
     * 「这个属性确实存在、只是里面是占位值」，这对判断车机把真地址放在哪很有用。
     */
    fun bluetoothAddressCandidates(context: Context? = null): List<BluetoothAddressCandidate> {
        val raw = ArrayList<Pair<String, String>>()
        // 与 systemBluetoothAddress 的顺序一致：最可靠的排在最前面。
        internalServiceAddress()?.let { raw += it to "蓝牙服务内部接口" }
        sysfsAddresses().forEach { raw += it to "蓝牙芯片节点" }
        addressFiles().forEach { (address, source) -> raw += address to source }
        for (key in BluetoothAddressPolicy.PROPERTY_KEYS) {
            systemProperty(key)?.let { raw += it to "属性 $key" }
        }
        if (context != null) {
            for (key in BluetoothAddressPolicy.SETTINGS_KEYS) {
                settingsValue(context, key)?.let { raw += it to "设置 $key" }
            }
        }
        adapterAddress()?.let { raw += it to "蓝牙适配器接口" }
        // 翻全部属性找出来的，属性名多半不在上面那张清单里；在清单里的已经在上面列过，不重复。
        val listedKeys = BluetoothAddressPolicy.PROPERTY_KEYS.toSet()
        for ((key, value) in scannedProperties) {
            if (key !in listedKeys) raw += value to "属性 $key"
        }

        // 按「整理后的地址」分组：能整理成标准写法的归到一起，整理不了的按原值分组。
        val grouped = LinkedHashMap<String, MutableList<String>>()
        val normalizedOf = HashMap<String, String?>()
        for ((value, source) in raw) {
            val normalized = BluetoothAddressPolicy.normalize(value)
            val key = normalized ?: value.trim()
            normalizedOf[key] = normalized
            grouped.getOrPut(key) { ArrayList() } += source
        }
        return grouped.map { (key, sources) ->
            val normalized = normalizedOf[key]
            BluetoothAddressCandidate(
                address = normalized ?: key,
                source = sources.joinToString("、"),
                usable = normalized != null,
            )
        }
    }

    /** 读一个系统属性，没有这个属性、值是空的或读不到时返回 null。诊断（[probeAddressSources]）也用它。 */
    @SuppressLint("PrivateApi")
    fun systemProperty(key: String): String? = try {
        val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        (get.invoke(null, key) as? String)?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    } catch (e: RuntimeException) {
        null
    }

    /** 从 Settings.Global 和 Settings.Secure 里找一个键；两边都没有返回 null。 */
    @SuppressLint("HardwareIds")
    private fun settingsValue(context: Context, key: String): String? {
        // Settings.Global 是 API 17 才有；安卓 4.1 上 Compat 会退回 Settings.Secure。
        val global = io.github.gcbond.openhc.compat.Compat.globalString(context, key)
        if (!global.isNullOrBlank()) return global
        return try {
            android.provider.Settings.Secure.getString(context.contentResolver, key)
        } catch (e: RuntimeException) {
            null
        }
    }

    /** 反射 `BluetoothAdapter.getAddress()`：安卓 6 起对普通应用返回占位值，会被 [usable] 过滤掉。 */
    @SuppressLint("PrivateApi", "HardwareIds")
    private fun adapterAddress(): String? = try {
        val adapter = Class.forName("android.bluetooth.BluetoothAdapter")
            .getMethod("getDefaultAdapter")
            .invoke(null) ?: return null
        (adapter.javaClass.getMethod("getAddress").invoke(adapter) as? String)?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    } catch (e: RuntimeException) {
        null
    }

    /** 默认屏幕（车机主屏）的实际像素、DPI 和按刷新率算出的帧率。 */
    fun screen(context: Context): ScreenSpec {
        // DisplayManager 是 API 17 才有；安卓 4.1 上退回 WindowManager.getDefaultDisplay。
        val display = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.JELLY_BEAN_MR1) {
            (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager)?.defaultDisplay
        }
        val metrics = DisplayMetrics()
        val size = Point()
        if (display != null) {
            // getRealSize/getRealMetrics 是 API 17 才有，Compat 里按版本选实现。
            val (w, h) = io.github.gcbond.openhc.compat.Compat.realSize(display)
            size.set(w, h)
            @Suppress("DEPRECATION")
            display.getMetrics(metrics)
        }
        if (size.x <= 0 || size.y <= 0) {
            val fallback = context.resources.displayMetrics
            size.set(fallback.widthPixels, fallback.heightPixels)
            metrics.densityDpi = fallback.densityDpi
        }
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else DisplayMetrics.DENSITY_DEFAULT
        return ScreenSpec(size.x, size.y, dpi, DisplayRefreshRate.declaredFps(context))
    }

    // ---------- 逐来源探测（只给诊断采集用，不参与任何连接决策） ----------

    /**
     * 把每个蓝牙地址来源逐个读一遍，连「为什么读不到」一起写成一行。
     *
     * [systemBluetoothAddress] 和 [bluetoothAddressCandidates] 只关心「有没有能用的值」，读不到就悄悄跳过；
     * 采集时要分清这几种情况——「没有这个属性」「有属性但值是空的」「文件不存在」「没有权限读」
     * 「蓝牙服务没连上系统」——它们对应的处理完全不同。地址能不能用仍按 [BluetoothAddressPolicy.normalize] 判断。
     */
    fun probeAddressSources(context: Context? = null): List<String> {
        val out = ArrayList<String>()
        out += probeInternalService()
        for (index in 0 until SYSFS_HCI_COUNT) {
            out += probeFile("/sys/class/bluetooth/hci$index/address", "蓝牙芯片节点")
        }
        val pathValue = probeProperty(BluetoothAddressPolicy.BDADDR_PATH_KEY)
        out += when (pathValue.state) {
            PropertyState.MISSING -> "属性 ${BluetoothAddressPolicy.BDADDR_PATH_KEY}：没有这个属性"
            PropertyState.EMPTY -> "属性 ${BluetoothAddressPolicy.BDADDR_PATH_KEY}：有这个属性，值是空的"
            PropertyState.ERROR -> "属性 ${BluetoothAddressPolicy.BDADDR_PATH_KEY}：读出错"
            PropertyState.VALUE -> "属性 ${BluetoothAddressPolicy.BDADDR_PATH_KEY}：指向 ${pathValue.value}"
        }
        if (pathValue.state == PropertyState.VALUE) {
            out += probeFile(pathValue.value!!.trim(), "${BluetoothAddressPolicy.BDADDR_PATH_KEY} 指向的文件")
        }
        for (path in BluetoothAddressPolicy.ADDRESS_FILES) {
            out += probeFile(path, "地址文件")
        }
        for (key in BluetoothAddressPolicy.PROPERTY_KEYS) {
            out += propertyLine(key, probeProperty(key))
        }
        if (context != null) {
            for (key in BluetoothAddressPolicy.SETTINGS_KEYS) {
                out += probeSetting(context, key)
            }
        }
        val scanned = scannedProperties
        out += if (scanned.isEmpty()) {
            "全部属性里名字像蓝牙、值像地址的：没有"
        } else {
            "全部属性里名字像蓝牙、值像地址的：" +
                scanned.joinToString("、") { (key, value) -> "$key=$value${usableNote(value)}" }
        }
        return out
    }

    private enum class PropertyState { MISSING, EMPTY, VALUE, ERROR }

    private class PropertyProbe(val state: PropertyState, val value: String?)

    /**
     * 读一个系统属性并分清「没有这个属性」和「有属性但值是空的」：单参的 `get` 两种情况都返回空串，
     * 这里用带默认值的那个重载，拿到默认值就说明属性不存在。
     */
    @SuppressLint("PrivateApi")
    private fun probeProperty(key: String): PropertyProbe {
        val getter = try {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java, String::class.java)
        } catch (e: Throwable) {
            return PropertyProbe(PropertyState.ERROR, null)
        }
        return try {
            val value = getter.invoke(null, key, PROPERTY_MISSING) as? String
            when {
                value == null || value == PROPERTY_MISSING -> PropertyProbe(PropertyState.MISSING, null)
                value.isBlank() -> PropertyProbe(PropertyState.EMPTY, "")
                else -> PropertyProbe(PropertyState.VALUE, value)
            }
        } catch (e: Throwable) {
            PropertyProbe(PropertyState.ERROR, null)
        }
    }

    private fun propertyLine(key: String, probe: PropertyProbe): String = when (probe.state) {
        PropertyState.MISSING -> "属性 $key：没有这个属性"
        PropertyState.EMPTY -> "属性 $key：有这个属性，值是空的"
        PropertyState.ERROR -> "属性 $key：读出错"
        PropertyState.VALUE -> "属性 $key：${probe.value}${usableNote(probe.value ?: "")}"
    }

    private fun probeSetting(context: Context, key: String): String {
        val global = io.github.gcbond.openhc.compat.Compat.globalString(context, key)
        val secure = try {
            android.provider.Settings.Secure.getString(context.contentResolver, key)
        } catch (e: RuntimeException) {
            null
        }
        return when {
            !global.isNullOrBlank() -> "设置 $key（Global）：$global${usableNote(global)}"
            !secure.isNullOrBlank() -> "设置 $key（Secure）：$secure${usableNote(secure)}"
            global != null || secure != null -> "设置 $key：有这个键，值是空的"
            else -> "设置 $key：没有这个键"
        }
    }

    private fun probeFile(path: String, label: String): String {
        val file = File(path)
        if (!file.exists()) return "$label $path：文件不存在"
        if (!file.canRead()) return "$label $path：文件在，但没有权限读"
        return try {
            val text = file.readText()
            val address = BluetoothAddressPolicy.firstAddressIn(text)
            if (address == null) {
                "$label $path：文件在（${text.length} 字节），里面没有像地址的内容"
            } else {
                "$label $path：$address${usableNote(address)}"
            }
        } catch (e: IOException) {
            "$label $path：读出错（${e.javaClass.simpleName}）"
        } catch (e: RuntimeException) {
            "$label $path：读出错（${e.javaClass.simpleName}）"
        }
    }

    /**
     * 蓝牙服务内部接口（`BluetoothAdapter.mService` → `IBluetooth.getAddress()`）到底卡在哪一步：
     * 没有适配器、字段没了、服务是空的（蓝牙关着时就是这样）、还是调用抛了异常。
     */
    @SuppressLint("PrivateApi", "HardwareIds")
    private fun probeInternalService(): String = try {
        val adapter = Class.forName("android.bluetooth.BluetoothAdapter")
            .getMethod("getDefaultAdapter")
            .invoke(null)
        if (adapter == null) {
            "蓝牙服务内部接口：没有适配器"
        } else {
            val service = adapter.javaClass.getDeclaredField("mService").apply { isAccessible = true }.get(adapter)
            if (service == null) {
                "蓝牙服务内部接口：mService 是空的（蓝牙服务没连上系统，蓝牙关着时就是这样）"
            } else {
                val value = Class.forName("android.bluetooth.IBluetooth").getMethod("getAddress").invoke(service) as? String
                "蓝牙服务内部接口：mService=${service.javaClass.name}，地址 ${value?.ifBlank { "（空串）" } ?: "（没返回）"}" +
                    usableNote(value ?: "")
            }
        }
    } catch (e: Throwable) {
        "蓝牙服务内部接口：读不到（${e.javaClass.simpleName}：${e.message}）"
    }

    private fun usableNote(raw: String): String =
        if (BluetoothAddressPolicy.normalize(raw) != null) "（可用）" else "（不可用：占位值或格式不对）"

    private const val SYSFS_HCI_COUNT = 4

    /** 带默认值的 `SystemProperties.get` 拿到它，就说明属性不存在。 */
    private const val PROPERTY_MISSING = " openhc-missing"
}
