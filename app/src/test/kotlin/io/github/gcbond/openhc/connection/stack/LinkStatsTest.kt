package io.github.gcbond.openhc.connection.stack

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 有线 USB 链路 5 秒窗口统计（借鉴 DiPlay 的 NcmLinkStats）：纯时钟驱动，不碰 USB。 */
class LinkStatsTest {

    private class Clock(var nanos: Long = 0L) {
        fun advance(millis: Long) {
            nanos += millis * 1_000_000L
        }

        fun now(): Long = nanos
    }

    private val clock = Clock()
    private val reported = ArrayList<String>()
    private val stats = LinkStats({ reported.add(it) }, clock::now)

    @Test
    fun `链路还没通时什么都不记、不出行`() {
        stats.readTimeout()
        stats.readError()
        stats.queueDropped()
        clock.advance(10_000)
        stats.readTimeout()

        assertTrue(reported.isEmpty(), "还没通链路不该出行")
        assertNull(stats.totalsLine(), "还没开始计数就没有合计行")
    }

    @Test
    fun `第一次成功写之后的第一个事件满 5 秒时出一行并清零`() {
        val firstWriteStart = stats.now()
        clock.advance(2)
        stats.wrote(100, firstWriteStart, delivered = true) // t = 2ms，写耗时 2ms
        assertTrue(reported.isEmpty(), "窗口没满 5 秒不出行")

        clock.advance(998) // t = 1000ms
        stats.read(64)
        stats.frameRead()
        assertTrue(reported.isEmpty())

        clock.advance(3_000) // t = 4000ms
        val secondWriteStart = stats.now()
        clock.advance(4) // t = 4004ms，写耗时 4ms
        stats.wrote(200, secondWriteStart, delivered = true)
        assertTrue(reported.isEmpty(), "还没满 5 秒")

        clock.advance(1_000) // t = 5004ms；距上次拿到数据 4004ms
        stats.read(16)
        assertEquals(
            "链路统计 windowMs=5004 outFrames=2 outBytes=300 outDropped=0 outWriteMaxMs=4 " +
                "outWriteTotalMs=6 queueDropped=0 inReads=2 inBytes=80 inFrames=1 inTimeouts=0 inErrors=0 " +
                "inGapMaxMs=4004",
            reported.single(),
        )

        // 窗口清零：下一行只算新窗口里的事。
        clock.advance(5_000) // t = 10004ms
        stats.readTimeout()
        assertEquals(2, reported.size)
        assertEquals(
            "链路统计 windowMs=5000 outFrames=0 outBytes=0 outDropped=0 outWriteMaxMs=0 outWriteTotalMs=0 " +
                "queueDropped=0 inReads=0 inBytes=0 inFrames=0 inTimeouts=1 inErrors=0 inGapMaxMs=0",
            reported[1],
        )
    }

    @Test
    fun `第一次成功之前失败的写不开始计数，也不进合计`() {
        val failedStart = stats.now()
        clock.advance(1_000)
        stats.wrote(100, failedStart, delivered = false)
        assertTrue(reported.isEmpty())
        assertNull(stats.totalsLine())

        val okStart = stats.now()
        clock.advance(10)
        stats.wrote(120, okStart, delivered = true)
        val totals = stats.totalsLine()!!
        assertTrue(totals.contains("outFrames=1 outBytes=120 outDropped=0"), totals)
        assertTrue(totals.contains("outWriteMaxMs=10"), totals)
    }

    @Test
    fun `链路没收下的写算 outDropped 并计入写耗时`() {
        stats.wrote(100, stats.now(), delivered = true) // t = 0，开始计数

        val failedStart = stats.now() // t = 0
        clock.advance(1_000) // 写超时等满 1 秒
        stats.wrote(100, failedStart, delivered = false)

        val okStart = stats.now() // t = 1000ms
        clock.advance(20)
        stats.wrote(100, okStart, delivered = true) // 写耗时 20ms

        clock.advance(4_000) // t = 5020ms
        stats.readTimeout() // 让窗口到点
        assertEquals(
            "链路统计 windowMs=5020 outFrames=2 outBytes=200 outDropped=1 outWriteMaxMs=1000 " +
                "outWriteTotalMs=1020 queueDropped=0 inReads=0 inBytes=0 inFrames=0 inTimeouts=1 inErrors=0 " +
                "inGapMaxMs=0",
            reported.single(),
        )
    }

