package io.github.gcbond.openhc.platform.media

/**
 * 手机端声音停送的监测与自救节奏（纯逻辑，时间由调用方传入）。
 *
 * 实车日志（2026-12-09 18 点，有线、4.2.2 车机）两次出现：连着放着音乐，几分钟后声音突然全没了
 * （音乐、导航、来电铃声都不响），画面、触摸、连接一直正常。车机从没让手机暂停过（没有发过 LOST/DUCK），
 * 手机也**没有卡死**——停送后它还在照常发焦点消息（音乐要长期焦点、导航播报要短暂焦点）、照常报来电状态，
 * 只是音频数据一包都不再来。手机把音频输出切去了别处，或它的推流通道僵住了。
 *
 * 应对分两级（见 [shouldRetry]、[shouldWarn]）：
 * 1. 沉默满 [SILENCE_MILLIS] 起，每隔一个沉默间隔自动重发一次音频 SETUP，把手机推流通道重新拉起来，
 *    最多 [MAX_RETRIES] 次——能自己恢复就不打扰用户。
 * 2. 重发过还没恢复（沉默满两个间隔）才提示用户去手机上处理，每次沉默只提示一次。
 *
 * 判定依据：手机要着媒体（或导航）焦点（[onPhoneRequest]，或仍有声音包在来）却长时间没有新包。
 * 用户自己暂停时手机会放弃焦点（[onPhoneAbandon]），不会误报。
 */
class AudioStallWatch(private val silenceMillis: Long = SILENCE_MILLIS) {
    private var lastPacketAt = NEVER
    private var focusHeld = false
    private var retries = 0
    private var warned = false

    /** 收到一包可播放的声音：手机确实在出声（哪怕刚放弃过焦点，比如导航播报的放弃消息之后音乐还在继续）。 */
    @Synchronized
    fun onPacket(now: Long) {
        lastPacketAt = now
        focusHeld = true
        retries = 0
        warned = false
    }

    /** 手机要媒体或导航焦点（它认为自己要出声了）。 */
    @Synchronized
    fun onPhoneRequest() {
        focusHeld = true
    }

    /** 手机放弃媒体或导航焦点（自己暂停了，或放了全部焦点）：之后没声音不算停送。 */
    @Synchronized
    fun onPhoneAbandon() {
        focusHeld = false
    }

    /** 该不该自动重发一次音频 SETUP：沉默满 1、2、3 个间隔各一次，最多 [MAX_RETRIES] 次。 */
    @Synchronized
    fun shouldRetry(now: Long): Boolean {
        if (!stalled(now) || retries >= MAX_RETRIES) return false
        if (now - lastPacketAt < silenceMillis * (retries + 1)) return false
        retries++
        return true
    }

    /** 该不该提示用户：自动重发试过（沉默满两个间隔）还没恢复时提示，每次沉默只提示一次。 */
    @Synchronized
    fun shouldWarn(now: Long): Boolean {
        if (!stalled(now) || warned) return false
        if (now - lastPacketAt < silenceMillis * WARN_AFTER_INTERVALS) return false
        warned = true
        return true
    }

    private fun stalled(now: Long): Boolean =
        lastPacketAt != NEVER && focusHeld && now - lastPacketAt >= silenceMillis

    companion object {
        const val NEVER = Long.MIN_VALUE / 2

        /** 这么久没收到声音包才算「手机停送了」，也是每次自动重发之间的间隔。 */
        const val SILENCE_MILLIS = 20_000L

        /** 一次沉默里最多自动重发 SETUP 的次数。 */
        const val MAX_RETRIES = 3

        /** 沉默满这么多个间隔（重发已试过）才提示用户。 */
        const val WARN_AFTER_INTERVALS = 2L
    }
}
