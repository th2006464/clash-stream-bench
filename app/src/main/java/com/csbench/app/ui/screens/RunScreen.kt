package com.csbench.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import com.csbench.app.bench.LiveInfo
import com.csbench.app.bench.Phase
import com.csbench.app.data.Stage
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
@Composable
fun RunScreen(
    vm: BenchViewModel,
    onOpenDetail: (Int) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val st by vm.state.collectAsState()
    var sort by remember { mutableStateOf(SortMode.SUB) }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    when (val p = st.phase) {
                        is Phase.Running -> "${p.stage.label} · ${p.done}/${p.total}"
                        else -> "测速结果"
                    },
                    style = MaterialTheme.typography.displaySmall,
                    modifier = Modifier.padding(vertical = 16.dp),
                )
                androidx.compose.material3.TextButton(onClick = onOpenSettings) {
                    Text("设置")
                }
            }

            when (val p = st.phase) {
                is Phase.Running -> RunningCard(vm, p)
                is Phase.Paused -> PausedCard(vm, p)
                is Phase.ChooseNext -> ChooseNextCard(vm, p)
                is Phase.Finished -> FinishedCard(vm, p)
                else -> {}
            }
        }

        // 结果列表（进行中持续追加，位置稳定）
        val entries = remember(st.results, sort) { sortedEntries(st, sort) }
        if (entries.isNotEmpty()) {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SortMode.entries.forEach { m ->
                    FilterChip(
                        selected = sort == m,
                        onClick = { sort = m },
                        label = { Text(m.label) },
                    )
                }
            }
            val commonMax = entries.mapNotNull { (idx, _) ->
                st.results[idx]?.let { bestDownload(it.quick, it.sustain) }
            }.flatMap { it.perSecond }.maxOrNull() ?: 1L
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 16.dp, end = 16.dp, bottom = 32.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                itemsIndexed(entries, key = { _, (idx, _) -> idx }) { _, (idx, res) ->
                    ResultRow(vm, idx, st.nodes.getOrNull(idx)?.meta?.name ?: "#$idx", res, commonMax, onOpenDetail)
                }
            }
        } else {
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun RunningCard(vm: BenchViewModel, p: Phase.Running) {
    SectionCard {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(p.currentName.ifEmpty { "并行探测中" }, style = MaterialTheme.typography.headlineMedium)
            Text(
                p.live?.phase ?: "",
                style = MaterialTheme.typography.bodyMedium,
                color = csColors().textSecondary,
            )
        }
        LinearProgressIndicator(
            progress = { if (p.total == 0) 0f else p.done.toFloat() / p.total },
            modifier = Modifier.fillMaxWidth(),
        )
        p.live?.let { l ->
            if (l.bytes > 0 || l.bps > 0) {
                RowKV("已接收", Format.bytes(l.bytes))
                RowKV("当前速度", Format.speed(l.bps.toDouble(), stUnit(vm)))
            }
        }
        RowKV("本轮用量", Format.bytes(vm.state.value.totalBytes))
        WarnTextButton("停止测试", modifier = Modifier.fillMaxWidth(), onClick = { vm.stopRun() })
    }
}

@Composable
private fun PausedCard(vm: BenchViewModel, p: Phase.Paused) {
    SectionCard {
        Text("已暂停", style = MaterialTheme.typography.headlineMedium, color = csColors().warn)
        Text(p.reason, style = MaterialTheme.typography.bodyLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PrimaryButton("继续", onClick = { vm.resumeRun() })
            WarnTextButton("停止测试", onClick = { vm.stopRun() })
        }
    }
}

@Composable
private fun ChooseNextCard(vm: BenchViewModel, p: Phase.ChooseNext) {
    val st by vm.state.collectAsState()
    var sustain by remember { mutableStateOf(p.sustainDefault.toSet()) }
    var video by remember { mutableStateOf(p.videoDefault.toSet()) }
    val candidates = vm.rankedByQuick()

    SectionCard {
        Text("选择候选", style = MaterialTheme.typography.headlineMedium)
        Text(
            "持续下载默认前 3 名，视频复测默认 2 个。可自由增删。",
            style = MaterialTheme.typography.bodyMedium,
            color = csColors().textSecondary,
        )
        Text("持续下载（单连接 9 秒）", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        candidates.forEach { idx ->
            CandidateRow(st.nodes.getOrNull(idx)?.meta?.name ?: "#$idx", sustain.contains(idx)) {
                sustain = if (it) sustain + idx else sustain - idx
            }
        }
        Text("视频复测（${st.settings.videoBitrateLabel} · 30 秒样片）", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        candidates.forEach { idx ->
            CandidateRow(st.nodes.getOrNull(idx)?.meta?.name ?: "#$idx", video.contains(idx)) {
                video = if (it) video + idx else video - idx
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PrimaryButton(
                "开始下载与视频复测",
                enabled = sustain.isNotEmpty() || video.isNotEmpty(),
                onClick = { vm.continueStages(sustain, video) },
            )
            WarnTextButton("结束本轮", onClick = { vm.stopRun() })
        }
    }
}

@Composable
private fun CandidateRow(name: String, checked: Boolean, onCheck: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onCheck(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheck)
        Text(name, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun FinishedCard(vm: BenchViewModel, p: Phase.Finished) {
    SectionCard {
        Text("本轮完成", style = MaterialTheme.typography.headlineMedium)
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
            Modifier
                .fillMaxWidth()
                .clickable { onOpenDetail(idx) },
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
                if (res.video?.aborted != null) append(" · 视频未完成：${res.video!!.aborted}")
                else if (res.sim != null && res.video != null && !res.video.finished) append(" · 视频未完成")
                if (dl?.tooShort == true && res.sustain === dl) append(" · 样本太短")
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
    val sim = res.sim ?: return if (res.video == null) "" else "已测"
    return when {
        !sim.started -> "未开播"
        else -> String.format(Locale.US, "模拟卡顿 %.1f 秒", sim.stallSec)
    }
}

/** 首选持续下载的读数；否则用快测。 */
internal fun bestDownload(quick: DownloadResult?, sustain: DownloadResult?): DownloadResult? =
    sustain?.takeIf { it.perSecond.isNotEmpty() } ?: quick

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
            val (done, rest) = all.partition { it.second.sim != null && it.second.video?.aborted == null }
            val sortedDone = done.sortedWith(
                compareBy<Pair<Int, com.csbench.app.data.NodeResults>> { it.second.sim!!.stallSec }
                    .thenBy { it.second.sim!!.startupWaitSec ?: Double.MAX_VALUE }
                    .thenByDescending { bestDownload(it.second.quick, it.second.sustain)?.avgMBs ?: -1.0 },
            )
            sortedDone + rest.sortedBy { it.first }
        }
    }
}
