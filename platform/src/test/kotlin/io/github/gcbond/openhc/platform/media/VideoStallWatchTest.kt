package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 视频停流监测：没收到过帧不算停送、停送满间隔才记、次数有上限、新帧来了重新算。 */
class VideoStallWatchTest {

    @Test
    fun silentBeforeAnyFrameArrives() {
        val watch = VideoStallWatch()
        assertFalse(watch.shouldLog(10 * 60_000), "还没收到过帧，不该说手机停送")
        assertEquals(-1L, watch.inputSilenceMillis(10 * 60_000))
    }

    @Test
    fun framesKeepItQuiet() {
        val watch = VideoStallWatch()
        var now = 0L
        repeat(100) {
            now += 1_000
            watch.onInput(now)
            assertFalse(watch.shouldLog(now), "一直在收帧，不该记停送")
        }
    }

    @Test
    fun logsOncePerIntervalUpToTheLimit() {
        val watch = VideoStallWatch()
        watch.onInput(0)
        assertFalse(watch.shouldLog(14_999), "还没到门槛")
        assertTrue(watch.shouldLog(15_000), "满 15 秒：第 1 行")
        assertFalse(watch.shouldLog(20_000), "同一个间隔里不重复记")
        assertTrue(watch.shouldLog(30_000), "满 30 秒：第 2 行")
        assertTrue(watch.shouldLog(45_000), "满 45 秒：第 3 行")
        assertFalse(watch.shouldLog(60_000), "行数用完，不再记")
        assertEquals(60_000L, watch.inputSilenceMillis(60_000))
    }

    @Test
    fun aNewFrameRestartsTheCount() {
        val watch = VideoStallWatch()
        watch.onInput(0)
        assertTrue(watch.shouldLog(15_000))
        assertTrue(watch.shouldLog(30_000))
        watch.onInput(35_000)
        assertFalse(watch.shouldLog(40_000), "新帧到了，重新算")
        assertTrue(watch.shouldLog(50_000), "再次停送满 15 秒，重新记第 1 行")
    }

    @Test
    fun customIntervalIsHonoured() {
        val watch = VideoStallWatch(stallMillis = 5_000)
        watch.onInput(0)
        assertFalse(watch.shouldLog(4_999))
        assertTrue(watch.shouldLog(5_000))
    }
}
