package com.csbench.app.ui.screens

import androidx.compose.foundation.clickable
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
import com.csbench.app.data.DownloadResult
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
        entries.maxOfOrNull { (_, r) -> bestDownload(r.quick, r.sustain)?.peakBytesPerSec ?: 0L } ?: 0L
    }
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
                item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SortMode.entries.forEach { m ->
                            FilterChip(selected = sort == m, onClick = { sort = m }, label = { Text(m.label) })
                        }
                    }
                }
            }
            itemsIndexed(entries, key = { _, (idx, _) -> idx }) { _, (idx, res) ->
                ResultRow(vm, idx, st.nodes.getOrNull(idx)?.meta?.name ?: "#$idx", res, commonMax, onOpenDetail)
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
    val amount = sustain.size * 64 + video.size * 80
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
            item { Text("持续下载 · 每节点最多 64 MB", style = MaterialTheme.typography.bodyLarge) }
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
    onOpenDetail: (Int) -> Unit,
) {
    val c = csColors()
    val dl = bestDownload(res.quick, res.sustain)
    SectionCard {
        Column(
            Modifier.fillMaxWidth()
                .clickable(enabled = vm.state.value.phase is Phase.Finished) { onOpenDetail(idx) },
        ) {
            Row(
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
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SpeedSparkline(
                    perSecond = dl?.perSecond ?: emptyList(),
                    maxY = commonMax,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    videoLabel(res),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if ((res.sim?.stallSec ?: 0.0) > 0.0) c.warn else c.textSecondary,
                )
            }
            // 次行摘要：可用性 / 未完成原因
            val lat = res.latency
            val sub = buildString {
                if (lat != null) {
                    append("可用性 ${Format.pct(lat.availability)}")
                    lat.medTtfb?.let { append(" · TTFB $it ms") }
                }
                if (dl != null) append(if (dl === res.sustain) " · 持续下载" else " · 快测")
                if (res.video?.aborted != null) append(" · ${res.video.aborted}")
                else if (res.sim != null && res.video != null && !res.video.finished) append(" · 视频未完成")
                if (res.sustain?.tooShort == true) append(" · 持续样本不足")
                if (dl == null && res.quick != null) append(" · 快测无有效数据")
                if (lat != null && lat.okCount == 0) append(" · 延迟全失败")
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
    val d = bestDownload(res.quick, res.sustain)
    return Format.speed(d?.avgMBs?.times(1_000_000.0), mbps)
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

/** 首选持续下载的读数；否则用快测。 */
internal fun bestDownload(quick: DownloadResult?, sustain: DownloadResult?): DownloadResult? =
    sustain?.takeIf { !it.tooShort && it.avgMBs != null } ?: quick?.takeIf { it.avgMBs != null }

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
        SortMode.DOWNLOAD -> all.sortedByDescending { bestDownload(it.second.quick, it.second.sustain)?.avgMBs ?: -1.0 }
        SortMode.VIDEO -> {
            val (done, rest) = all.partition { it.second.sim?.started == true && it.second.video?.finished == true }
            val sortedDone = done.sortedWith(
                compareBy<Pair<Int, com.csbench.app.data.NodeResults>> { it.second.sim!!.stallSec }
                    .thenBy { it.second.sim!!.startupWaitSec ?: Double.MAX_VALUE }
                    .thenByDescending { bestDownload(it.second.quick, it.second.sustain)?.avgMBs ?: -1.0 },
            )
            sortedDone + rest.sortedBy { it.first }
        }
    }
}