    @Test
    fun `读间隔取相邻两次拿到数据的最大间隔，读超时和读出错单独计数`() {
        stats.wrote(100, stats.now(), delivered = true) // t = 0

        clock.advance(500)
        stats.read(100) // 第一次拿到数据，不产生间隔
        clock.advance(700)
        stats.read(100) // 间隔 700ms
        clock.advance(500) // t = 1700
        stats.readTimeout()
        clock.advance(500) // t = 2200
        stats.readError()
        clock.advance(2_000) // t = 4200
        stats.read(50) // 距上次拿到数据 3000ms（中间有超时、出错）

        clock.advance(800) // t = 5000
        stats.readTimeout() // 窗口到点
        val line = reported.single()
        assertTrue(line.contains("windowMs=5000"), line)
        assertTrue(line.contains("inReads=3 inBytes=250 inFrames=0 inTimeouts=2 inErrors=1 inGapMaxMs=3000"), line)
    }

    @Test
    fun `卡住时只有读超时也能每 5 秒出一行`() {
        stats.wrote(100, stats.now(), delivered = true) // t = 0
        repeat(10) {
            clock.advance(500)
            stats.readTimeout()
        }
        val line = reported.single()
        assertTrue(line.startsWith("链路统计 windowMs=5000 outFrames=1 outBytes=100 "), line)
        assertTrue(line.contains("inReads=0 inBytes=0 inFrames=0 inTimeouts=10 inErrors=0 inGapMaxMs=0"), line)
    }

    @Test
    fun `第一次成功读到数据也会开始计数`() {
        clock.advance(100)
        stats.read(32) // 链路先只收不发，也算通了
        clock.advance(5_000)
        stats.read(32)
        val line = reported.single()
        assertTrue(line.contains("windowMs=5000"), line)
        assertTrue(line.contains("inReads=2 inBytes=64"), line)
        assertTrue(line.contains("inGapMaxMs=5000"), line)
    }

    @Test
    fun `拆出的帧数和发送队列丢的块都进窗口`() {
        stats.wrote(100, stats.now(), delivered = true) // t = 0
        stats.frameRead()
        stats.frameRead()
        stats.frameRead()
        stats.queueDropped()
        stats.queueDropped()
        clock.advance(5_000)
        stats.readTimeout()
        val line = reported.single()
        assertTrue(line.contains("outFrames=1 outBytes=100 outDropped=0 outWriteMaxMs=0 outWriteTotalMs=0 queueDropped=2"), line)
        assertTrue(line.contains("inFrames=3"), line)
    }

    @Test
    fun `合计行是整段累计，不受窗口清零影响`() {
        val w0 = stats.now()
        clock.advance(5)
        stats.wrote(100, w0, delivered = true) // 写耗时 5ms
        clock.advance(5_000) // t = 5005ms
        val failed = stats.now()
        clock.advance(1_000) // t = 6005ms，写超时
        stats.wrote(50, failed, delivered = false)
        assertEquals(1, reported.size, "窗口在 6005ms 那条失败写上到点")

        clock.advance(1_000) // t = 7005ms
        stats.readTimeout() // 新窗口里的读超时，还没到 5 秒
        clock.advance(3_000) // t = 10005ms
        assertEquals(
            "链路统计合计 totalMs=10005 outFrames=1 outBytes=100 outDropped=1 outWriteMaxMs=1000 " +
                "outWriteTotalMs=1005 queueDropped=0 inReads=0 inBytes=0 inFrames=0 inTimeouts=1 inErrors=0 " +
                "inGapMaxMs=0",
            stats.totalsLine(),
        )
    }

    @Test
    fun `回报回调抛异常不影响计数，后面的行照常回报`() {
        var attempts = 0
        val lines = ArrayList<String>()
        val failing = LinkStats({
            attempts++
            if (attempts == 1) throw IllegalStateException("日志写不进去")
            lines.add(it)
        }, clock::now)

        failing.wrote(100, failing.now(), delivered = true)
        clock.advance(5_000)
        failing.readTimeout() // 第一行：回调抛异常，被吞掉
        assertEquals(1, attempts)
        assertTrue(lines.isEmpty())

        clock.advance(5_000)
        failing.readTimeout() // 第二行照常
        assertEquals(2, attempts)
        assertEquals(1, lines.size)
        assertTrue(lines.single().contains("windowMs=5000"))
    }

    @Test
    fun `线程优先级行的写法`() {
        assertEquals("线程优先级 pump=in nice=-16", LinkStats.priorityLine("in", -16))
        assertEquals("线程优先级 pump=proto nice=0", LinkStats.priorityLine("proto", 0, null))
        assertEquals(
            "线程优先级 pump=out nice=unknown refused=SecurityException",
            LinkStats.priorityLine("out", null, "SecurityException"),
        )
    }
}
