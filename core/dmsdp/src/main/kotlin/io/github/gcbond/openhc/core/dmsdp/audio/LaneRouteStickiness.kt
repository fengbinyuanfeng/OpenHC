package io.github.gcbond.openhc.core.dmsdp.audio

/**
 * 决定「这一包还该不该用这一路原来的播放器」，还是得按新声道重建。
 *
 * 为什么要粘住：微信语音这类 VoIP 在通话中会在一句话中间来回切「用途 2（通话）」和「用途 0（没带）」，
 * 按用途算出来的声道就跟着在通话通道和媒体通道之间跳。播放器按（路号, 声道）分开，跳一次就多建一个播放器，
 * 同一份声音被切成两半分别送进两个播放器，两边又各自攒缓冲、反复放空重来，听感是**一句话重复播放好几遍**
 * （实机踩到，见 CHANGELOG）。手机端同一时刻只放一遍，所以问题只出在车机这边。
 *
 * 规则：
 * - 这一包没带用途（[usage] 为 0）：沿用这一路原来的声道，不动播放器。手机只是这一包没写用途，声音还是同一条。
 * - 带了用途、算出来和原来一样：照旧。
 * - 带了用途、算出来不一样，但这一路刚建好（在 [settleMillis] 之内）：先不动，避开开场的抖动。
 * - 其余情况：真的换了声道（例如通话中途插进导航播报、第 0 路从导航换成语音助手），按新声道重建播放器。
 */
object LaneRouteStickiness {
    /** 播放器刚建好、还在这个窗口内时，不跟着用途换声道。 */
    const val SETTLE_MILLIS = 3_000L

    /**
     * 这一包该放到哪个声道。
     *
     * @param currentRoute 这一路当前播放器用的声道
     * @param packetRoute 按这一包的用途算出来的声道
     * @param usage 这一包带的用途号，0 表示没带
     * @param ageMillis 这一路播放器建出来多久了
     */
    fun route(currentRoute: AudioRoute, packetRoute: AudioRoute, usage: Int, ageMillis: Long): AudioRoute = when {
        usage == 0 -> currentRoute
        packetRoute == currentRoute -> currentRoute
        ageMillis < SETTLE_MILLIS -> currentRoute
        else -> packetRoute
    }
}
