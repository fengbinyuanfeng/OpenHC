package io.github.gcbond.openhc.connection.stack

/**
 * 用户态协议栈模式下有线 USB 链路的 5 秒窗口统计（思路借鉴 DiPlay 的 NcmLinkStats）。
 *
 * 回答「画面跟不上的时候链路到底等在哪」：出向的 USB 写（bulk-OUT）花了多久、链路没收下的写有多少
 * （超时或失败都算）、两次从 USB 读到数据之间隔了多久、读超时/出错多少次、发送队列满丢掉多少块。
 * 只数次数和时长，不读内容、不改变传输行为。出向第一次成功写或第一次成功读到数据之后才开始计数
 * （在那之前链路还没通，失败另有日志），之后只有读超时、没有数据的链路照常会出行。
 *
 * 时间都是搬运线程上的实际时间：一次写从调 USB 之前量到写返回、线程重新跑起来。
 * 一次读间隔是两次拿到数据的时刻之差，中间拆包入队、以及等待下一次读的时间都算在里面。
 * 线程抢不到 CPU 和链路慢在数字上表现一样——都是「等」。
 *
 * 一个窗口到起点之后至少 5 秒时的第一个事件结束（写完 / 读到数据 / 读超时 / 读出错都算），
 * 所以卡住之后的第一行要到流量恢复（或下一次读超时）时才出来，windowMs 把整段卡顿都包进去。
 */
