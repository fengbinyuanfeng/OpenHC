package io.github.gcbond.openhc.wireless

import kotlin.test.Test
import kotlin.test.assertEquals

/** 诊断日志里「蓝牙相关系统属性」的挑选规则。属性值都是合成值。 */
class BluetoothDiagnosticsTest {

    @Test
    fun picksBluetoothPropertiesAndExcludesWifi() {
        val output = """
            [persist.sys.bt_addr]: [0A:1B:2C:3D:4E:5F]
            [ro.bt.bdaddr]: [AA:BB:CC:DD:EE:FF]
            [persist.vendor.bluetooth.name]: [BYD-MX9A0]
            [wifi.interface.mac]: [11:22:33:44:55:66]
            [ro.wlan.bt_mac]: [11:22:33:44:55:67]
            [eth.hwaddr]: [11:22:33:44:55:68]
            [ro.build.version.sdk]: [17]
        """.trimIndent()
        assertEquals(
            listOf(
                "[persist.sys.bt_addr]: [0A:1B:2C:3D:4E:5F]",
                "[ro.bt.bdaddr]: [AA:BB:CC:DD:EE:FF]",
                "[persist.vendor.bluetooth.name]: [BYD-MX9A0]",
            ),
            BluetoothDiagnostics.bluetoothPropLines(output),
            "名字带 bt/bluetooth 的留下，wifi/wlan/eth 的排除，无关属性不要",
        )
    }

    @Test
    fun nullOutputGivesExplanation() {
        assertEquals(listOf("（读不到系统属性）"), BluetoothDiagnostics.bluetoothPropLines(null))
    }

    @Test
    fun noBluetoothPropertiesGivesExplanation() {
        val output = "[ro.build.version.sdk]: [17]\n[wifi.interface.mac]: [11:22:33:44:55:66]"
        assertEquals(listOf("（没有名字像蓝牙的属性）"), BluetoothDiagnostics.bluetoothPropLines(output))
    }

    @Test
    fun limitTruncatesList() {
        val output = (1..5).joinToString("\n") { "[persist.sys.bt$it]: [v$it]" }
        assertEquals(2, BluetoothDiagnostics.bluetoothPropLines(output, limit = 2).size)
    }

    /** 采集用的命令输出挑选（进程、服务、dumpsys 共用）。 */
    @Test
    fun picksCommandLinesByKeyword() {
        val output = """
            USER PID PPID NAME
            root 1 0 /init
            bluetooth 432 1 /system/bin/bluetoothd

            system 88 1 /system/bin/sdcard
        """.trimIndent()
        assertEquals(
            listOf("bluetooth 432 1 /system/bin/bluetoothd"),
            BluetoothDiagnostics.linesMatching(output, listOf("bluetooth", "hci"), emptyNote = "（没有）"),
            "含关键字的留下，空行和无关行不要，行首尾空白去掉",
        )
    }

    @Test
    fun keepsEveryLineWhenNoKeywordsAreGiven() {
        val output = "第一行\n\n  第二行  \n第三行"
        assertEquals(
            listOf("第一行", "第二行", "第三行"),
            BluetoothDiagnostics.linesMatching(output, null, emptyNote = "（没有）"),
        )
        assertEquals(
            listOf("第一行", "第二行"),
            BluetoothDiagnostics.linesMatching(output, null, limit = 2, emptyNote = "（没有）"),
            "超过上限就截断",
        )
    }

    @Test
    fun noCommandOutputOrNoMatchGivesTheNote() {
        assertEquals(listOf("（读不到）"), BluetoothDiagnostics.linesMatching(null, listOf("bt"), emptyNote = "（读不到）"))
        assertEquals(listOf("（没有）"), BluetoothDiagnostics.linesMatching("root 1 0 /init", listOf("bt"), emptyNote = "（没有）"))
    }

    /** 内核配置里和蓝牙有关的行：没有开起来的项也要留，它正好说明内核没带蓝牙。 */
    @Test
    fun picksKernelBluetoothConfigLines() {
        val config = """
            CONFIG_BT=y
            CONFIG_BT_HCIBTUSB=m
            # CONFIG_BT_RFCOMM is not set
            CONFIG_BLE=y
            CONFIG_CFG80211=m
            CONFIG_HID_SUPPORT=y
        """.trimIndent()
        assertEquals(
            listOf("CONFIG_BT=y", "CONFIG_BT_HCIBTUSB=m", "# CONFIG_BT_RFCOMM is not set", "CONFIG_BLE=y"),
            BluetoothDiagnostics.kernelBluetoothConfigLines(config),
        )
        assertEquals(listOf("（读不到内核配置）"), BluetoothDiagnostics.kernelBluetoothConfigLines(null))
        assertEquals(
            listOf("（内核配置里没有蓝牙相关的项）"),
            BluetoothDiagnostics.kernelBluetoothConfigLines("CONFIG_CFG80211=m"),
        )
        assertEquals(2, BluetoothDiagnostics.kernelBluetoothConfigLines(config, limit = 2).size)
    }
}
