package com.csbench.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.csbench.app.bench.BenchViewModel
import com.csbench.app.bench.Format
import com.csbench.app.bench.Phase
import com.csbench.app.bench.reading
import com.csbench.app.bench.sources
import com.csbench.app.data.NodeResults
import com.csbench.app.ui.components.PrimaryButton
import com.csbench.app.ui.components.RowKV
import com.csbench.app.ui.components.SectionCard
import com.csbench.app.ui.components.SpeedSparkline
import com.csbench.app.ui.components.WarnTextButton
import com.csbench.app.ui.theme.csColors
import java.util.Locale

private enum class SortMode(val label: String) {
    SUB("订阅顺序"),
    DOWNLOAD("按下载"),
    VIDEO("按视频体验"),
}

/** 进度 + 结果列表 + 候选选择 + 暂停闸门。 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun RunScreen(
    vm: BenchViewModel,
    onOpenDetail: (Int) -> Unit,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit,
) {
    val st by vm.state.collectAsState()
    var sort by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(SortMode.SUB) }
    val phase = st.phase
    val active = phase is Phase.Running || phase is Phase.Paused
    val order = if (active) SortMode.SUB else sort
    val entries = remember(st.results, order) { sortedEntries(st, order) }
    val commonMax = remember(entries) {
        entries.maxOfOrNull { (_, r) -> r.reading.peak ?: 0L } ?: 0L
    }
    val seconds = remember(entries) { entries.maxOfOrNull { it.second.reading.chart.size } ?: 0 }
    val fastest = remember(entries) { entries.maxOfOrNull { it.second.reading.avgMBs ?: 0.0 } ?: 0.0 }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (phase is Phase.Finished) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回选择节点")
                }
            }
            Text(
                when (phase) {
                    is Phase.Running -> "测速中"
                    is Phase.Paused -> "已暂停"
                    is Phase.ChooseNext -> "选择复测节点"
                    else -> "测速结果"
                },
                style = MaterialTheme.typography.displaySmall,
                modifier = Modifier.weight(1f),
            )
            if (active) WarnTextButton("停止测试", onClick = vm::stopRun)
            if (phase is Phase.Finished) {
                IconButton(onClick = onOpenSettings) {
                    Icon(Icons.Default.Settings, contentDescription = "设置")
                }
            }
        }
        if (phase is Phase.ChooseNext) {
            ChooseNextCard(vm, phase)
        } else LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = 16.dp, end = 16.dp, bottom = 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                when (phase) {
                    is Phase.Running -> RunningCard(vm, phase)
                    is Phase.Paused -> PausedCard(vm, phase)
                    is Phase.Finished -> FinishedCard(vm, phase)
                    else -> Unit
                }
            }
            if (entries.isNotEmpty() && !active) {
                item { ReportButton(st, entries, sort.label) }
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SortMode.entries.forEach { m ->
                            FilterChip(selected = sort == m, onClick = { sort = m }, label = { Text(m.label) })
                        }
                    }
                }
            }
            itemsIndexed(entries, key = { _, (idx, _) -> idx }) { _, (idx, res) ->
                ResultRow(vm, idx, st.nodes.getOrNull(idx)?.meta?.name ?: "#$idx", res, commonMax, seconds, fastest, onOpenDetail)
            }
        }
    }
}

@Composable
private fun RunningCard(vm: BenchViewModel, p: Phase.Running) {
    val st = vm.state.value
    SectionCard {
        RowKV(p.stage.label, "${p.done} / ${p.total} 已完成", valueWeight = true)
        LinearProgressIndicator(
            progress = { if (p.total == 0) 0f else p.done.toFloat() / p.total },
            modifier = Modifier.fillMaxWidth(),
        )
        Text(p.currentName.ifEmpty { "并行探测中" }, style = MaterialTheme.typography.headlineMedium)
        p.live?.let { l ->
            RowKV(l.phase, Format.bytes(l.bytes))
            if (l.bps > 0) RowKV("平均速度", Format.speed(l.bps.toDouble(), st.settings.unitMbps))
        }
        RowKV("本轮用量", "${Format.bytes(st.totalBytes + (p.live?.bytes ?: 0))} / ${st.settings.budgetMb} MB")
    }
}

@Composable
private fun PausedCard(vm: BenchViewModel, p: Phase.Paused) {
    val st = vm.state.value
    SectionCard {
        Text(p.reason, style = MaterialTheme.typography.bodyLarge)
        RowKV("网络", st.netName.ifEmpty { "未连接" })
        if (st.vpnActive) Text("已有 VPN，可能与所选节点叠加。", color = csColors().warn)
        if (st.metered) Text("当前是计费网络，继续将消耗流量。", color = csColors().warn)
        RowKV("本轮用量", "${Format.bytes(st.totalBytes)} / ${st.settings.budgetMb} MB")
        PrimaryButton("继续", modifier = Modifier.fillMaxWidth(), onClick = vm::resumeRun)
    }
}

@Composable
private fun ChooseNextCard(vm: BenchViewModel, p: Phase.ChooseNext) {
    val st by vm.state.collectAsState()
    var sustain by remember(p) { mutableStateOf(p.sustainDefault.toSet()) }
    var video by remember(p) { mutableStateOf(p.videoDefault.toSet()) }
    val candidates = vm.rankedByQuick()
    val config = st.runSources ?: st.settings
    val perNode = 64 * sources(config.downloadUrl, config.downloadB, st.plan.crossCheck).size
    val amount = sustain.size * perNode + video.size * 80
    val left = (st.budgetBytes - st.totalBytes).coerceAtLeast(0)
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            SectionCard {
                RowKV("本轮剩余", Format.bytes(left))
                if (amount * 1_000_000L > left) {
                    Text("所选项目最多需要 $amount MB，预算用尽将提前停止。", color = csColors().warn)
                }
                PrimaryButton(
                    "开始复测 · 最多 ${Format.bytes(minOf(amount * 1_000_000L, left))}",
                    modifier = Modifier.fillMaxWidth(),
                    enabled = amount > 0 && left > 0,
                    onClick = { vm.continueStages(sustain, video) },
                )
                TextButton(onClick = vm::finishSelection, modifier = Modifier.fillMaxWidth()) { Text("仅查看快测结果") }
            }
        }
        if (st.plan.runSustained) {
            item { Text("持续下载 · 每节点最多 $perNode MB", style = MaterialTheme.typography.bodyLarge) }
            itemsIndexed(candidates, key = { _, idx -> "download$idx" }) { _, idx ->
                CandidateRow(vm, idx, idx in sustain) { sustain = if (it) sustain + idx else sustain - idx }
            }
        }
        if (st.plan.runVideo) {
            item { Text("视频复测 · 目标 ${st.settings.videoBitrateLabel} · 每节点最多 80 MB", style = MaterialTheme.typography.bodyLarge) }
            itemsIndexed(candidates, key = { _, idx -> "video$idx" }) { _, idx ->
                CandidateRow(vm, idx, idx in video) { video = if (it) video + idx else video - idx }
            }
        }
    }
}

@Composable
private fun CandidateRow(vm: BenchViewModel, idx: Int, checked: Boolean, onCheck: (Boolean) -> Unit) {
    val st = vm.state.value
    SectionCard {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Checkbox, onValueChange = onCheck),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = checked, onCheckedChange = null, modifier = Modifier.padding(end = 12.dp))
            Column {
                Text(st.nodes[idx].meta.name, style = MaterialTheme.typography.bodyLarge)
                Text(speedLabel(st.results.getValue(idx), vm), color = csColors().textSecondary)
            }
        }
    }
}

@Composable
private fun FinishedCard(vm: BenchViewModel, p: Phase.Finished) {
    SectionCard {
        Text(if (p.summary == null) "本轮完成" else "本轮概览", style = MaterialTheme.typography.headlineMedium)
        p.summary?.let {
            Text(it, style = MaterialTheme.typography.bodyLarge, color = csColors().textSecondary)
        }
        val st = vm.state.value
        val readings = remember(st.results) { st.results.values.map { it.reading } }
        val success = readings.count { it.avgMBs != null }
        val both = readings.count { it.primary != null && it.secondary != null }
        RowKV("下载成功", "$success / ${st.results.size} 个节点")
        if (st.plan.crossCheck) {
            RowKV("双源有效", "$both 个节点")
            val a = readings.count { it.primary != null }
            val b = readings.count { it.secondary != null }
            RowKV("下载有效", "A  $a 个  ·  B  $b 个")
            Text("均速取有效源平均值。较快源达到另一源的 2 倍时标注差异。", style = MaterialTheme.typography.bodyMedium, color = csColors().textSecondary)
        }
        if (st.results.values.any { it.latency?.okCount == 0 && it.reading.avgMBs != null }) {
            Text("部分节点的延迟探测失败，但实际下载成功。仍可点开节点测试视频。", color = csColors().textSecondary)
        }
        RowKV("本轮用量", Format.bytes(vm.state.value.totalBytes))
        RowKV("预算", "${vm.state.value.settings.budgetMb} MB")
    }
}

@Composable
private fun ResultRow(
    vm: BenchViewModel,
    idx: Int,
    name: String,
    res: com.csbench.app.data.NodeResults,
    commonMax: Long,
    seconds: Int,
    fastest: Double,
    onOpenDetail: (Int) -> Unit,
) {
    val c = csColors()
    val dl = res.reading
    SectionCard {
        Column(
            Modifier.fillMaxWidth()
                .clickable(enabled = vm.state.value.phase is Phase.Finished) { onOpenDetail(idx) },
        ) {
            val largeText = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.4f
            if (largeText) {
                Text(name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                Text(speedLabel(res, vm), style = MaterialTheme.typography.headlineMedium)
            } else Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    speedLabel(res, vm),
                    style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = "tnum"),
                )
            }
            if (dl.avgMBs != null && fastest > 0) {
                val ratio = (dl.avgMBs / fastest).toFloat().coerceIn(0f, 1f)
                Canvas(Modifier.fillMaxWidth().padding(vertical = 8.dp).height(5.dp)) {
                    drawRect(c.textSecondary.copy(alpha = .14f))
                    drawRect(c.accent, size = size.copy(width = size.width * ratio))
                }
            }
            Column(Modifier.fillMaxWidth()) {
                if (dl.chart.isNotEmpty()) SpeedSparkline(
                    perSecond = dl.chart,
                    maxY = commonMax,
                    slots = seconds,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (dl.avgMBs != null && dl.chart.isEmpty()) {
                    Text("不足 1 秒，暂无逐秒曲线", style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
                }
                Text(
                    videoLabel(res),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if ((res.sim?.stallSec ?: 0.0) > 0.0) c.warn else c.textSecondary,
                )
            }
            if (res.dual && dl.avgMBs != null) {
                val a = Format.speed(dl.primary?.avgMBs?.times(1e6), stUnit(vm))
                val b = Format.speed(dl.secondary?.avgMBs?.times(1e6), stUnit(vm))
                Text("A  $a   ·   B  $b   ·   ${dl.label}", style = MaterialTheme.typography.bodyMedium,
                    color = if (dl.label == "双源有效") c.textSecondary else c.warn)
            }
            val lat = res.latency
            val sub = buildString {
                if (lat != null) {
                    append("探测 ${lat.okCount}/${lat.attempts} · ${Format.pct(lat.availability)}")
                    lat.medTtfb?.let { append(" · TTFB $it ms") }
                }
                if (dl.avgMBs != null) append(if (dl.sustained) " · 持续下载" else " · 快测")
                if (res.video?.aborted != null) append(" · ${res.video.aborted}")
                else if (res.sim != null && res.video != null && !res.video.finished) append(" · 视频未完成")
                if (!dl.sustained && listOfNotNull(res.sustain, res.sustainB).any { it.avgMBs != null && it.tooShort }) append(" · 持续样本不足")
                if (dl.avgMBs == null && res.quick != null) append(" · ${res.quick.err ?: res.quick.invalid ?: "快测无有效数据"}")
                if (lat != null && lat.okCount == 0) {
                    val reason = lat.samples.firstOrNull()?.err ?: "延迟探测失败"
                    if (dl.avgMBs != null) append(" · 探测失败但下载可用")
                    else if (reason != res.quick?.err) append(" · $reason")
                }
            }
            if (sub.isNotEmpty()) {
                Text(sub, style = MaterialTheme.typography.bodyMedium, color = c.textSecondary)
            }
        }
    }
}

private fun stUnit(vm: BenchViewModel): Boolean = vm.state.value.settings.unitMbps

private fun speedLabel(res: com.csbench.app.data.NodeResults, vm: BenchViewModel): String {
    val mbps = stUnit(vm)
    val d = res.reading
    return Format.speed(d.avgMBs?.times(1_000_000.0), mbps)
}

private fun videoLabel(res: com.csbench.app.data.NodeResults): String {
    val h = res.video ?: return "视频未测"
    val sim = res.sim ?: return "视频未完成"
    if (!h.finished) return "视频未完成"
    val bitrate = if (h.variantBw > 0) String.format(Locale.US,"%.1f Mbps · ", h.variantBw / 1e6) else ""
    return when {
        !sim.started -> "未开播"
        else -> bitrate + String.format(Locale.US, "模拟卡顿 %.1f 秒", sim.stallSec)
    }
}

/** 排序：订阅顺序 / 按下载均速 / 视频体验（卡顿↑，等待↑，均速↓）。未完成分组在后。 */
private fun sortedEntries(
    st: com.csbench.app.bench.BenchUiState,
    sort: SortMode,
): List<Pair<Int, com.csbench.app.data.NodeResults>> {
    val all = st.results.entries
        .filter { st.nodes.getOrNull(it.key)?.meta?.supported == true }
        .map { it.key to it.value }
    return when (sort) {
        SortMode.SUB -> all.sortedBy { it.first }
        SortMode.DOWNLOAD -> all.sortedByDescending { it.second.reading.avgMBs ?: -1.0 }
        SortMode.VIDEO -> {
            val (done, rest) = all.partition { it.second.sim?.started == true && it.second.video?.finished == true }
            val sortedDone = done.sortedWith(
                compareBy<Pair<Int, com.csbench.app.data.NodeResults>> { it.second.sim!!.stallSec }
                    .thenBy { it.second.sim!!.startupWaitSec ?: Double.MAX_VALUE }
                    .thenByDescending { it.second.reading.avgMBs ?: -1.0 },
            )
            sortedDone + rest.sortedBy { it.first }
        }
    }
}