class LinkStats(
    private val report: (String) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private var started = false
    private var firstEventNanos = 0L
    private var windowStart = 0L

    private var outFrames = 0
    private var outBytes = 0L
    private var outDropped = 0
    private var queueDrops = 0
    private var outWriteMaxNanos = 0L
    private var outWriteTotalNanos = 0L

    private var inReads = 0
    private var inBytes = 0L
    private var inFrames = 0
    private var inTimeouts = 0
    private var inErrors = 0
    private var inGapMaxNanos = 0L
    private var lastReadNanos = 0L
    private var hasRead = false

    private var totalOutFrames = 0L
    private var totalOutBytes = 0L
    private var totalOutDropped = 0L
    private var totalQueueDrops = 0L
    private var totalOutWriteMaxNanos = 0L
    private var totalOutWriteTotalNanos = 0L
    private var totalInReads = 0L
    private var totalInBytes = 0L
    private var totalInFrames = 0L
    private var totalInTimeouts = 0L
    private var totalInErrors = 0L
    private var totalInGapMaxNanos = 0L

    /** 交给 [wrote] 当写起点的时刻，调 USB 之前量。 */
    fun now(): Long = nanoTime()

    /**
     * 一次 USB 写尝试：[blockBytes] 字节的 NTB 块，从 [startNanos] 开始，刚刚返回。
     * [delivered] 为 false 表示链路没收下（超时或失败）。
     */
    fun wrote(blockBytes: Int, startNanos: Long, delivered: Boolean) {
        val now = nanoTime()
        val line = synchronized(this) {
            if (!started) {
                if (!delivered) return@synchronized null
                begin(startNanos)
            }
            val duration = (now - startNanos).coerceAtLeast(0)
            outWriteMaxNanos = maxOf(outWriteMaxNanos, duration)
            outWriteTotalNanos += duration
            totalOutWriteMaxNanos = maxOf(totalOutWriteMaxNanos, duration)
            totalOutWriteTotalNanos += duration
            if (delivered) {
                outFrames++
                outBytes += blockBytes
                totalOutFrames++
                totalOutBytes += blockBytes
            } else {
                outDropped++
                totalOutDropped++
            }
            lineIfDue(now)
        }
        emit(line)
    }

    /** 一次从 USB 读到了 [bytes] 字节（> 0）。 */
    fun read(bytes: Int) {
        val now = nanoTime()
        val line = synchronized(this) {
            if (!started) begin(now)
            if (hasRead) {
                val gap = (now - lastReadNanos).coerceAtLeast(0)
                inGapMaxNanos = maxOf(inGapMaxNanos, gap)
                totalInGapMaxNanos = maxOf(totalInGapMaxNanos, gap)
            }
            hasRead = true
            lastReadNanos = now
            inReads++
            inBytes += bytes
            totalInReads++
            totalInBytes += bytes
            lineIfDue(now)
        }
        emit(line)
    }

    /** USB 读超时（这段时间手机没送数据）。 */
    fun readTimeout() {
        val now = nanoTime()
        val line = synchronized(this) {
            if (!started) return@synchronized null
            inTimeouts++
            totalInTimeouts++
            lineIfDue(now)
        }
        emit(line)
    }

    /** USB 读失败（设备没了、接口被抢、传输抛异常）。 */
    fun readError() {
        val now = nanoTime()
        val line = synchronized(this) {
            if (!started) return@synchronized null
            inErrors++
            totalInErrors++
            lineIfDue(now)
        }
        emit(line)
    }

    /** 从一次 USB 读到的数据里拆出一个以太网帧。 */
    fun frameRead() {
        synchronized(this) {
            if (!started) return
            inFrames++
            totalInFrames++
        }
    }

    /** 发送队列满，丢掉了一个还没写进 USB 的块。 */
    fun queueDropped() {
        synchronized(this) {
            queueDrops++
            totalQueueDrops++
        }
    }

    /** 这次链路从开始计数到现在的合计；链路还没通（还没开始计数）时返回 null。 */
    fun totalsLine(): String? {
        val now = nanoTime()
        return synchronized(this) {
            if (!started) return@synchronized null
            val elapsed = (now - firstEventNanos).coerceAtLeast(0)
            "$TOTALS_PREFIX totalMs=${elapsed / NANOS_PER_MILLI} outFrames=$totalOutFrames outBytes=$totalOutBytes " +
                "outDropped=$totalOutDropped outWriteMaxMs=${totalOutWriteMaxNanos / NANOS_PER_MILLI} " +
                "outWriteTotalMs=${totalOutWriteTotalNanos / NANOS_PER_MILLI} queueDropped=$totalQueueDrops " +
                "inReads=$totalInReads inBytes=$totalInBytes inFrames=$totalInFrames inTimeouts=$totalInTimeouts " +
                "inErrors=$totalInErrors inGapMaxMs=${totalInGapMaxNanos / NANOS_PER_MILLI}"
        }
    }

    private fun begin(atNanos: Long) {
        started = true
        firstEventNanos = atNanos
        windowStart = atNanos
    }

    /** 调用方已持有 this：窗口到点就拼一行并清零，返回 null 表示还没到点。 */
    private fun lineIfDue(now: Long): String? {
        val elapsed = now - windowStart
        if (elapsed < WINDOW_NANOS) return null
        val line = "$WINDOW_PREFIX windowMs=${elapsed / NANOS_PER_MILLI} outFrames=$outFrames outBytes=$outBytes " +
            "outDropped=$outDropped outWriteMaxMs=${outWriteMaxNanos / NANOS_PER_MILLI} " +
            "outWriteTotalMs=${outWriteTotalNanos / NANOS_PER_MILLI} queueDropped=$queueDrops " +
            "inReads=$inReads inBytes=$inBytes inFrames=$inFrames inTimeouts=$inTimeouts inErrors=$inErrors " +
            "inGapMaxMs=${inGapMaxNanos / NANOS_PER_MILLI}"
        windowStart = now
        outFrames = 0
        outBytes = 0L
        outDropped = 0
        queueDrops = 0
        outWriteMaxNanos = 0L
        outWriteTotalNanos = 0L
        inReads = 0
        inBytes = 0L
        inFrames = 0
        inTimeouts = 0
        inErrors = 0
        inGapMaxNanos = 0L
        return line
    }

    /** 在锁外回报：诊断回调不得拖住另一个搬运线程，也不得改变传输行为。 */
    private fun emit(line: String?) {
        if (line != null) runCatching { report(line) }
    }

    companion object {
        private const val WINDOW_NANOS = 5_000_000_000L
        private const val NANOS_PER_MILLI = 1_000_000L
        private const val WINDOW_PREFIX = "链路统计"
        private const val TOTALS_PREFIX = "链路统计合计"

        /**
         * 搬运线程启动时记一行（[pump]：`in` 收、`out` 发、`proto` 协议）：申请音频优先级后
         * 实际读回来的 nice（-16 是音频优先级，0 是默认，`unknown` 是没读出来），被系统拒绝时带上异常类名。
         */
        fun priorityLine(pump: String, nice: Int?, refused: String? = null): String =
            "线程优先级 pump=$pump nice=${nice ?: "unknown"}" + (refused?.let { " refused=$it" } ?: "")
    }
}
