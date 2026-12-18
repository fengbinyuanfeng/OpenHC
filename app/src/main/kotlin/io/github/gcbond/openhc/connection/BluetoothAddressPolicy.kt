package io.github.gcbond.openhc.connection

import io.github.gcbond.openhc.core.common.identity.BluetoothAddress
import java.security.MessageDigest

/** 车机蓝牙地址取自哪里。 */
enum class BluetoothSource {
    /** 车机系统属性。 */
    SYSTEM_PROPERTY,

    /** 用户在设置里手填。 */
    MANUAL,

    /** 前两种都没有时自动生成的固定代用地址（见 [BluetoothAddressPolicy.fallback]），只用于有线连接。 */
    GENERATED,

    /** 都没有：按取不到处理（线上发 `02:00:00:00:00:00`，设备 ID 按退化规则算）。无线连接要求真实地址，会停在这里。 */
    UNAVAILABLE,
}

/** 选定的车机蓝牙地址。[address] 是大写、冒号分隔的文本；取不到时为 null。 */
data class BluetoothChoice(val address: String?, val source: BluetoothSource)

/**
 * 车机蓝牙地址怎么定。纯逻辑。
 *
 * 安卓 6.0 起普通应用读不到本机蓝牙地址（系统只给 `02:00:00:00:00:00`）。有的车机系统把它放在一个普通应用可读的
 * 系统属性里（部分车机把它写在 `persist.sys.bt_addr`）。用户在设置里手填了有效地址时优先用手填的
 * （车主可以借此覆盖系统的值，例如让本应用和车机上另一个投屏应用用不同的身份）；没填就用系统属性；都没有按取不到处理。
 *
 * 地址参与 carInfo、控制通道握手、认证身份和设备信息里的本机标识：**地址变了，手机会把车机当成另一台车**，
 * 之前的配对记录对不上，要重新输入连接码。
 */
object BluetoothAddressPolicy {
    /** 最常用的那个属性名，保留给文档和旧代码引用。 */
    const val SYSTEM_PROPERTY_KEY = "persist.sys.bt_addr"

    /**
     * 车机可能用来存本机蓝牙地址的系统属性名，按可靠性从高到低排。
     * 各家方案商写法不同（高通、联发科、瑞芯微、比亚迪、长城等都有各自的），全部试一遍。
     */
    val PROPERTY_KEYS = listOf(
        "persist.sys.bt_addr",
        // 德赛西威一类车机把地址写在这里，普通应用可读。老车机上这类平台不少，放在前面优先试。
        "persist.vehicle.bt.mac_addr",
        "persist.vendor.bt.bdaddr",
        "persist.bluetooth.bdaddr",
        "ro.bt.bdaddr_path_addr",
        "persist.service.bdroid.bdaddr",
        "ro.boot.btmacaddr",
        "net.hostname.bt",
        "persist.sys.bt.mac",
        "ro.bt.bdaddr",
        "bluetooth.address",
        "persist.bt.mac",
        "ro.bt.mac",
        "ro.bluetooth.address",
        "ro.vendor.bt.bdaddr",
        "persist.radio.btmacaddr",
        "persist.vendor.qcom.bluetooth.bdaddr",
        "bt_mac",
        "ro.product.bt.address",
        // 比亚迪这类把蓝牙交给独立模块的车机、以及老方案商（飞思卡尔 i.MX 一类）的写法。
        "persist.bt.macaddr",
        "persist.bt.addr",
        "persist.bt.bdaddr",
        "persist.sys.bt.macaddr",
        "hw.bt.mac",
        "ro.boot.bt.mac",
    )

    /**
     * 系统属性里写着「本机蓝牙地址存在哪个文件」的键。这个属性本身不是地址（值是路径），
     * 路径指向的文件里才是地址，见 [DeviceInfo] 里按它读文件的那一步。
     *
     * AOSP 从 4.x 起就有这个约定（`ro.bt.bdaddr_path`），飞思卡尔、高通一类老方案商普遍在用；
     * 蓝牙没开时它照样能读——这台车机的安卓蓝牙永远打不开，靠的就是这类不依赖蓝牙服务的来源。
     */
    const val BDADDR_PATH_KEY = "ro.bt.bdaddr_path"

    /**
     * 各方案商放本机蓝牙地址的固定文件路径，[BDADDR_PATH_KEY] 指向的文件排在这些前面。
     *
     * 都是「这台机器自己的蓝牙地址」文件（不是配对设备列表），所以读到就能当本机地址用；
     * 读不到（没有这个文件、或普通应用没有权限）就跳过，不报错。
     */
    val ADDRESS_FILES = listOf(
        "/data/misc/bluedroid/bdaddr",
        "/data/misc/bluetooth/bdaddr",
        "/persist/bdaddr.txt",
        "/persist/bluetooth/.bdaddr",
        "/efs/bluetooth/bt_addr",
    )

    /** Settings.Global / Settings.Secure 里可能存着本机蓝牙地址的键。 */
    val SETTINGS_KEYS = listOf(
        "bluetooth_address",
        "bluetooth_addr",
        "bt_address",
        "bt_mac_address",
        "bt_mac",
        "bluetooth_mac",
        "bdaddr",
        "bd_addr",
    )

    /** getprop 的输出一行一条：`[属性名]: [值]`。 */
    private val PROPERTY_LINE = Regex("""^\[([^]]*)]: \[(.*)]$""")

