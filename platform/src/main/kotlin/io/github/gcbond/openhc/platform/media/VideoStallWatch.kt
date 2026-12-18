package io.github.gcbond.openhc.platform.media

/**
 * 视频停流的监测（纯逻辑，时间由调用方传入）。
 *
 * 只管解码器自己看不出来的那一种：连接还在、手机却长时间不再送新帧，画面停在最后一帧。
 * 解码器内部的卡死判断（[VideoDecoder.Options.stallTimeoutMs]）只在「有帧送进去却不出帧」时生效，
 * 手机根本不发帧时它什么都不做——所以需要这一层。
 *
 * 为什么只记日志、不自救：
 * - 协议里没有「请马上发关键帧」的消息（见 DisplayPlan.keyFrameInterval），车机没法让手机重新出帧；
 * - 这时重启解码器只会更糟：解码器要等下一个关键帧才能重建，手机不发帧就一直黑屏，比停在最后一帧还难看；
 * - 解码器自己卡死（收了帧不出帧）已经有 3 秒自愈并重建解码器，不需要这里再插一脚。
 *
 * 画面本来就不动时手机也不发帧，所以这不是故障、也不提示用户，只在日志里留下
 * 「从第几秒起手机没再送帧」，让排查时能分清是手机停送、还是车机解不出来。
 */
class VideoStallWatch(private val stallMillis: Long = STALL_MILLIS) {

    private var lastInputAt = NEVER
    private var logs = 0

    /** 手机送来一帧。 */
    @Synchronized
    fun onInput(now: Long) {
        lastInputAt = now
        logs = 0
    }

    /** 距上一帧进来过去了多久（毫秒）；还没收到过帧为 -1。 */
    @Synchronized
    fun inputSilenceMillis(now: Long): Long = if (lastInputAt == NEVER) -1L else now - lastInputAt

    /**
     * 该不该记一行「手机停送了」：停送满 [stallMillis] 记一行，之后每满一个间隔再记一行，
     * 一次停送最多 [MAX_LOGS] 行；新帧一到就重新算。
     */
    @Synchronized
    fun shouldLog(now: Long): Boolean {
        if (lastInputAt == NEVER || logs >= MAX_LOGS) return false
        if (now - lastInputAt < stallMillis * (logs + 1)) return false
        logs++
        return true
    }

    companion object {
        const val NEVER = Long.MIN_VALUE / 2

        /** 这么久没有新帧才算「手机停送了」。 */
        const val STALL_MILLIS = 15_000L

        /** 一次停送最多记几行。 */
        const val MAX_LOGS = 3
    }
}
