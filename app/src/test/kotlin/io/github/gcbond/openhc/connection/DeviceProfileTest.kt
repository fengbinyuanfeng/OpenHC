package io.github.gcbond.openhc.connection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 设备信息卡里两处纯文本挑选：版本类系统属性、解码器清单里 H.264 解码器声明的限制。内容都是合成的。 */
class DeviceProfileTest {

    @Test
    fun picksVersionLikeProperties() {
        val output = """
            [ro.build.version.release]: [4.2.2]
            [ro.build.version.sdk]: [17]
            [persist.sys.byd.version]: [V4.2.2.30.180127]
            [persist.bt.version]: [V0.3.171212]
            [persist.launcher.ver]: [V1.217.171215]
            [ro.telephony.server]: [rild]
            [ro.vendor.build]: [vendor]
            [ro.boot.btmacaddr]: []
            [dalvik.vm.heapsize]: [128m]
        """.trimIndent()
        assertEquals(
            listOf(
                "[ro.build.version.release]: [4.2.2]",
                "[ro.build.version.sdk]: [17]",
                "[persist.sys.byd.version]: [V4.2.2.30.180127]",
                "[persist.bt.version]: [V0.3.171212]",
                "[persist.launcher.ver]: [V1.217.171215]",
            ),
            DeviceProfile.versionPropLines(output),
            "名字里有一节是 version/ver/byd 的留下，server、vendor 这类词不算，值空的不要",
        )
    }

    @Test
    fun nullOrEmptyPropertyDumpGivesExplanation() {
        assertEquals(listOf("（读不到系统属性）"), DeviceProfile.versionPropLines(null))
        assertEquals(listOf("（没有名字像版本号的属性）"), DeviceProfile.versionPropLines("[ro.product.model]: [MX9A0]"))
    }

    @Test
    fun limitTruncatesVersionList() {
        val output = (1..5).joinToString("\n") { "[persist.sys.byd.version$it]: [v$it]" }
        assertEquals(2, DeviceProfile.versionPropLines(output, limit = 2).size)
    }

    @Test
    fun readsAvcDecoderLimits() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <MediaCodecs>
              <MediaCodec name="OMX.Freescale.h264.decoder" type="video/avc">
                <Limit name="size" min="64x64" max="1920x1080" />
                <Limit name="alignment" value="2x2" />
                <Limit name="frame-rate" range="1-30" />
              </MediaCodec>
              <MediaCodec name="OMX.google.h264.decoder" type="video/avc">
                <Limit name="size" min="16x16" max="1280x720" />
                <Limit name="frame-rate" min="1" max="30" />
              </MediaCodec>
              <MediaCodec name="OMX.google.h264.encoder" type="video/avc">
                <Limit name="size" min="16x16" max="1280x720" />
              </MediaCodec>
              <MediaCodec name="OMX.google.mp3.decoder" type="audio/mpeg">
                <Limit name="channel-count" max="2" />
              </MediaCodec>
              <MediaCodec name="OMX.Freescale.h264.decoder.secure" type="video/avc" />
            </MediaCodecs>
        """.trimIndent()
        assertEquals(
            listOf(
                "OMX.Freescale.h264.decoder：size=64x64～1920x1080，frame-rate=1-30",
                "OMX.google.h264.decoder：size=16x16～1280x720，frame-rate=1～30",
            ),
            DeviceProfile.avcLimits(xml),
            "只留 H.264 解码器；编码器、别的类型、没写限制的不要",
        )
    }

    @Test
    fun unreadableOrEmptyCodecsListGivesNothing() {
        assertEquals(emptyList(), DeviceProfile.avcLimits(null))
        assertEquals(emptyList(), DeviceProfile.avcLimits(""))
        assertEquals(emptyList(), DeviceProfile.avcLimits("<MediaCodecs></MediaCodecs>"))
    }

    @Test
    fun decoderWithoutLimitsIsStillListed() {
        val xml = """
            <MediaCodec name="OMX.Freescale.h264.decoder" type="video/avc">
              <Feature name="adaptive-playback" />
            </MediaCodec>
        """.trimIndent()
        assertEquals(listOf("OMX.Freescale.h264.decoder（没写尺寸和帧率）"), DeviceProfile.avcLimits(xml))
    }

    @Test
    fun addressSourcesAreWellFormed() {
        assertFalse(
            BluetoothAddressPolicy.BDADDR_PATH_KEY in BluetoothAddressPolicy.PROPERTY_KEYS,
            "指向文件的属性本身不是地址，不能混进地址属性清单",
        )
        assertTrue(BluetoothAddressPolicy.ADDRESS_FILES.isNotEmpty())
        assertTrue(BluetoothAddressPolicy.ADDRESS_FILES.all { it.startsWith("/") }, "必须是绝对路径")
        assertEquals(
            BluetoothAddressPolicy.ADDRESS_FILES.size,
            BluetoothAddressPolicy.ADDRESS_FILES.distinct().size,
            "不能有重复",
        )
        for (key in listOf("persist.bt.macaddr", "persist.bt.addr", "hw.bt.mac")) {
            assertTrue(key in BluetoothAddressPolicy.PROPERTY_KEYS, key)
        }
        for (key in listOf("bt_mac", "bdaddr", "bd_addr")) {
            assertTrue(key in BluetoothAddressPolicy.SETTINGS_KEYS, key)
        }
    }

    @Test
    fun findsAnAddressInsideArbitraryText() {
        assertEquals("0A:1B:2C:3D:4E:5F", BluetoothAddressPolicy.firstAddressIn("bdaddr=0A:1B:2C:3D:4E:5F\n"))
        assertEquals("aabbccddeeff", BluetoothAddressPolicy.firstAddressIn("aabbccddeeff"))
        assertNull(BluetoothAddressPolicy.firstAddressIn("没有地址"))
        assertNull(BluetoothAddressPolicy.firstAddressIn("0123456789abcdef"), "16 位十六进制不是地址")
    }
}
