package com.csbench.app.data

import org.json.JSONObject

/** 节点导入信息。 */
data class NodeMeta(
    val index: Int,
    val name: String,
    val proto: String,
    val supported: Boolean,
    val reason: String,
)

/** 一次 HTTPS 小请求样本。 */
data class LatencySample(
    val ok: Boolean,
    val tlsMs: Long?,
    val ttfbMs: Long?,
    val status: Int?,
    val err: String?,
    val source: String = "A",
) {
    /** 首字节时间（毫秒）。 */
    val ttfb: Long? get() = ttfbMs
}

/** 延迟阶段结果：次数、成功率、成功样本中位数。 */
data class LatencyResult(
    val attempts: Int,
    val okCount: Int,
    val samples: List<LatencySample>,
) {
    private val okTls = samples.filter { it.ok && it.tlsMs != null }.map { it.tlsMs!! }
    private val okTtfb = samples.filter { it.ok && it.ttfbMs != null }.map { it.ttfbMs!! }
    val medTls: Long? = okTls.sorted().median()
    val medTtfb: Long? = okTtfb.sorted().median()
    val availability: Double = if (attempts == 0) 0.0 else okCount.toDouble() / attempts

    private fun List<Long>.median(): Long? =
        if (isEmpty()) null else (this[(size - 1) / 2] + this[size / 2]) / 2
}

/** 单连接下载结果。elapsedMs 从首个正文字节起算（含预热）。 */
data class DownloadResult(
    val status: Int,
    val bytes: Long,
    val warmupBytes: Long,
    val firstByteMs: Long,
    val elapsedMs: Long,
    val perSecond: List<Long>,
    val cancelled: Boolean,
    val invalid: String?,
    val err: String?,
    val warmupMs: Long = 0,
) {
    /** 有效窗口字节（不含预热）。 */
    val windowBytes: Long get() = bytes

    /** 有效窗口时长（毫秒）：总时长扣掉预热期。 */
    val windowElapsedMs: Long get() = (elapsedMs - warmupMs).coerceAtLeast(0)

    /** 平均 MB/s（十进制）。无效或无窗口样本返回 null。 */
    val avgMBs: Double?
        get() = if (cancelled || err != null || invalid != null || windowElapsedMs <= 0 || windowBytes <= 0) null
        else windowBytes / (windowElapsedMs / 1000.0) / 1_000_000.0

    /** 峰值 = 完整 1 秒窗口最大值（字节/秒）。 */
    val peakBytesPerSec: Long? get() = perSecond.take((windowElapsedMs / 1000).toInt()).maxOrNull()

    /** 预热后不足 3 个完整窗口 → 样本太短。 */
    val tooShort: Boolean get() = windowElapsedMs < 3000 || perSecond.size < 3
}

/** HLS 单分片记录。dlSec = 完整接收耗时（秒）。 */
data class SegmentRecord(
    val uri: String,
    val extinfSec: Double,
    val bytes: Long,
    val startMs: Long,
    val firstByteMs: Long,
    val doneMs: Long,
    val status: Int,
    val ok: Boolean,
    val err: String?,
) {
    val dlSec: Double get() = doneMs / 1000.0
}

/** HLS 复测结果（实测部分）。 */
data class HlsResult(
    val manifestMs: Long,
    val variantBw: Long,
    val segments: List<SegmentRecord>,
    val bytesTotal: Long,
    val mediaSec: Double,
    val aborted: String?,
) {
    private val okSegs = segments.filter { it.ok && it.err == null && it.bytes > 0 && it.doneMs > 0 && it.extinfSec > 0 }
    /** 分片有效吞吐（Mbps）= 完整分片总字节 × 8 ÷ 各片请求耗时之和。 */
    val segThroughputMbps: Double?
        get() = if (okSegs.isEmpty()) null
        else okSegs.sumOf { it.bytes } * 8.0 / okSegs.sumOf { it.dlSec } / 1_000_000.0

    val finished: Boolean get() = aborted == null && mediaSec + 1e-6 >= 30 && okSegs.isNotEmpty() && okSegs.size == segments.size
}

