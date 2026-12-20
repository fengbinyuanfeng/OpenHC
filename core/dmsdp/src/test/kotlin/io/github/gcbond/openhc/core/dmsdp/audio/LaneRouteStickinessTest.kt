package io.github.gcbond.openhc.core.dmsdp.audio

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 微信语音「一句话重复好几遍」的回归测试：同一路上用途在 2（通话）和 0（不带）之间抖动时，
 * 不能因此换声道（换声道就会重建播放器，同一份声音被两个播放器切开分别放）。
 */
class LaneRouteStickinessTest {

    @Test
    fun usageZeroKeepsTheLaneRoute() {
        // 这一路已经在通话通道上，接下来的包没带用途——还是通话，不能掉回媒体
        assertEquals(
            AudioRoute.CALL,
            LaneRouteStickiness.route(AudioRoute.CALL, AudioRoute.MEDIA, usage = 0, ageMillis = 60_000),
        )
    }

    @Test
    fun sameRouteStaysPut() {
        assertEquals(
            AudioRoute.CALL,
            LaneRouteStickiness.route(AudioRoute.CALL, AudioRoute.CALL, usage = 2, ageMillis = 60_000),
        )
    }

    @Test
    fun freshLaneIgnoresUsageFlapping() {
        // 刚建好的这一路：用途带着 2 又带着 0 来回抖，都不换
        for (age in listOf(0L, 500L, 2_999L)) {
            assertEquals(
                "age=$age",
                AudioRoute.CALL,
                LaneRouteStickiness.route(AudioRoute.CALL, AudioRoute.MEDIA, usage = 0, ageMillis = age),
            )
        }
    }

    @Test
    fun settledLaneDoesSwitchWhenUsageReallyChanges() {
        // 过了抖动窗口，用途真的变了（通话中插进导航播报）就按新声道重建
        assertEquals(
            AudioRoute.NAVIGATION,
            LaneRouteStickiness.route(AudioRoute.CALL, AudioRoute.NAVIGATION, usage = 12, ageMillis = 10_000),
        )
        assertEquals(
            AudioRoute.VOICE,
            LaneRouteStickiness.route(AudioRoute.NAVIGATION, AudioRoute.VOICE, usage = 5, ageMillis = 10_000),
        )
    }

    @Test
    fun usageZeroAlwaysWinsOverTheSettleWindow() {
        // 不管新旧，没带用途的包一律不动声道（这条最要紧：它就是重复播放的根因）
        assertEquals(
            AudioRoute.NAVIGATION,
            LaneRouteStickiness.route(AudioRoute.NAVIGATION, AudioRoute.MEDIA, usage = 0, ageMillis = 0),
        )
    }
}
