package com.csbench.app.report

import android.graphics.*
import android.text.TextPaint
import android.text.TextUtils
import com.csbench.app.BuildConfig
import com.csbench.app.bench.BenchUiState
import com.csbench.app.bench.Format
import com.csbench.app.bench.reading
import com.csbench.app.data.NodeResults
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.*

private const val WIDTH = 1800
private const val HEAD = 210
private const val ROW = 94
private const val FOOT = 142
private val ink = Color.rgb(28,28,30)
private val gray = Color.rgb(91,91,99)
private val blue = Color.rgb(0,98,209)
private val teal = Color.rgb(0,116,114)
private val warn = Color.rgb(180,35,24)
private val line = Color.rgb(220,224,230)
private val paper = Color.rgb(242,242,247)

fun renderReport(
    output: OutputStream, st: BenchUiState, entries: List<Pair<Int, NodeResults>>,
    sort: String, anonymous: Boolean,
) {
    val readings = entries.map { it.second.reading }
    val maxSpeed = readings.mapNotNull { it.avgMBs }.maxOrNull() ?: 0.0
    val peak = readings.mapNotNull { it.peak }.maxOrNull() ?: 0
    val seconds = readings.maxOfOrNull { it.chart.size }?.coerceAtLeast(1) ?: 1
    val mbps = st.settings.unitMbps
    val unit = if (mbps) "Mbps" else "MB/s"
    val date = SimpleDateFormat("yyyy-MM-dd  HH:mm:ss  z", Locale.US).format(Date(st.startedAt))
    val elapsed = (st.endedAt - st.startedAt).coerceAtLeast(0) / 1000
    val bmp = Bitmap.createBitmap(WIDTH, HEAD, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { fontFeatureSettings = "tnum" }
    fun speed(mb: Double?) = mb?.let { String.format(Locale.US, if (mbps) "%.1f" else "%.2f", if (mbps) it*8 else it) } ?: "—"
    fun box(x: Int, y: Int, w: Int, h: Int, color: Int) {
        paint.color = color
        canvas.drawRect(x.toFloat(), y.toFloat(), (x+w).toFloat(), (y+h).toFloat(), paint)
    }
    fun text(s: String, x: Int, y: Int, size: Int, color: Int = ink, bold: Boolean = false,
             left: Boolean = false, width: Int = WIDTH) {
        paint.color = color
        paint.textSize = size.toFloat()
        paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        paint.textAlign = if (left) Paint.Align.LEFT else Paint.Align.CENTER
        val label = TextUtils.ellipsize(s, paint, width.toFloat(), TextUtils.TruncateAt.END)
        canvas.drawText(label.toString(), x.toFloat(), y.toFloat(), paint)
    }
    fun heat(x: Int, ratio: Double) {
        val v = ratio.coerceIn(0.0, 1.0)
        box(x, 0, 165, ROW, Color.rgb((232-128*v).toInt(), (249-22*v).toInt(), (245-26*v).toInt()))
    }
    val pixels = IntArray(WIDTH)
    try {
        writePng(output, WIDTH, HEAD + ROW*entries.size + FOOT) { emit ->
            fun strip(height: Int) {
                repeat(height) { y ->
                    bmp.getPixels(pixels, 0, WIDTH, 0, y, WIDTH, 1)
                    emit(pixels)
                }
            }
            canvas.drawColor(Color.WHITE)
            text("节点测速报告", 32, 68, 48, bold = true, left = true)
            text("Clash Stream Bench   /   v${BuildConfig.VERSION_NAME}", 360, 66, 29, blue, true, true)
            text(date, 1530, 65, 28, gray)
            val ok = readings.count { it.avgMBs != null }
            val dual = readings.count { it.primary != null && it.secondary != null }
            val mode = if (st.plan.crossCheck) "双源有效  $dual" else "单源测试"
            text("下载成功  $ok / ${entries.size}      ·      $mode      ·      $sort      ·      速度  $unit      ·      延迟  ms", 34, 119, 28, gray, left = true)
            box(0, 148, WIDTH, 62, paper)
            text("序号", 50, 189, 26)
            text("节点 / 协议", 108, 189, 26, left = true)
            listOf(502 to "探测", 625 to "TLS", 755 to "HTTPS", 908 to "均速", 1073 to "峰值",
                1258 to "源 A / B", 1490 to "每秒速率", 1710 to "模拟卡顿").forEach { (x, title) -> text(title, x, 189, 26) }
            strip(HEAD)
            entries.forEachIndexed { rank, (idx, result) ->
                val dl = readings[rank]
                val node = st.nodes[idx].meta
                val lat = result.latency
                canvas.drawColor(Color.WHITE)
                text((rank+1).toString(), 50, 58, 29, gray)
                text(reportName(node.name, idx, anonymous), 108, 40, 31, bold = true, left = true, width = 320)
                val phase = if (dl.avgMBs == null) dl.label else if (dl.sustained) "持续" else "快测"
                text("${node.proto.uppercase(Locale.ROOT)}   ·   $phase", 108, 76, 23, gray, left = true, width = 320)
                text(lat?.let { "${it.okCount}/${it.attempts}" } ?: "—", 502, 58, 29, if (lat?.okCount == 0) warn else gray)
                text(lat?.medTls?.toString() ?: "—", 625, 58, 30)
                text(lat?.medTtfb?.toString() ?: "—", 755, 58, 30)
                dl.avgMBs?.let { heat(825, it / maxSpeed) }
                dl.peak?.let { if (peak > 0) heat(990, it.toDouble() / peak) }
                text(speed(dl.avgMBs), 908, 59, 32, bold = true, width = 158)
                text(speed(dl.peak?.div(1e6)), 1073, 59, 32, width = 158)
                text("${speed(dl.primary?.avgMBs)} / ${speed(dl.secondary?.avgMBs)}", 1258, 40, 25, width = 198)
                text(dl.label, 1258, 75, 22, if (dl.label == "源间差异大") warn else gray)
                if (dl.chart.isEmpty()) {
                    text(if (dl.avgMBs == null) "—" else "不足 1 秒", 1490, 56, 24, gray)
                } else {
                    val w = 224 / seconds
                    box(1378, 76, 224, 2, line)
                    dl.chart.forEachIndexed { i, bytes ->
                        val h = (bytes * 59 / peak.coerceAtLeast(1L)).toInt().coerceAtLeast(3)
                        box(1378+i*w, 76-h, w-3, h, if (bytes == 0L) warn else teal)
                    }
                }
                val hls = result.video
                val sim = result.sim
                val video = when {
                    hls == null -> "未测"
                    !hls.finished || sim == null -> "未完成"
                    !sim.started -> "未开播"
                    else -> Format.sec1(sim.stallSec)
                }
                text(video, 1710, if (hls == null) 57 else 40, 26, if ((sim?.stallSec ?: 0.0)>0) warn else gray)
                if (hls != null) {
                    text(if (hls.variantBw > 0) Format.mbpsFromBytesPerSec(hls.variantBw/8.0) else "码率未知", 1710, 74, 21, gray)
                }
                box(0, ROW-1, WIDTH, 1, line)
                strip(ROW)
            }
            canvas.drawColor(paper)
            text("${st.runNetwork.ifEmpty { "网络未知" }}     ·     测试用量  ${Format.bytes(st.totalBytes)}     ·     本轮耗时  $elapsed 秒     ·     ${if (anonymous) "节点名已隐藏" else "按原名显示，敏感内容已过滤"}", 34, 43, 26, bold = true, left = true)
            text("探测为成功次数 / 请求次数，HTTPS 为首字节时间。均速取有效源平均值，峰值取单源最高完整秒速率。", 34, 84, 24, gray, left = true)
            text("逐秒柱形图按相同刻度显示有效源均值，红线表示停顿。破折号表示缺少有效数据。仅反映本轮网络及测试源表现。", 34, 120, 24, gray, left = true)
            strip(FOOT)
        }
    } finally {
        bmp.recycle()
    }
}