    /** 值里的地址：冒号或横线分隔的，或者不带分隔的 12 位十六进制；前后不能再挨着十六进制字符。 */
    private val ADDRESS_IN_VALUE = Regex(
        """(?i)(?<![0-9a-f])(?:(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}|[0-9a-f]{12})(?![0-9a-f:-])""",
    )

    /**
     * 从 `getprop` 的输出里挑出「名字像蓝牙、值像地址」的属性，返回 (属性名, 地址文本)，按出现顺序。
     *
     * [PROPERTY_KEYS] 列不全各家的写法，这里不认名字，只看两条：名字里带 bt / bluetooth / bdaddr 一类字样，
     * 值里有一段像地址。名字里带 wifi / wlan / eth 的是网卡地址，不要。挑出来的值能不能用由 [normalize] 说了算。
     */
    fun scanGetProp(output: String): List<Pair<String, String>> =
        output.lineSequence().mapNotNull { line ->
            val match = PROPERTY_LINE.matchEntire(line) ?: return@mapNotNull null
            val (key, value) = match.destructured
            if (!looksLikeBluetoothKey(key)) return@mapNotNull null
            firstAddressIn(value)?.let { key to it }
        }.toList()

    /**
     * 从一段文本里取出第一个像蓝牙地址的值（冒号或横线分隔，或 12 位十六进制）；没有返回 null。
     *
     * 属性值和地址文件里的内容格式不统一（有的带分隔符、有的不带、有的前后还有别的字），
     * 所以统一按「文本里找一段像地址的」处理。能不能用仍由 [normalize] 说了算。
     */
    fun firstAddressIn(text: String): String? = ADDRESS_IN_VALUE.find(text)?.value

    private fun looksLikeBluetoothKey(key: String): Boolean {
        val name = key.lowercase()
        if (listOf("wifi", "wlan", "eth").any { it in name }) return false
        return listOf("bt", "bluetooth", "bdaddr", "bd_addr").any { it in name }
    }

    /** 全 0、全 F：属性没初始化或读错了。 */
    private val INVALID = setOf("00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF", BluetoothAddress.UNAVAILABLE)

    fun choose(systemProperty: String?, manual: String?): BluetoothChoice {
        normalize(manual)?.let { return BluetoothChoice(it, BluetoothSource.MANUAL) }
        normalize(systemProperty)?.let { return BluetoothChoice(it, BluetoothSource.SYSTEM_PROPERTY) }
        return BluetoothChoice(null, BluetoothSource.UNAVAILABLE)
    }

    /**
     * 无线连接用的地址：**手填的优先**，没填才用系统里读到的。
     *
     * 为什么手填优先：从系统读地址本来就没有可靠办法（安卓 6 起公开接口一律给占位值），只能碰运气去猜厂商写在哪个
     * 属性里。猜错了会读到一个**看起来合法但其实是别的设备**的地址，二维码里就带着错地址，手机拿去连车机蓝牙永远
     * 连不上，车机这边只停在「等扫码」、不报任何错——这比读不到更难查。
     *
     * 所以让车主手填的地址压过系统读到的值：车主照着「关于本机」填的那一份一定是真的。系统读到的值只在没填时兜底。
     */
    fun chooseForWireless(systemProperty: String?, manual: String?): BluetoothChoice {
        normalize(manual)?.let { return BluetoothChoice(it, BluetoothSource.MANUAL) }
        normalize(systemProperty)?.let { return BluetoothChoice(it, BluetoothSource.SYSTEM_PROPERTY) }
        return BluetoothChoice(null, BluetoothSource.UNAVAILABLE)
    }

    /** 第一个字节的「本地管理」位为 1：这类地址是软件编出来的，不会是蓝牙芯片的出厂地址。 */
    fun isLocallyAdministered(address: String): Boolean =
        BluetoothAddress.parse(address)[0].toInt() and 0x02 != 0

    /**
     * 由 [seed] 推出一个固定的代用蓝牙地址（大写、冒号分隔，本地管理位为 1）：同一台车机每次算出来一样。
     *
     * 读不到真实地址时用它代替 `02:00:00:00:00:00` 占位值：占位值在手机看来不是一台正常的车，首次配对成功后，
     * 下次免码回连可能验签失败（错误 17）。代用地址不是真实地址，但每次连接都一样，手机就能把车机认成同一台车。
     */
    fun fallback(seed: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        val bytes = ByteArray(BluetoothAddress.SIZE)
        // 低两位 10：本地管理、单播。其余 5 字节直接取哈希，不同车机之间尽量不撞。
        bytes[0] = ((digest[0].toInt() and 0xFC) or 0x02).toByte()
        System.arraycopy(digest, 1, bytes, 1, BluetoothAddress.SIZE - 1)
        return BluetoothAddress.format(bytes)
    }

    /**
     * 整理成 `AA:BB:CC:DD:EE:FF`：接受冒号或 `-` 分隔、大小写，也接受不带分隔的 12 位十六进制；
     * 前后空白去掉。格式不对，或是全 0、全 F、`02:00:00:00:00:00` 这类占位值，返回 null。
     */
    fun normalize(text: String?): String? {
        val trimmed = text?.trim() ?: return null
        val withSeparators = if (trimmed.length == 12 && trimmed.all { it.isAsciiHex() }) {
            trimmed.chunked(2).joinToString(":")
        } else {
            trimmed
        }
        val bytes = try {
            BluetoothAddress.parse(withSeparators)
        } catch (e: IllegalArgumentException) {
            return null
        }
        val formatted = BluetoothAddress.format(bytes)
        return formatted.takeIf { it !in INVALID }
    }

    private fun Char.isAsciiHex() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
