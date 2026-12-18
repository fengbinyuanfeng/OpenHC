package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 声音停送监测：自动重发的节奏、何时提示、暂停与恢复的判定。 */
class AudioStallWatchTest {

    @Test
    fun neverActsBeforeAnyPacketArrives() {
        val watch = AudioStallWatch()
        watch.onPhoneRequest()
        assertFalse(watch.shouldRetry(10 * 60_000), "从没收到过声音，不是停送（可能手机根本没开声音）")
        assertFalse(watch.shouldWarn(10 * 60_000))
    }

    @Test
    fun packetsKeepItQuiet() {
        val watch = AudioStallWatch()
        var now = 0L
        repeat(100) {
            now += 1_000
            watch.onPhoneRequest()
            watch.onPacket(now)
            assertFalse(watch.shouldRetry(now), "一直在收声音包，不该重发")
            assertFalse(watch.shouldWarn(now))
        }
    }

    @Test
    fun phonePausedWithAbandonedFocusIsNotAStall() {
        val watch = AudioStallWatch()
        watch.onPhoneRequest()
        watch.onPacket(10_000)
        // 用户暂停：手机放弃焦点，也没有声音包。
        watch.onPhoneAbandon()
        assertFalse(watch.shouldRetry(35_000), "手机放弃焦点，多半是主动暂停，不该重发")
        assertFalse(watch.shouldWarn(35_000), "也不该提示")
    }

    @Test
    fun retriesEscalateThenWarnOnce() {
        val watch = AudioStallWatch()
        watch.onPhoneRequest()
        watch.onPacket(0)
        assertFalse(watch.shouldRetry(19_000), "还没到停送门槛")
        assertTrue(watch.shouldRetry(20_000), "满 20 秒：第 1 次自动重发")
        assertFalse(watch.shouldWarn(20_000), "第一次重发后先不打扰用户")
        assertTrue(watch.shouldRetry(40_000), "满 40 秒：第 2 次自动重发")
        assertTrue(watch.shouldWarn(40_000), "重发过还没恢复，该提示了")
        assertTrue(watch.shouldRetry(60_000), "满 60 秒：第 3 次自动重发")
        assertFalse(watch.shouldRetry(80_000), "重发次数用完，不再重发")
        assertFalse(watch.shouldWarn(80_000), "同一次沉默只提示一次")
    }

    @Test
    fun focusHeldLongAfterRequestStillRetries() {
        val watch = AudioStallWatch()
        watch.onPhoneRequest()
        watch.onPacket(2_000)
        // 实车第一次停送发生在音乐开播 3 分多钟后：拿焦点很久了，只要没放弃、包停了，仍然要自救。
        assertTrue(watch.shouldRetry(2_000 + 200_000), "焦点一直拿着，沉默够久就该重发")
    }

    @Test
    fun packetArrivalResetsTheEscalation() {
        val watch = AudioStallWatch()
        watch.onPhoneRequest()
        watch.onPacket(0)
        assertTrue(watch.shouldRetry(20_000))
        assertTrue(watch.shouldRetry(40_000))
        assertTrue(watch.shouldWarn(40_000))
        // 自动重发起效，声音回来了：计数和提示全部复位。
        watch.onPacket(45_000)
        assertFalse(watch.shouldRetry(50_000), "恢复后不再重发")
        assertFalse(watch.shouldWarn(50_000))
        // 之后再次停送，重新按节奏来。
        assertTrue(watch.shouldRetry(65_000), "再次停送满 20 秒，重新第 1 次重发")
        assertFalse(watch.shouldWarn(65_000), "提示也重新给一次机会")
    }

    @Test
    fun abandonStopsAllActions() {
        val watch = AudioStallWatch()
        watch.onPhoneRequest()
        watch.onPacket(0)
        assertTrue(watch.shouldRetry(20_000))
        watch.onPhoneAbandon()
        assertFalse(watch.shouldRetry(60_000), "放弃焦点之后不再重发")
        assertFalse(watch.shouldWarn(60_000), "也不再提示")
    }

    @Test
    fun packetsAfterAnAbandonRearmTheWatch() {
        val watch = AudioStallWatch()
        watch.onPhoneRequest()
        watch.onPacket(0)
        // 导航播报结束的放弃消息之后音乐还在继续（包没断）：不算真暂停。
        watch.onPhoneAbandon()
        watch.onPacket(1_000)
        assertTrue(watch.shouldRetry(21_000), "包证明手机在出声，停 20 秒就该重发")
    }
}
