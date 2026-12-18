package io.github.gcbond.openhc.core.session

import io.github.gcbond.openhc.core.auth.InMemoryTrustStore
import io.github.gcbond.openhc.core.common.identity.DeviceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** 配对时保存的本机身份（deviceId）在蓝牙地址来源变化后可以继续沿用。测试数据都是合成值。 */
class ReceiverConfigDeviceIdTest {

    private fun config(deviceIdOverride: String? = null) = ReceiverConfig(
        identity = Synthetic.IDENTITY,
        bluetoothAddress = Synthetic.BLUETOOTH,
        localIp = Synthetic.LOCAL_IP,
        controlPort = Synthetic.PORT,
        display = DisplaySettings(1280, 720, 30, dpi = 160, density = 1.0),
        authEnvelopeVersion = Synthetic.ENVELOPE_VERSION,
        trustStore = InMemoryTrustStore(),
        deviceIdOverride = deviceIdOverride,
    )

    @Test
    fun defaultIdComesFromTheBluetoothAddress() {
        assertEquals(DeviceId.hex(Synthetic.IDENTITY.host, Synthetic.BLUETOOTH), config().deviceId)
    }

    @Test
    fun storedIdentityCanReplaceTheComputedId() {
        val stored = "0123456789ABCDEF".repeat(4)
        assertEquals(stored, config(stored).deviceId)
    }

    @Test
    fun malformedOverrideIsRejectedAtConstruction() {
        assertFailsWith<IllegalArgumentException> { config("1234") }
        assertFailsWith<IllegalArgumentException> { config("0123456789abcdef".repeat(4)) }
    }
}
