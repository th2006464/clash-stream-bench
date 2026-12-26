package com.csbench.app.bench

import com.csbench.app.data.*
import java.net.URI
import java.util.Locale

enum class Selection { ALL, INVERT, CLEAR }

fun filterNodes(nodes: List<NodeUi>, query: String, selectedOnly: Boolean, hideAnnouncements: Boolean): List<NodeUi> {
    val terms = query.trim().split(Regex("\\s+"))
    return nodes.filter { node ->
        node.meta.supported && (!selectedOnly || node.selected) && (!hideAnnouncements || !node.announcement) &&
            terms.all { node.meta.name.contains(it, true) || node.meta.proto.contains(it, true) }
    }
}

fun selectVisible(nodes: List<NodeUi>, ids: Set<Int>, action: Selection) = nodes.map { node ->
    if (node.meta.index !in ids || !node.meta.supported) node else node.copy(selected = when (action) {
        Selection.ALL -> true
        Selection.INVERT -> !node.selected
        Selection.CLEAR -> false
    })
}

fun sourceHost(url: String): String? = runCatching {
    val u = URI(url.trim())
    require(u.scheme.equals("https", true) && u.userInfo == null)
    u.host?.trimEnd('.')?.lowercase(Locale.ROOT)
}.getOrNull()

fun sources(first: String, second: String, crossCheck: Boolean) =
    if (crossCheck && sourceHost(second) != null && sourceHost(second) != sourceHost(first)) listOf(first, second)
    else listOf(first)

fun combineLatency(results: List<LatencyResult>): LatencyResult {
    val all = results.flatMapIndexed { index, result ->
        result.samples.map { it.copy(source = if (index == 0) "A" else "B") }
    }
    return LatencyResult(all.size, all.count { it.ok }, all)
}

/** 同一阶段按有效源等权平均。未完成的峰值窗口和失败请求都不参与。 */
data class Comparison(val a: DownloadResult?, val b: DownloadResult?, val sustained: Boolean, val dual: Boolean) {
    private fun eligible(d: DownloadResult?) = d?.takeIf { it.avgMBs != null && (!sustained || !it.tooShort) }
    val primary = eligible(a)
    val secondary = eligible(b)
    private val valid = listOfNotNull(primary, secondary)
    private val speeds = valid.mapNotNull { it.avgMBs }
    val avgMBs = speeds.takeIf { it.isNotEmpty() }?.average()
    val peak = valid.mapNotNull { it.peakBytesPerSec }.maxOrNull()
    val chart = List(valid.maxOfOrNull { it.perSecond.size } ?: 0) { i ->
        valid.mapNotNull { it.perSecond.getOrNull(i) }.average().toLong()
    }
    val label: String get() = when {
        valid.isEmpty() -> if (a == null && b == null) "未测" else "无有效样本"
        !dual -> "单源"
        valid.size == 1 -> if (primary != null) "仅 A 有效" else "仅 B 有效"
        speeds.max() >= 2 * speeds.min() -> "源间差异大"
        else -> "双源有效"
    }
}

val NodeResults.quickCheck get() = Comparison(quick, quickB, false, dual)
val NodeResults.reading: Comparison get() {
    val long = Comparison(sustain, sustainB, true, dual)
    return if (long.avgMBs != null || (quick == null && quickB == null)) long else quickCheck
}
