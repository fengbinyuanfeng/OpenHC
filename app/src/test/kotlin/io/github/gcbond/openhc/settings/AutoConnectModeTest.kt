package io.github.gcbond.openhc.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 「自动连接手机」两种模式：默认车机客户端模式。 */
class AutoConnectModeTest {

    @Test
    fun defaultIsClientMode() {
        assertEquals(AutoConnectMode.CLIENT, AutoConnectMode.DEFAULT)
    }

    @Test
    fun onlyOffMeansDisabled() {
        assertTrue(AutoConnectMode.CLIENT.enabled)
        assertFalse(AutoConnectMode.OFF.enabled)
    }

    @Test
    fun unknownOrOldStoredNameFallsBackToDefault() {
        assertEquals(AutoConnectMode.CLIENT, AutoConnectMode.fromName(null))
        assertEquals(AutoConnectMode.CLIENT, AutoConnectMode.fromName(""))
        assertEquals(AutoConnectMode.CLIENT, AutoConnectMode.fromName("NOT_A_MODE"))
        // 旧版本写的「自动」「BLE 广播」：那两种模式已经删了，按默认的车机客户端模式来。
        assertEquals(AutoConnectMode.CLIENT, AutoConnectMode.fromName("AUTO"))
        assertEquals(AutoConnectMode.CLIENT, AutoConnectMode.fromName("BEACON"))
        assertEquals(AutoConnectMode.OFF, AutoConnectMode.fromName("OFF"))
        assertEquals(AutoConnectMode.CLIENT, AutoConnectMode.fromName("CLIENT"))
    }
}