/** 缓冲模拟结果（模拟部分）。 */
data class VideoSimData(
    val started: Boolean,
    val startupWaitSec: Double?,
    val stallCount: Int,
    val stallSec: Double,
    val mediaSec: Double,
    val stallRatio: Double?,
)

/** 阶段。 */
enum class Stage(val label: String) {
    LATENCY("连通与延迟"),
    QUICK("下载快测"),
    SUSTAIN("持续下载"),
    VIDEO("视频复测"),
}

/** 每节点的聚合结果。 */
data class NodeResults(
    val latency: LatencyResult? = null,
    val quick: DownloadResult? = null,
    val sustain: DownloadResult? = null,
    val video: HlsResult? = null,
    val sim: VideoSimData? = null,
    val quickB: DownloadResult? = null,
    val sustainB: DownloadResult? = null,
    val dual: Boolean = false,
)

// ---- JSON 解析（bridge 返回） -------------------------------------------

fun parseNodeMeta(json: String): NodeMeta {
    val o = JSONObject(json)
    return NodeMeta(
        index = o.optInt("index"),
        name = o.optString("name"),
        proto = o.optString("proto"),
        supported = o.optBoolean("supported"),
        reason = o.optString("reason"),
    )
}

fun parseLatency(json: String): LatencyResult {
    val o = JSONObject(json)
    val arr = o.optJSONArray("samples") ?: return LatencyResult(0, 0, emptyList())
    val list = (0 until arr.length()).map { i ->
        val s = arr.getJSONObject(i)
        LatencySample(
            ok = s.optBoolean("ok"),
            tlsMs = if (s.has("tls_ms") && !s.isNull("tls_ms")) s.optLong("tls_ms") else null,
            ttfbMs = if (s.has("ttfb_ms") && !s.isNull("ttfb_ms")) s.optLong("ttfb_ms") else null,
            status = if (s.has("status") && !s.isNull("status")) s.optInt("status").takeIf { it > 0 } else null,
            err = s.optString("err").ifEmpty { null },
        )
    }
    return LatencyResult(o.optInt("attempts"), o.optInt("ok_count"), list)
}

fun parseDownload(json: String, warmupMs: Long): DownloadResult {
    val o = JSONObject(json)
    val arr = o.optJSONArray("per_second")
    val perSec = arr?.let { a -> (0 until a.length()).map { i -> a.getLong(i) } } ?: emptyList()
    return DownloadResult(
        status = o.optInt("status"),
        bytes = o.optLong("bytes"),
        warmupBytes = o.optLong("warmup_bytes"),
        firstByteMs = o.optLong("first_byte_ms"),
        elapsedMs = o.optLong("elapsed_ms"),
        perSecond = perSec,
        cancelled = o.optBoolean("cancelled"),
        invalid = o.optString("invalid").ifEmpty { null },
        err = o.optString("err").ifEmpty { null },
        warmupMs = warmupMs,
    )
}

fun parseHls(json: String): HlsResult {
    val o = JSONObject(json)
    val arr = o.optJSONArray("segments")
    val segs = arr?.let { a ->
        (0 until a.length()).map { i ->
            val s = a.getJSONObject(i)
            SegmentRecord(
                uri = s.optString("uri"),
                extinfSec = s.optDouble("extinf", 0.0),
                bytes = s.optLong("bytes"),
                startMs = s.optLong("start_ms"),
                firstByteMs = s.optLong("first_byte_ms"),
                doneMs = s.optLong("done_ms"),
                status = s.optInt("status"),
                ok = s.optBoolean("ok"),
                err = s.optString("err").ifEmpty { null },
            )
        }
    } ?: emptyList()
    return HlsResult(
        manifestMs = o.optLong("manifest_ms"),
        variantBw = o.optLong("variant_bw"),
        segments = segs,
        bytesTotal = o.optLong("bytes_total"),
        mediaSec = o.optDouble("media_sec", 0.0),
        aborted = o.optString("aborted").ifEmpty { o.optString("err").ifEmpty { null } },
    )
}
