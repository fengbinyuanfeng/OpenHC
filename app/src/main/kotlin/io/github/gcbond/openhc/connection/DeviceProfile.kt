package io.github.gcbond.openhc.connection

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import io.github.gcbond.openhc.platform.media.DecoderCatalog
import io.github.gcbond.openhc.settings.DiagnosticLog
import java.io.File
import java.io.IOException

/**
 * 设备信息卡（设置 → 诊断 →「设备信息」）：把这台车机的型号、系统版本、屏幕、解码器，以及系统里能读到的
 * 版本类属性一次列出来，同时写进诊断日志（标签 [TAG]）。
 *
 * 排障时第一眼要看的就是这些：车机「设置 → 版本」里那几行（系统版本、控制器版本、硬件版本、桌面版本、
 * 蓝牙音乐版本）多半是厂商写在系统属性里的，普通应用读得到；这里把名字像版本号的属性都列出来，
 * 车主对着车机那一页就能核对，之后再判断问题出在哪一层。
 *
 * 要起 getprop 进程、读 `/system/etc` 下的解码器清单，必须在后台线程调用。
 */
internal object DeviceProfile {

    const val TAG = "OpenHC-Device"

    /** 读一遍并写进诊断日志，返回给界面显示的行。 */
    fun log(context: Context): List<String> {
        val lines = lines(context)
        for (line in lines) DiagnosticLog.log(TAG, line)
        return lines
    }

    /** 设备信息卡的内容，每行一条。读不到的项目写「读不到」，不抛异常。 */
    fun lines(context: Context): List<String> {
        val out = ArrayList<String>()
        out += "设备信息"
        out += "品牌 / 型号：${Build.MANUFACTURER} / ${Build.MODEL}" +
            "（产品 ${Build.PRODUCT}，设备 ${Build.DEVICE}，硬件 ${Build.HARDWARE}，主板 ${Build.BOARD}）"
        out += "安卓：${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}），" +
            "系统版本号 ${Build.DISPLAY}，增量版本 ${Build.VERSION.INCREMENTAL}"
        out += "系统指纹：${Build.FINGERPRINT}"
        out += "CPU：${Build.CPU_ABI}，${Runtime.getRuntime().availableProcessors()} 核"
        out += memoryLine(context)
        val screen = try {
            DeviceInfo.screen(context)
        } catch (e: Exception) {
            null
        }
        out += if (screen == null) {
            "屏幕：读不到"
        } else {
            "屏幕：${screen.width}×${screen.height}，DPI ${screen.densityDpi}，按刷新率算出的帧率 ${screen.autoFps}"
        }
        out += "H.264 解码器（系统清单里的）：${decoderLine(screen)}"
        val codecFiles = codecsFiles()
        val codecLabel = if (codecFiles.isEmpty()) {
            "/system/etc 下没找到 media_codecs*.xml"
        } else {
            codecFiles.joinToString("、") { it.name }
        }
        out += "系统声明的 H.264 解码能力（$codecLabel）："
        for (limit in avcLimits(readCodecsXml(codecFiles))) out += "  $limit"
        out += "版本类系统属性："
        for (prop in versionPropLines(DeviceInfo.getPropOutput())) out += "  $prop"
        return out
    }

    private fun memoryLine(context: Context): String {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return "内存：读不到"
        return try {
            val info = ActivityManager.MemoryInfo()
            manager.getMemoryInfo(info)
            "内存：总共 ${info.totalMem / MEGABYTE} MB，可用 ${info.availMem / MEGABYTE} MB"
        } catch (e: RuntimeException) {
            "内存：读不到"
        }
    }

    private fun decoderLine(screen: ScreenSpec?): String {
        val width = screen?.width ?: 0
        val height = screen?.height ?: 0
        val candidates = try {
            if (width > 0 && height > 0) DecoderCatalog.candidates(width, height) else emptyList()
        } catch (e: Throwable) {
            // 老系统上查清单可能抛 Error（缺方法、缺类），设备信息卡不能因此崩掉。
            return "读不到（${e.javaClass.simpleName}）"
        }
        if (candidates.isEmpty()) return "清单里没有 H.264 解码器"
        return candidates.joinToString("、") { "${it.name}（${if (it.hardware) "硬件" else "软件"}）" }
    }

