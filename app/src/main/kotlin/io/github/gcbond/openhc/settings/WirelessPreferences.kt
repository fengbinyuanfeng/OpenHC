package io.github.gcbond.openhc.settings

import android.content.Context
import androidx.core.content.edit
import io.github.gcbond.openhc.platform.wifi.CarHotspotSettings
import io.github.gcbond.openhc.platform.wifi.WifiBand

/**
 * 无线连接方式与自动连接手机的设置（单独一个 SharedPreferences 文件）。开关切换立即生效。
 * 任意线程可读写。
 */
class WirelessPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * 只用数据线连接（默认关）：开着时完全不做无线——不自动连手机、不开热点、不理会手机蓝牙连上，
     * 「开始无线连接」也开始不了。只影响无线，有线照常。
     */
    var wiredOnly: Boolean
        get() = prefs.getBoolean(KEY_WIRED_ONLY, false)
        set(value) = prefs.edit { putBoolean(KEY_WIRED_ONLY, value) }

    /**
     * 自动连接手机的模式（默认 [AutoConnectMode.CLIENT]：车机客户端模式，即快速回连）。
     *
     * - 车机客户端模式：应用启动、回到前台时，车机主动去拨用无线连成功过的手机（[knownPhones]）；
     *   手机蓝牙连上车机时也拨（由系统广播拉起，见 BluetoothConnectionReceiver）。
     * - 关闭：什么都不做。
     *
     * 旧版本只有一个开关（键 [KEY_CONNECT_ON_BLUETOOTH]，默认开）：没写过新模式时按它迁移，开 → 车机客户端模式，关 → 关闭。
     * 旧版本写下的「自动」「BLE 广播」两个模式已删除，读到时按 [AutoConnectMode.fromName] 回落到车机客户端模式。
     */
    var autoConnectMode: AutoConnectMode
        get() {
            if (prefs.contains(KEY_AUTO_CONNECT_MODE)) return AutoConnectMode.fromName(prefs.getString(KEY_AUTO_CONNECT_MODE, null))
            // 老版本只存过一个布尔开关（默认开）：开着的按「车机客户端模式」算，关着的按「关闭」。
            return if (prefs.getBoolean(KEY_CONNECT_ON_BLUETOOTH, true)) AutoConnectMode.CLIENT else AutoConnectMode.OFF
        }
        set(value) {
            prefs.edit {
                putString(KEY_AUTO_CONNECT_MODE, value.name)
                // 旧键一起写：老版本（或回退到老版本）读到的仍然是「开 / 关」，不会因为新模式看不懂而变成开。
                putBoolean(KEY_CONNECT_ON_BLUETOOTH, value.enabled)
            }
        }

    /** 自动连接开着（不是「关闭」）。旧代码按布尔开关判断的地方改看这个。 */
    val connectOnBluetooth: Boolean get() = autoConnectMode.enabled

    /**
     * 首页显示「快速回连」按钮（默认开）：开着时首页在「开始连接」左边多一个「快速回连」，一点就拨上次连成功的那台手机。
     * 和「自动连接手机」的模式无关——模式是启动 / 回前台时自动连，这个按钮是车主自己点。
     */
    var quickConnect: Boolean
        get() = prefs.getBoolean(KEY_QUICK_CONNECT, true)
        set(value) = prefs.edit { putBoolean(KEY_QUICK_CONNECT, value) }

    /**
     * 无线方式选「WiFi 直连」（默认关，即车机开热点；试验）：手机认证通过后车机建 WiFi 直连组让手机加入、不开本地热点，
     * 优先 5 GHz。下一次无线连接生效（见 [usesWifiDirect]）。
     */
    var wifiDirect: Boolean
        get() = prefs.getBoolean(KEY_WIFI_DIRECT, false)
        set(value) = prefs.edit { putBoolean(KEY_WIFI_DIRECT, value) }

    /** 下一次无线连接真的走 WiFi 直连：选了直连（没选车机自带热点），而且系统支持（[wifiDirectSupported]）。 */
    val usesWifiDirect: Boolean get() = wifiDirect && !carHotspot && wifiDirectSupported

    /**
     * 无线方式选「车机自带热点」（试验，默认关）：车主先在车机设置里打开车机自带的热点，OpenHC 不开本地热点，
     * 用车主填的热点名、密码和频段（[carHotspotSettings]）。安卓 4.x～7.x 上反射开热点成功率低，走这条路最稳。
     * 和 [wifiDirect] 二选一，设置页保证只开一个。
     */
    var carHotspot: Boolean
        get() = prefs.getBoolean(KEY_CAR_HOTSPOT, false)
        set(value) = prefs.edit { putBoolean(KEY_CAR_HOTSPOT, value) }

    /** 车机自带热点的名称（车主填的，原样）。 */
    var carHotspotName: String
        get() = prefs.getString(KEY_CAR_HOTSPOT_NAME, null).orEmpty()
        set(value) = prefs.edit { putString(KEY_CAR_HOTSPOT_NAME, value) }

    /** 车机自带热点的密码（车主填的，原样；不写日志）。 */
    var carHotspotPassword: String
        get() = prefs.getString(KEY_CAR_HOTSPOT_PASSWORD, null).orEmpty()
        set(value) = prefs.edit { putString(KEY_CAR_HOTSPOT_PASSWORD, value) }

    /** 车机自带热点开在 5 GHz（默认）还是 2.4 GHz：报给手机的频率按它推测。 */
    var carHotspotFiveGhz: Boolean
        get() = prefs.getBoolean(KEY_CAR_HOTSPOT_5G, true)
        set(value) = prefs.edit { putBoolean(KEY_CAR_HOTSPOT_5G, value) }

    /** 下一次无线连接用的车机自带热点；没选这种方式、或名称密码没填时为 null。 */
    fun carHotspotSettings(): CarHotspotSettings? {
        if (!carHotspot) return null
        val name = carHotspotName
        val password = carHotspotPassword
        if (name.isEmpty() || password.isEmpty()) return null
        return CarHotspotSettings(name, password, if (carHotspotFiveGhz) WifiBand.GHZ_5 else WifiBand.GHZ_2)
    }

    /** 用无线连成功过（投屏开始过）的手机的蓝牙地址（大写），最近连成功的在最后。「自动连接手机」只拨这些手机。 */
    val knownPhoneList: List<String>
        get() = prefs.getString(KEY_KNOWN_PHONES, null)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

    val knownPhones: Set<String> get() = knownPhoneList.toSet()

    /** 最近一次用无线连成功的手机（大写的蓝牙地址）：打开本应用时拨它。 */
    val lastPhone: String? get() = knownPhoneList.lastOrNull()

    /** 记下一台连成功的手机，当作最近那台；最多记 [MAX_KNOWN_PHONES] 台，多了丢掉最早的。返回这台手机是不是第一次记下。 */
    @Synchronized
    fun rememberPhone(address: String): Boolean {
        val key = address.trim().uppercase()
        val known = knownPhoneList
        val next = (known - key + key).takeLast(MAX_KNOWN_PHONES)
        prefs.edit { putString(KEY_KNOWN_PHONES, next.joinToString(",")) }
        return key !in known
    }

    /**
     * 忘掉「连成功过的手机」。切换蓝牙通道（内置 / 外置 dongle）时调用：
     * 两颗控制器的地址和配对关系都不一样，旧通道记下的手机拨过去只会一直失败。
     */
    fun forgetKnownPhones() {
        prefs.edit { remove(KEY_KNOWN_PHONES) }
    }

    companion object {
        private const val FILE = "openhc-wireless"
        private const val KEY_WIRED_ONLY = "wired_only"
        private const val KEY_QUICK_CONNECT = "quick_connect"
        private const val KEY_CONNECT_ON_BLUETOOTH = "connect_on_bluetooth"
        private const val KEY_AUTO_CONNECT_MODE = "auto_connect_mode"
        private const val KEY_KNOWN_PHONES = "known_phones"

        /** 「连成功过的手机」最多记几台。 */
        const val MAX_KNOWN_PHONES = 5

        /**
         * 系统支持「WiFi 直连」这种无线方式。安卓 10 起有公开的「按频率建组」接口；安卓 6～9 靠系统内部的设信道接口，
         * 有的车机不认，建组时会明说（见 WifiDirectGroupOwner）。安卓 4.x 上 WifiP2pManager 也有（API 14 起），
         * 同样交给运行时去试，建不起来时按没建成报。
         */
        val wifiDirectSupported: Boolean get() = true
        private const val KEY_WIFI_DIRECT = "wifi_direct"
        private const val KEY_CAR_HOTSPOT = "car_hotspot"
        private const val KEY_CAR_HOTSPOT_NAME = "car_hotspot_name"
        private const val KEY_CAR_HOTSPOT_PASSWORD = "car_hotspot_password"
        private const val KEY_CAR_HOTSPOT_5G = "car_hotspot_5g"
    }
}
