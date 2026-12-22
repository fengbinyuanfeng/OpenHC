package io.github.gcbond.openhc.audio

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import io.github.gcbond.openhc.OpenHcApp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.UiVisibility
import io.github.gcbond.openhc.core.dmsdp.audio.AudioBus
import io.github.gcbond.openhc.core.dmsdp.audio.AudioCodec
import io.github.gcbond.openhc.core.dmsdp.audio.AudioEndReason
import io.github.gcbond.openhc.core.dmsdp.audio.AudioEvent
import io.github.gcbond.openhc.core.dmsdp.audio.AudioPacket
import io.github.gcbond.openhc.core.dmsdp.audio.AudioRoute
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamInfo
import io.github.gcbond.openhc.core.dmsdp.audio.AudioStreamListener
import io.github.gcbond.openhc.core.dmsdp.audio.CarAudioFocus
import io.github.gcbond.openhc.core.dmsdp.audio.ControlAudioSupersede
import io.github.gcbond.openhc.core.dmsdp.audio.LaneRouteStickiness
import io.github.gcbond.openhc.core.dmsdp.audio.PcmByteOrder
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneAudioFocus
import io.github.gcbond.openhc.core.dmsdp.audio.PhoneCallPhase
import io.github.gcbond.openhc.platform.media.AudioFocusController
import io.github.gcbond.openhc.platform.media.AudioFocusPolicy
import io.github.gcbond.openhc.platform.media.AudioPlayer
import io.github.gcbond.openhc.platform.media.AudioStallWatch
import io.github.gcbond.openhc.platform.media.AudioTuning
import io.github.gcbond.openhc.platform.media.AudioUsage
import io.github.gcbond.openhc.platform.media.CallVolumeGate
import io.github.gcbond.openhc.settings.AudioPreferences
import io.github.gcbond.openhc.settings.DiagnosticLog
import java.io.Closeable
import java.util.EnumMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 一次连接的声音出口：接会话的音频回调（都在协议线程上），按数据会话里的每一路（SSRC）和它该放的通道各建一个
 * [AudioPlayer]：媒体、导航、提示与语音、通话各用各的音轨用途，导航放完不影响音乐。调试构建顺带把原始字节和识别结果
 * 写进抓包文件（[AudioCapture]）。日志标签 `OpenHC-Audio`。
 *
 * - 播放器在这一路第一包音频到来时才建（采样参数取自那次数据会话，编码按载荷判断的实际编码），数据会话结束或数据连接断开就关。
 *   识别时判为「不像声音」的载荷不放，免得放出噪声。缓冲参数在连接开始时读一次设置。
 * - 音频焦点（[AudioFocusController]）：手机的焦点消息、各路开始和停止出声、手机的通话状态（来电 / 通话中 / 挂断）和
 *   语音助手状态交给它，它决定申请和放弃；车机别的应用抢走焦点时它让我们压低或静音，并经 [tellPhone] 告诉手机暂停或恢复；
 *   来电和通话中媒体在本地静音，挂断后恢复。
 * - 声明 PCM 时的判定（[AudioEvent.CodecVerdict]）按手机记进设置（[AudioPreferences.recordPcmVerdict]），
 *   「不出声」的手机下次连接改声明 AAC。
 * - 每一路每 [STATS_EVERY] 包记一行统计，带我们这边的延迟拆分。
 */