    /** `/system/etc` 下所有名字以 media_codecs 开头、.xml 结尾的文件，按名字排好。 */
    private fun codecsFiles(): List<File> = try {
        File("/system/etc").listFiles()
            ?.filter { it.name.startsWith("media_codecs") && it.name.endsWith(".xml") }
            ?.sortedBy { it.name }
            ?: emptyList()
    } catch (e: RuntimeException) {
        emptyList()
    }

    private fun readCodecsXml(files: List<File>): String? {
        val text = StringBuilder()
        for (file in files.take(CODECS_FILE_LIMIT)) {
            try {
                text.append(file.readText())
            } catch (e: IOException) {
                continue
            } catch (e: RuntimeException) {
                continue
            }
        }
        return text.toString().ifEmpty { null }
    }

    /**
     * 从解码器清单里挑出 H.264 解码器声明的尺寸和帧率，每个解码器一行；清单读不到时返回空列表。
     *
     * 安卓 5.0 以前查不到解码器能力（`getAchievableFrameRatesFor` 是 API 23 才有的），投屏时只能按固定上限
     * 声明帧率；清单文件里写了什么，至少能让我们知道这台车机的解码器自己怎么说。
     */
    fun avcLimits(xml: String?): List<String> {
        if (xml.isNullOrBlank()) return emptyList()
        val out = ArrayList<String>()
        for (block in CODEC_BLOCK.findAll(xml)) {
            val attributes = attributesOf(block.value.substringBefore('>'))
            val name = attributes["name"] ?: continue
            val type = attributes["type"] ?: continue
            if (!type.equals("video/avc", ignoreCase = true)) continue
            if (name.contains("encoder", ignoreCase = true)) continue
            val limits = LIMIT_TAG.findAll(block.groupValues[1]).mapNotNull { limit ->
                val values = attributesOf(limit.groupValues[1])
                val limitName = values["name"] ?: return@mapNotNull null
                if (limitName != "size" && limitName != "frame-rate") return@mapNotNull null
                val value = values["range"] ?: values["value"]
                    ?: listOfNotNull(values["min"], values["max"]).joinToString("～")
                "$limitName=${value.ifEmpty { "?" }}"
            }.toList()
            out += if (limits.isEmpty()) "$name（没写尺寸和帧率）" else "$name：${limits.joinToString("，")}"
        }
        return out
    }

    /**
     * 从 getprop 输出里挑名字像版本号的属性（名字里有一节是 version / ver / byd），值空的不要，最多 [limit] 行；
     * 拿不到属性、或一条都没有时给一行说明。
     */
    fun versionPropLines(output: String?, limit: Int = 40): List<String> {
        if (output == null) return listOf("（读不到系统属性）")
        val picked = output.lineSequence().filter { line ->
            val name = line.removePrefix("[").substringBefore("]").lowercase()
            VERSION_NAME.containsMatchIn(name) && line.substringAfter("]: [", "").removeSuffix("]").isNotBlank()
        }.take(limit).toList()
        return picked.ifEmpty { listOf("（没有名字像版本号的属性）") }
    }

    private fun attributesOf(text: String): Map<String, String> =
        ATTRIBUTE.findAll(text).associate { it.groupValues[1] to it.groupValues[2] }

    private const val MEGABYTE = 1024L * 1024L
    private const val CODECS_FILE_LIMIT = 6

    /** `<MediaCodec …>…</MediaCodec>` 一整块。清单是系统自带的固定格式，正则够用，也免得引入 XML 解析器。 */
    private val CODEC_BLOCK = Regex("<MediaCodec\\b[^>]*>(.*?)</MediaCodec>", RegexOption.DOT_MATCHES_ALL)
    private val LIMIT_TAG = Regex("<Limit\\b([^>]*)>")
    private val ATTRIBUTE = Regex("([\\w-]+)=\"([^\"]*)\"")

    /** 名字里有一节是 version / ver / byd：按「点或下划线分开的一节」匹配，免得把 server 这类词算进来。 */
    private val VERSION_NAME = Regex("(^|[._])(version|ver|byd)([._]|$)")
}
