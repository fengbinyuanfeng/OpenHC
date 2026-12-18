package io.github.gcbond.openhc.platform.bluetooth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 等蓝牙打开：轮询、超时、最后一刻切过来的处理。 */
class BluetoothPowerTest {

    private class FakeClock(private val pollMillis: Long) {
        var millis = 0L
        var sleeps = 0
        fun now() = millis
        fun sleep(ms: Long) {
            sleeps++
            millis += ms
        }
    }

    @Test
    fun returnsImmediatelyWhenAlreadyOn() {
        val clock = FakeClock(200)
        val on = BluetoothPower.waitUntil(6_000, 200, clock::now, clock::sleep) { true }
        assertTrue(on)
        assertEquals(0, clock.sleeps, "已经开着就不该等")
    }

    @Test
    fun pollsUntilOn() {
        val clock = FakeClock(200)
        var enabled = false
        val on = BluetoothPower.waitUntil(6_000, 200, clock::now, clock::sleep) {
            // 第 3 次轮询（600ms）时才打开。
            if (clock.millis >= 600) enabled = true
            enabled
        }
        assertTrue(on)
        assertEquals(600L, clock.millis)
    }

    @Test
    fun givesUpAtTimeout() {
        val clock = FakeClock(200)
        val on = BluetoothPower.waitUntil(1_000, 200, clock::now, clock::sleep) { false }
        assertFalse(on)
        assertTrue(clock.millis >= 1_000L, "至少等满超时")
    }

    @Test
    fun noticesOnThatArrivesDuringTheLastSleep() {
        val clock = FakeClock(200)
        val on = BluetoothPower.waitUntil(400, 200, clock::now, clock::sleep) { clock.millis >= 400 }
        assertTrue(on, "到点后再看一眼，不能漏掉最后一刻切过来的")
    }
}