internal class AudioOutput(
    context: Context,
    private val attemptId: Int,
    /** 无线连接：音乐和导航多垫 [WIRELESS_CUSHION_MILLIS]（[AudioTuning.withCushion]），电话、提示与语音、铃声不垫。 */
    private val wireless: Boolean = false,
    /** 我们是不是在替手机拿着媒体焦点，变化时在焦点线程上回调（媒体按钮会话跟着它建和关）。 */
    private val mediaFocusChanged: (Boolean) -> Unit = {},
    /** 把车机的焦点变化告诉手机（实现方投到协议线程上发）。 */
    private val tellPhone: (CarAudioFocus) -> Unit,
    /** 声音停送后的自救：重发一次音频 SETUP 让手机重新推流（实现方投到协议线程上发）。 */
    private val retryAudio: () -> Unit = {},
) : AudioStreamListener, Closeable {
    private val app: Context = context.applicationContext ?: context
    private val lock = Any()
    private val prefs = AudioPreferences(app)
    private val tuning: AudioTuning = prefs.playbackTuning()

    /** 安卓 5 以前的有线连接给媒体、导航多垫的毫秒数；0 表示不垫（见 [LEGACY_WIRED_CUSHION_MILLIS]）。 */
    private val legacyWiredCushionMillis: Int =
        if (!wireless && Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) LEGACY_WIRED_CUSHION_MILLIS else 0

    /** 抓包到第一次有音频回调时才建（没声明扬声器、手机没要声音的连接不用开线程和文件）。 */
    private var capture: AudioCapture? = null

    /** 一路一个播放器：键是（数据会话、路号）；这一路放到哪个声道记在 [Stream.route]。 */
    private val streams = LinkedHashMap<StreamKey, Stream>()
    private val unsupportedSessions = HashSet<String>()

    /** 焦点决定的各用途音量（新建的播放器也照这个设）。 */
    private val volumes = EnumMap<AudioUsage, Float>(AudioUsage::class.java)

    /** 最近一次收到控制连接上的声音的时间（elapsedRealtime）；在 [lock] 里读写。 */
    private var lastControlAudioAt = Long.MIN_VALUE / 2

    /** 最近一次收到数据连接上声音的时间（elapsedRealtime），从没收到过是 [ControlAudioSupersede.NEVER]；在 [lock] 里读写。 */
    private var lastDataAudioAt = ControlAudioSupersede.NEVER

    /** 因为控制连接那一路是重复的、被丢掉的包数（统计行里显示）。 */
    private var supersededPackets = 0L
    private var focus: AudioFocusController? = null
    private var closed = false
    private var muted = 0L

    /** 手机停送声音的监测（2026-12 实车：连接正常、画面流畅，手机的声音通道会突然整场停掉）。 */
    private val stallWatch = AudioStallWatch()

    /** 停送监测的定时器；收到第一个声音包时才建，[close] 时停。 */
    private var stallTicker: ScheduledExecutorService? = null

    /** 停送检查已经跑了几轮（只在这个定时器线程上读写）。 */
    private var stallTicks = 0L

    /** 视频是不是在播（决定音乐用厚缓冲还是薄缓冲）。
     *
     * 视频链路只要十几毫秒，音频厚缓冲却要一秒多，差一秒就是音画不同步（实测安卓 9 车机播视频时很明显）。
     * 播视频时音乐改用薄缓冲，纯听音乐时用厚缓冲保证不断音。
     */
    @Volatile
    private var videoActive = false

    /** 应用界面回到前台时让焦点控制重新申请（别的应用抢走焦点后，用户切回投屏音乐要能自己接上）。 */
    private val uiVisibility: UiVisibility? = (app as? OpenHcApp)?.uiVisibility
    private val visibilityListener = UiVisibility.Listener { visible -> if (visible) onUiVisible() }

    init {
        uiVisibility?.addListener(visibilityListener)
    }

    /**
     * 一个播放器对应的一路声音。[lane] 是这一路的编号（[AudioPacket.lane]，见 [AudioBus.lane]）：手机往一路声音里混进
     * 提示音之类时，SSRC 高 16 位的用途会变（例如 1 → 4097、1 → 0），SSRC 的附加标志位也会来回换，这些都还是同一路，
     * 要接着用原来的播放器，不然会同时有两个播放器交替放空。载荷带包尾路号时只按包尾分路。
     *
     * 声道（[Stream.route]）不参与查找：微信语音这类 VoIP 的用途位会在一句话中间在 2（通话）和 0（不带）之间来回抖，
     * 拿声道当键会建出两个播放器、把同一份声音切成两半，听感是一句话重复好几遍（实测踩到）。真的换了声道
     * （例如第 0 路从导航换成语音助手）由 [streamFor] 按 [LaneRouteStickiness] 重建。
     */
    private data class StreamKey(val dataSessionId: String, val lane: Long)

    /** 一路声音。[sounding] 跟着播放器的「开始出声 / 放空」走，焦点按它算这个用途还在不在响。 */
    private inner class Stream(val key: StreamKey, val usage: AudioUsage, val route: AudioRoute) : AudioPlayer.Listener {
        /** 建出来的时刻（[SystemClock.elapsedRealtime]），用途抖动窗口从这里算。 */
        val bornAt = SystemClock.elapsedRealtime()
        lateinit var player: AudioPlayer
        var packets = 0L
        private var sounding = false
        private var finished = false

        override fun onAudioPlayerEvent(event: AudioPlayer.Event) {
            DiagnosticLog.log(TAG, "[$attemptId] ${label()}播放器：$event")
            when (event) {
                is AudioPlayer.Event.Started, is AudioPlayer.Event.Resumed -> sound(true)
                is AudioPlayer.Event.Starved -> sound(false)
                is AudioPlayer.Event.Failed -> if (event.fatal) sound(false)
                else -> Unit
            }
        }

        /**
         * 播放器线程和关闭它的线程都会调：在这一路的锁里翻状态并交给焦点控制（它只是投递，不阻塞），保证同一路的
         * 开始、停止按顺序到。锁的先后固定是「这一路 → [lock]」，持有 [lock] 时不碰这一路的锁。关掉之后不再算出声。
         */
        @Synchronized
        fun sound(on: Boolean) {
            if (on == sounding || (on && finished)) return
            sounding = on
            // 通话那一路在响时，车机音量键要改成调通话音量（见 [CallVolumeGate]）。跟焦点无关，先报。
            if (usage == AudioUsage.CALL) CallVolumeGate.setCallTrack(this@AudioOutput, on)
            val controller = focusController() ?: return
            if (on) controller.soundStarted(usage) else controller.soundStopped(usage)
        }

        /** 关掉这一路。不要在持有 [lock] 时调用。 */
        fun finish() {
            synchronized(this) { finished = true }
            sound(false)
            player.close()
        }

        fun label(): String = "${route.label}（${AudioBus.laneLabel(key.lane)}）"
    }

    override fun onAudioEvent(event: AudioEvent) {
        DiagnosticLog.log(TAG, "[$attemptId] $event")
        capture()?.onEvent(event)
        when (event) {
            is AudioEvent.PhoneFocus -> onPhoneFocus(event.message)
            is AudioEvent.PhoneCallState -> {
                val phase = when (event.phase) {
                    PhoneCallPhase.IDLE -> AudioFocusPolicy.CallPhase.IDLE
                    PhoneCallPhase.RINGING -> AudioFocusPolicy.CallPhase.RINGING
                    PhoneCallPhase.ACTIVE -> AudioFocusPolicy.CallPhase.ACTIVE
                    null -> null
                }
                if (phase != null) {
                    // 手机报来电 / 通话中：车机音量键改成调通话音量（见 [CallVolumeGate]）。
                    CallVolumeGate.setCallPhase(this, phase != AudioFocusPolicy.CallPhase.IDLE)
                    focusController()?.callStateChanged(phase)
                }
            }
            is AudioEvent.PhoneVoiceState -> focusController()?.assistantStateChanged(event.active)
            is AudioEvent.StreamRouted ->
                if (event.unknownUsage) DiagnosticLog.log(TAG, "[$attemptId] SSRC ${event.ssrc} 带的用途 ${event.usage} 不认识，按媒体放")
            is AudioEvent.CodecVerdict -> onVerdict(event)
            is AudioEvent.TransportFallback -> event.phone?.let { phone ->
                prefs.addUdpPhone(phone)
                DiagnosticLog.log(TAG, "[$attemptId] $event；记下这台手机，下次连接直接用 UDP")
            }
            is AudioEvent.Ended -> {
                stopSession(event.stream.dataSessionId, "数据会话结束（${event.reason.label}）")
                // 手机拆掉数据会话就是不放了：焦点一并放掉（通话中的通话焦点除外），它重新出声时会再要；被新的替换时不放。
                // 例外：声音正在走控制连接时（老鸿蒙），手机每隔几秒就拆一次没连上的数据会话，声音却一直在放，这时不放焦点，
                // 焦点跟着控制连接那一路的出声、停声走。只看最近 [CONTROL_AUDIO_ACTIVE_MS] 内有没有收到：纯血鸿蒙只在数据连接
                // 连上前从控制连接送一点，之后照常放焦点。
                if (event.reason == AudioEndReason.PEER_TEARDOWN || event.reason == AudioEndReason.LISTEN_FAILED) {
                    val since = SystemClock.elapsedRealtime() - synchronized(lock) { lastControlAudioAt }
                    if (since > CONTROL_AUDIO_ACTIVE_MS) synchronized(lock) { focus }?.dataSessionEnded()
                }
            }
            is AudioEvent.PeerClosed -> stopSession(event.stream.dataSessionId, "数据连接断开")
            else -> Unit
        }
    }

    override fun onAudioRawData(stream: AudioStreamInfo, data: ByteArray, offset: Int, length: Int) {
        capture()?.onRawData(stream, data, offset, length)
    }

    override fun onAudioPacket(packet: AudioPacket) {
        val stale = ArrayList<Stream>(0)
        try {
            deliver(packet, stale)
        } finally {
            for (stream in stale) stream.finish()
        }
    }

    /** 在 [lock] 里找到（或建好）这一路、送进播放器；要关掉的旧播放器放进 [stale]，由调用方出锁之后关。 */
    private fun deliver(packet: AudioPacket, stale: MutableList<Stream>) {
        synchronized(lock) {
            if (closed) return
            if (!packet.playable) {
                muted++
                if (muted == 1L) DiagnosticLog.log(TAG, "[$attemptId] 载荷不像声音（多半还有一层没解开），静音不放；看分帧识别的日志和抓包")
                return
            }
            val control = packet.stream.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID)
            val now = SystemClock.elapsedRealtime()
            stallWatch.onPacket(now)
            ensureStallTicker()
            if (control) {
                lastControlAudioAt = now
            } else {
                lastDataAudioAt = now
            }
            // 数据连接已经在送声音时，控制连接那一路送的是同一份声音，丢掉，免得两个播放器各放一遍（见 ControlAudioSupersede）。
            if (ControlAudioSupersede.drop(control, now, lastDataAudioAt)) {
                supersededPackets++
                if (supersededPackets == 1L) {
                    // 之前从控制连接建出来的播放器也一起关掉：它里面还攒着同一份声音的旧数据，留着会继续放一遍。
                    val dup = streams.values.filter { it.key.dataSessionId.startsWith(AudioStreamInfo.CONTROL_SESSION_ID) }
                    for (stream in dup) streams.remove(stream.key)
                    stale += dup
                    DiagnosticLog.log(
                        TAG,
                        "[$attemptId] 数据连接已经在送声音，控制连接那一路是重复的，丢掉不放" +
                            if (dup.isEmpty()) "（累计在统计里）" else "（关掉控制连接的 ${dup.size} 个播放器）",
                    )
                }
                return
            }
            val stream = streamFor(packet, stale) ?: return
            val target = stream.player
            when (packet.codec) {
                AudioCodec.PCM -> target.queuePcm(
                    packet.data, packet.offset, packet.length, packet.byteOrder == PcmByteOrder.BIG_ENDIAN,
                )
                AudioCodec.AAC -> target.queueAac(packet.data, packet.offset, packet.length)
            }
            stream.packets++
            if (stream.packets % STATS_EVERY == 0L) {
                val underruns = target.trackUnderruns?.let { "，音轨欠载 $it 次" } ?: ""
                val dup = if (supersededPackets > 0) "，控制连接重复丢 $supersededPackets 包" else ""
                DiagnosticLog.log(
                    TAG,
                    "[$attemptId] ${stream.label()}已送进播放器 ${stream.packets} 包（静音 $muted$dup）；${target.latency ?: "延迟还没测到"}；" +
                        "起播压回丢 ${target.startTrimmedMillis}ms，削峰丢 ${target.trimmedMillis}ms（${target.trimmedChunks} 块），" +
                        "突发超限丢 ${target.droppedMillis}ms，放空 ${target.starvations} 次$underruns",
                )
            }
        }
    }

    /**
     * 视频开始/停止出帧时由视频侧调用。
     *
     * 只影响**之后新建**的音乐播放器：已经在播的播放器换缓冲要重建音轨，会断一下声音，比不同步更难受。
     * 实际使用中投屏时视频流一直在，第一个音乐播放器建出来就是对的。
     */
    fun onVideoActive(active: Boolean) {
        if (videoActive == active) return
        videoActive = active
        DiagnosticLog.log(TAG, "[$attemptId] 视频${if (active) "开始出帧，音乐改用薄缓冲（保证音画同步）" else "停止出帧，音乐恢复厚缓冲"}")
    }

    /** 连接结束：停掉播放、放掉焦点、写完抓包。只在调度线程上调用（执行器已经停了，不会再有回调）。 */
    override fun close() {
        uiVisibility?.removeListener(visibilityListener)
        var ticker: ScheduledExecutorService? = null
        val all = synchronized(lock) {
            if (closed) return
            closed = true
            ticker = stallTicker
            stallTicker = null
            streams.values.toList().also { streams.clear() }
        }
        ticker?.shutdown()
        for (stream in all) stream.finish()
        // 连接收尾：把「在通话」的标记撤掉，音量键交还系统。
        CallVolumeGate.clear(this)
        // 各路的「停止出声」已经投给焦点控制；它在这些之后放掉全部焦点、停线程。
        synchronized(lock) { focus.also { focus = null } }?.close()
        synchronized(lock) { capture }?.close()
    }

    // ---------------- 内部 ----------------

    private fun capture(): AudioCapture? = synchronized(lock) {
        if (closed) return null
        capture ?: AudioCaptureFactory.create(app, attemptId).also { capture = it }
    }

    /** 焦点控制在第一次用到时才建（没有声音的连接不开线程）。连接关掉之后为 null。 */
    private fun focusController(): AudioFocusController? = synchronized(lock) {
        focus ?: if (closed) null else AudioFocusController(app, FocusListener()).also { focus = it }
    }

    /** 停送监测的定时器也懒建（收到第一个声音包才算「该有声音了」）。 */
    private fun ensureStallTicker() {
        if (synchronized(lock) { stallTicker != null }) return
        val ticker = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "OpenHC-AudioStall").also { it.isDaemon = true }
        }
        synchronized(lock) {
            if (stallTicker != null || closed) {
                ticker.shutdown()
                return
            }
            stallTicker = ticker
        }
        ticker.scheduleWithFixedDelay({ checkStall() }, STALL_CHECK_EVERY_MILLIS, STALL_CHECK_EVERY_MILLIS, TimeUnit.MILLISECONDS)
    }

    /**
     * 定时检查手机是不是停送了声音：手机还拿着媒体/导航焦点（没放弃），却长时间没有新包。
     * 先自动重发音频 SETUP 让手机重新推流（能自己恢复就不打扰用户）；重发过还没恢复才弹提示。
     * 此时画面和连接都正常，根子在手机侧，车机只能试着踢醒它、再教用户在手机上处理。
     */
    private fun checkStall() {
        try {
            if (synchronized(lock) { closed }) return
            val now = SystemClock.elapsedRealtime()
            if (++stallTicks % PERIODIC_STATS_EVERY == 0L) logPeriodicStats()
            if (stallWatch.shouldRetry(now)) {
                DiagnosticLog.log(
                    TAG,
                    "[$attemptId] 已连续 ${AudioStallWatch.SILENCE_MILLIS / 1000} 秒以上没有新声音包（画面和连接正常），" +
                        "自动重发音频 SETUP 并通知手机重新切音频输出",
                )
                retryAudio()
                // 实车出现过：推流中途手机停发媒体包且焦点没放弃，重发 SETUP 手机也不回（已进入推流态忽略重复 SETUP）。
                // 给手机发一次「暂时失去焦点→拿回焦点」，触发它的音频路由把媒体重新切到 HiCar。
                try {
                    tellPhone(CarAudioFocus.LOST_TRANSIENT)
                    Handler(Looper.getMainLooper()).postDelayed({
                        try {
                            if (!synchronized(lock) { closed }) tellPhone(CarAudioFocus.GAINED)
                        } catch (t: Throwable) {
                            DiagnosticLog.log(TAG, "[$attemptId] 声音恢复焦点通知失败：$t")
                        }
                    }, STALL_FOCUS_NUDGE_GAP_MILLIS)
                } catch (t: Throwable) {
                    DiagnosticLog.log(TAG, "[$attemptId] 通知手机切换音频焦点失败：$t")
                }
            }
            if (stallWatch.shouldWarn(now)) {
                DiagnosticLog.log(TAG, "[$attemptId] 自动重发后仍没有声音，弹提示让用户在手机上处理")
                Handler(Looper.getMainLooper()).post {
                    if (synchronized(lock) { closed }) return@post
                    Toast.makeText(app, R.string.audio_stalled_hint, Toast.LENGTH_LONG).show()
                }
            }
        } catch (t: Throwable) {
            // 声音的问题是附加功能，检查出错不能连累投屏。
            DiagnosticLog.log(TAG, "[$attemptId] 声音停送检查出错（不影响声音）：$t")
        }
    }

    /**
     * 周期快照：每 [PERIODIC_STATS_EVERY] 轮检查（约半分钟）把各路声音的队列、延迟、丢帧、放空、欠载记一行。
     *
     * 为什么要有：原来只在每 [STATS_EVERY] 包时记一行，手机一停送就没有新行，日志上只看得到「最后一行的数字」，
     * 没法判断停送期间队列是慢慢放空了、还是一直堵着。快照跟着停送检查的定时器走，有包没包都记。
     */
    private fun logPeriodicStats() {
        val snapshot = synchronized(lock) { streams.values.toList() }
        for (stream in snapshot) {
            try {
                val player = stream.player
                val underruns = player.trackUnderruns?.let { "，音轨欠载 $it 次" } ?: ""
                DiagnosticLog.log(
                    TAG,
                    "[$attemptId] ${stream.label()}周期快照：已送 ${stream.packets} 包；${player.latency ?: "延迟还没测到"}；" +
                        "队列 ${player.queuedMillis}ms，放空 ${player.starvations} 次，削峰丢 ${player.trimmedMillis}ms，" +
                        "突发超限丢 ${player.droppedMillis}ms$underruns",
                )
            } catch (t: Throwable) {
                // 快照只是给排查用的，这一路已经关掉读不到就算了。
                DiagnosticLog.log(TAG, "[$attemptId] 声音周期快照读不到（不影响声音）：$t")
            }
        }
    }

    /** 界面回到前台（主线程）：已有焦点控制才转给它，没在放声音的连接不用为此开线程。 */
    private fun onUiVisible() {
        synchronized(lock) { focus }?.uiVisible()
    }

    private inner class FocusListener : AudioFocusController.Listener {
        override fun onVolume(usage: AudioUsage, volume: Float) {
            synchronized(lock) {
                volumes[usage] = volume
                for (stream in streams.values) if (stream.usage == usage) stream.player.setVolume(volume)
            }
        }

        override fun onPhoneChange(change: AudioFocusPolicy.PhoneChange) {
            val message = when (change) {
                AudioFocusPolicy.PhoneChange.GAINED -> CarAudioFocus.GAINED
                AudioFocusPolicy.PhoneChange.LOST -> CarAudioFocus.LOST
                AudioFocusPolicy.PhoneChange.LOST_TRANSIENT -> CarAudioFocus.LOST_TRANSIENT
                AudioFocusPolicy.PhoneChange.DUCK -> CarAudioFocus.DUCK
            }
            if (synchronized(lock) { closed }) return
            tellPhone(message)
        }

        override fun onLog(message: String) {
            DiagnosticLog.log(TAG, "[$attemptId] $message")
        }

        override fun onMediaFocus(held: Boolean) {
            mediaFocusChanged(held)
        }
    }

    /**
     * 手机的焦点消息交给焦点控制，带着手机要的焦点类型（不分流的手机播报导航时要的是「短暂、压低别人」，
     * 不能因此长期拿走车机收音机的焦点）。分流消息按它的用途。老式消息（type 1～5）：通话、铃声按各自的用途
     * （它们本来就是单独一路）；别的用途手机不分流时混在媒体里，一律当媒体——只有说的确实是媒体（或用途不明）的放弃
     * 才放媒体焦点，免得别的用途的放弃把音乐的焦点放掉。
     */
    private fun onPhoneFocus(message: PhoneAudioFocus) {
        val route = message.route
        val usage = when {
            message.split -> route?.let { usageOf(it) } ?: return
            route == AudioRoute.CALL || route == AudioRoute.RINGTONE -> usageOf(route)
            else -> AudioUsage.MEDIA
        }
        if (usage == AudioUsage.MEDIA || usage == AudioUsage.NAVIGATION) {
            when (message.action) {
                PhoneAudioFocus.Action.REQUEST -> stallWatch.onPhoneRequest()
                PhoneAudioFocus.Action.ABANDON -> stallWatch.onPhoneAbandon()
                PhoneAudioFocus.Action.ABANDON_ALL -> stallWatch.onPhoneAbandon()
                else -> Unit
            }
        }
        val controller = focusController() ?: return
        when (message.action) {
            PhoneAudioFocus.Action.REQUEST ->
                controller.phoneRequested(usage, AudioFocusPolicy.Gain.ofPhoneFocusType(message.focusType))
            PhoneAudioFocus.Action.ABANDON ->
                if (message.split || usage != AudioUsage.MEDIA || route == null || route == AudioRoute.MEDIA) {
                    controller.phoneAbandoned(usage)
                }
            PhoneAudioFocus.Action.ABANDON_ALL -> controller.phoneAbandonedAll()
            PhoneAudioFocus.Action.POLICY, PhoneAudioFocus.Action.OTHER -> Unit
        }
    }

    private fun onVerdict(event: AudioEvent.CodecVerdict) {
        val phone = event.phone ?: return
        val record = prefs.recordPcmVerdict(phone.key, phone.name, event.verdict, System.currentTimeMillis())
        val outcome = when {
            record.useAac -> "这台手机下次连接改声明 AAC（设置页「声音」里能看到、能恢复）"
            event.verdict.failure -> "连续不出声 ${record.failures} 次，出过声的手机要连续 2 次才改用 AAC"
            else -> "记下：这台手机能用 PCM"
        }
        DiagnosticLog.log(TAG, "[$attemptId] $phone：${event.verdict.label}；$outcome")
    }

    /**
     * 这一路的播放器：没有就建（格式取自数据会话，编码按载荷判断）。放不了的数据会话返回 null。
     * 编码变了的旧播放器从表里拿掉、放进 [stale]（持有 [lock] 时不关它）。
     */
    private fun streamFor(packet: AudioPacket, stale: MutableList<Stream>): Stream? {
        val info = packet.stream
        // 一路声音一个播放器，路号就够（同一路里 SSRC 会变）。声道不参与查找，原因见 StreamKey。
        val key = StreamKey(info.dataSessionId, packet.lane)
        var route = packet.route
        streams[key]?.let { existing ->
            // 微信语音这类 VoIP 会在一句话中间来回切「2 通话」和「0 不带」，规则见 LaneRouteStickiness。
            route = LaneRouteStickiness.route(
                currentRoute = existing.route,
                packetRoute = packet.route,
                usage = packet.usage,
                ageMillis = SystemClock.elapsedRealtime() - existing.bornAt,
            )
            if (existing.player.format.encoding == encodingOf(packet.codec) && route == existing.route) return existing
            streams.remove(key)
            stale += existing
        }
        if (info.dataSessionId in unsupportedSessions) return null
        val encoding = encodingOf(packet.codec)
        if (encoding == AudioPlayer.Encoding.PCM_16 && info.bitsPerSample != 16) {
            return unsupported(info, "只支持 16 位 PCM，手机给的是 ${info.bitsPerSample} 位")
        }
        val format = try {
            AudioPlayer.Format(info.sampleRate, info.channels, encoding)
        } catch (e: IllegalArgumentException) {
            return unsupported(info, e.message ?: "格式不支持")
        }
        val usage = usageOf(route)
        val stream = Stream(key, usage, route)
        // 播视频时音乐不垫：垫下去就是一秒的音画不同步。纯听音乐时垫（无线还要再多垫一点）。
        val videoThin = videoActive && usage == AudioUsage.MEDIA
        val audioish = usage == AudioUsage.MEDIA || usage == AudioUsage.NAVIGATION
        // 安卓 5 以前的老车机有线也垫：那几年的 CPU 弱、Dalvik GC 停顿长，80ms 起播撑不住几十毫秒的停顿，
        // 音乐就断断续续。2026-12 实车日志（4.2.2 有线、听音乐）：手机切应用、开音乐那阵子供数一顿一顿
        //（成段断 300～500ms）；垫 250ms 后 2 分钟里仍放空 16 次。现在垫 650ms（起播门槛约 730ms）。
        // 分流开着时手机在播报开始那阵停供、播完约 2 倍速补发，根子在车机 TCP 接收窗口太小（64KB、不缩放，
        // 两路 PCM 加视频顶到上限，见 TcpConnection.WINDOW_SCALE，v360 修）；不再因此多垫。万一还断，播放器
        // 接连放空会自动加厚（AudioPlayer.growAfterStarve，最多 +600ms）。代价是看视频时声音比画面晚约 0.8～1.4 秒。
        val legacyCushion = legacyWiredCushionMillis > 0 && audioish
        val cushion = when {
            wireless && !videoThin && audioish -> WIRELESS_CUSHION_MILLIS
            legacyCushion -> legacyWiredCushionMillis
            else -> 0
        }
        val cushioned = if (cushion > 0) tuning.withCushion(cushion) else tuning
        // 媒体突发加宽：手机暂停供数后常以约 2 倍速补发，补发超过上限就会从最旧丢掉一大段（2026-12 实车
        // 分流开着时一次丢了 2 秒多）。原先只在「没播视频」时加宽，可这台车机投屏时视频一直在，等于从没生效过；
        // 稳态削峰会把补发多出来的延迟慢慢压回去，会丢一大段更难受，所以老车机有线的媒体一律加宽。
        val playerTuning =
            if (legacyCushion && usage == AudioUsage.MEDIA) {
                cushioned.withMaxCushion(LEGACY_WIRED_BURST_HEADROOM_MILLIS)
            } else {
                cushioned
            }
        stream.player = AudioPlayer(format, stream, playerTuning, usage)
        volumes[usage]?.let { stream.player.setVolume(it) }
        streams[key] = stream
        DiagnosticLog.log(
            TAG,
            "[$attemptId] 建播放器：${stream.label()}，$format，音轨用途 ${usage.label}" +
                "（按载荷判断是 ${packet.codec.label}，声明的是 ${info.codec.label}）；${stream.player.tuning}",
        )
        return stream
    }

    private fun unsupported(stream: AudioStreamInfo, why: String): Stream? {
        unsupportedSessions += stream.dataSessionId
        DiagnosticLog.log(TAG, "[$attemptId] 放不了这次的声音：$why")
        return null
    }

    private fun stopSession(dataSessionId: String, why: String) {
        val stopped = synchronized(lock) {
            val gone = streams.values.filter { it.key.dataSessionId == dataSessionId }
            for (stream in gone) streams.remove(stream.key)
            gone
        }
        for (stream in stopped) {
            stream.finish()
            DiagnosticLog.log(TAG, "[$attemptId] 关播放器：${stream.label()}，$why")
        }
    }

    private companion object {
        const val TAG = "OpenHC-Audio"

        /** 每一路每这么多包记一行统计（媒体 AAC 约 10 秒）。 */
        const val STATS_EVERY = 500L

        /** 无线时音乐和导航多攒的毫秒数：车机扫描 WiFi 时投屏信道一次停 0.1～0.3 秒，留点余量。 */
        const val WIRELESS_CUSHION_MILLIS = 300

        /** 安卓 5 以前的老车机有线也垫的毫秒数：那几年的 CPU 弱、GC 停顿长，80ms 起播扛不住。
         *  实车 4.2.2 上 250ms 仍会反复放空（2 分钟 16 次）。2026-12 v359 曾为分流时的播报暂停垫到 1400ms，
         *  车主嫌声音比画面晚约 1.5 秒不接受；v360 用 TCP 窗口缩放（TcpConnection.WINDOW_SCALE）从根上解，
         *  垫底回到 650ms，扛不住的由放空自适应（最多 +600ms）兜底。 */
        const val LEGACY_WIRED_CUSHION_MILLIS = 650

        /** 安卓 5 以前老车机有线的媒体突发上限加宽（毫秒）：手机暂停后补发可到约 2.3 秒（2026-12 实车实测），
         *  加宽后整段都播出来，不再从最旧丢掉一大截；稳态削峰会把多出来的延迟慢慢压回去。 */
        const val LEGACY_WIRED_BURST_HEADROOM_MILLIS = 2_500

        /** 控制连接上的声音这么久之内收到过，就算还在放。 */
        private const val CONTROL_AUDIO_ACTIVE_MS = 1_500L

        /** 停送监测多久查一次（毫秒）。 */
        private const val STALL_CHECK_EVERY_MILLIS = 5_000L

        /** 声音停送自救时「暂时失去焦点」到「拿回焦点」之间的间隔（毫秒）。 */
        private const val STALL_FOCUS_NUDGE_GAP_MILLIS = 800L

        /** 每这么多轮停送检查记一次各路声音的周期快照（6 轮 ≈ 半分钟）。 */
        private const val PERIODIC_STATS_EVERY = 6L

        fun encodingOf(codec: AudioCodec): AudioPlayer.Encoding =
            if (codec == AudioCodec.PCM) AudioPlayer.Encoding.PCM_16 else AudioPlayer.Encoding.AAC

        fun usageOf(route: AudioRoute): AudioUsage = when (route) {
            AudioRoute.MEDIA -> AudioUsage.MEDIA
            AudioRoute.NAVIGATION -> AudioUsage.NAVIGATION
            AudioRoute.VOICE -> AudioUsage.ASSISTANT
            AudioRoute.CALL -> AudioUsage.CALL
            AudioRoute.RINGTONE -> AudioUsage.RINGTONE
        }
    }
}
