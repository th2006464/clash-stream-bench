@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.csbench.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.csbench.app.bench.BenchViewModel
import com.csbench.app.bench.Format
import com.csbench.app.bench.sourceHost
import com.csbench.app.data.Stage
import com.csbench.app.ui.components.KeyReading
import com.csbench.app.ui.components.RowKV
import com.csbench.app.ui.components.SectionCard
import com.csbench.app.ui.components.SecondaryButton
import com.csbench.app.ui.components.SpeedSparkline
import com.csbench.app.ui.theme.csColors
import java.util.Locale

/** 节点详情：分别标记实测与模拟结果，展示 TLS、首字节、峰值与每片耗时。 */
@Composable
fun DetailScreen(
    vm: BenchViewModel,
    idx: Int,
    onBack: () -> Unit,
) {
    val st by vm.state.collectAsState()
    val node = st.nodes.getOrNull(idx)
    val res = st.results[idx]
    val config = st.runSources ?: st.settings
    val c = csColors()

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Column(Modifier.padding(vertical = 12.dp)) {
                Text(
                    node?.meta?.name ?: "#$idx",
                    style = MaterialTheme.typography.displaySmall,
                )
                Text(
                    "${node?.meta?.proto ?: ""} · 实测读数与模拟结果分列",
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.textSecondary,
                )
            }
        }

        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            // 延迟
            item {
                SectionCard {
                    Text("连通与延迟（实测）", style = MaterialTheme.typography.headlineMedium)
                    val lat = res?.latency
                    if (lat == null) {
                        Text("未测", style = MaterialTheme.typography.bodyLarge, color = c.textSecondary)
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            KeyReading(Format.pct(lat.availability), "探测成功率 ${lat.okCount}/${lat.attempts}")
                            KeyReading(Format.ms(lat.medTls), "TLS 握手中位")
                            KeyReading(Format.ms(lat.medTtfb), "HTTPS 首字节中位")
                        }
                        Text("A · ${sourceHost(config.latencyUrl)}", style = MaterialTheme.typography.bodyMedium)
                        if (lat.samples.any { it.source == "B" }) Text("B · ${sourceHost(config.latencyB)}", style = MaterialTheme.typography.bodyMedium)
                        lat.samples.forEachIndexed { i, s ->
                            Text(
                                buildString {
                                    append("${s.source} · 第 ${i + 1} 次 ")
                                    append(
                                        if (s.ok) "成功 · TLS ${s.tlsMs ?: "—"} ms · 首字节 ${s.ttfb ?: "—"} ms · HTTP ${s.status}"
                                        else "失败${s.status?.let { " · HTTP $it" } ?: ""}${s.err?.let { " · $it" } ?: ""}",
                                    )
                                },
                                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                color = c.textSecondary,
                            )
                        }
                        Text(
                            "探测成功率只反映对测试站的访问。TLS 与首字节时间有重叠，不能相加。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = c.textSecondary,
                        )
                        SecondaryButton("重测延迟", onClick = { vm.retryNodeStage(idx, Stage.LATENCY) })
                    }
                }
            }

            // 下载
            item {
                SectionCard {
                    Text("下载（实测 · 单连接）", style = MaterialTheme.typography.headlineMedium)
                    DownloadBlock("快测 A · ${sourceHost(config.downloadUrl)}", res?.quick, 0, vm, idx, Stage.QUICK)
                    if (res?.dual == true) DownloadBlock("快测 B · ${sourceHost(config.downloadB)}", res.quickB, 0, vm, idx, Stage.QUICK, false)
                    DownloadBlock(
                        "持续 A · ${sourceHost(config.downloadUrl)}",
                        res?.sustain, 1_000, vm, idx, Stage.SUSTAIN,
                    )
                    if (res?.dual == true) DownloadBlock("持续 B · ${sourceHost(config.downloadB)}", res.sustainB, 1_000, vm, idx, Stage.SUSTAIN, false)
                }
            }

            // 视频
            item {
                SectionCard {
                    Text("视频复测（实测）", style = MaterialTheme.typography.headlineMedium)
                    val h = res?.video
                    if (h == null) {
                        Text("未测", style = MaterialTheme.typography.bodyLarge, color = c.textSecondary)
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            KeyReading(
                                h.segThroughputMbps?.let { String.format(Locale.US, "%.1f Mbps", it) } ?: "—",
                                "分片有效吞吐（实测）",
                            )
                            KeyReading(Format.bytes(h.bytesTotal), "共 ${h.segments.size} 片 / ${Format.sec1(h.mediaSec)}媒体")
                        }
                        RowKV("清单读取", Format.ms(h.manifestMs))
                        if (h.variantBw > 0) RowKV("选定变体标称", "${h.variantBw / 1000} kbps")
                        h.segments.forEachIndexed { i, s ->
                            Text(
                                buildString {
                                    append("第 ${i + 1} 片：")
                                    append("${String.format(Locale.US, "%.1f", s.extinfSec)} 秒媒体 · ")
                                    if (s.ok) {
                                        append("下载 ${String.format(Locale.US, "%.2f", s.dlSec)} 秒 · ${Format.bytes(s.bytes)}")
                                        val ratio = if (s.extinfSec > 0) s.dlSec / s.extinfSec else 0.0
                                        append(" · 耗时/时长 ${String.format(Locale.US, "%.2f", ratio)}")
                                    } else {
                                        append("失败${s.status.takeIf { it > 0 }?.let { " · HTTP $it" } ?: ""}${s.err?.let { " · $it" } ?: ""}")
                                    }
                                },
                                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                                color = c.textSecondary,
                            )
                        }
                        h.aborted?.let {
                            Text("未完成：$it", style = MaterialTheme.typography.bodyLarge, color = c.warn)
                        }
                    }
                    SecondaryButton("测试视频 · 目标 ${config.videoBitrateLabel}", onClick = { vm.retryNodeStage(idx, Stage.VIDEO) })
                }
            }

            // 模拟
            item {
                SectionCard {
                    Text("缓冲模拟（模拟值）", style = MaterialTheme.typography.headlineMedium)
                    val sim = res?.sim
                    if (sim == null) {
                        Text(if (res?.video == null) "未测" else "样片未完成，无法估算卡顿", style = MaterialTheme.typography.bodyLarge, color = c.textSecondary)
                    } else {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            KeyReading(Format.sec1(sim.startupWaitSec), "模拟开播等待")
                            KeyReading(
                                String.format(Locale.US, "%.1f 秒 / %d 次", sim.stallSec, sim.stallCount),
                                "模拟卡顿",
                                valueColor = if (sim.stallSec > 0) c.warn else null,
                            )
                            KeyReading(Format.ratioPct(sim.stallRatio), "卡顿占比")
                        }
                        Text(
                            "按 1 倍速推进、缓冲 4 秒后开播、高水位 10 秒暂停拉取的模型推算。短片结果只代表本次路径和素材。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = c.textSecondary,
                        )
                    }
                }
            }

            item { androidx.compose.foundation.layout.Spacer(Modifier.height(32.dp)) }
        }
    }
}

@Composable
private fun DownloadBlock(
    title: String,
    d: com.csbench.app.data.DownloadResult?,
    warmupMs: Long,
    vm: BenchViewModel,
    idx: Int,
    stage: Stage,
    showAction: Boolean = true,
) {
    val c = csColors()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        when {
            d == null -> if (!showAction) Text("未测") else SecondaryButton("补测${stage.label}", onClick = { vm.retryNodeStage(idx, stage) })
            d.invalid != null || d.err != null || d.cancelled -> {
                Text(d.invalid ?: d.err ?: "已停止", style = MaterialTheme.typography.bodyLarge, color = c.warn)
                if (showAction) SecondaryButton("重试", onClick = { vm.retryNodeStage(idx, stage) })
            }
            else -> DownloadReadings(d, warmupMs, vm, idx, stage, showAction)
        }
    }
}

@Composable
private fun DownloadReadings(
    d: com.csbench.app.data.DownloadResult,
    warmupMs: Long,
    vm: BenchViewModel,
    idx: Int,
    stage: Stage,
    showAction: Boolean = true,
) {
    val c = csColors()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        KeyReading(
            Format.speed(d.avgMBs?.times(1_000_000.0), vm.state.value.settings.unitMbps),
            "平均速度",
        )
        KeyReading(
            Format.speed(d.peakBytesPerSec?.toDouble(), vm.state.value.settings.unitMbps),
            "峰值（完整窗口）",
        )
        KeyReading(Format.bytes(d.windowBytes), "有效窗口字节")
    }
    RowKV("首字节", Format.ms(d.firstByteMs))
    RowKV("有效窗口时长", String.format(Locale.US, "%.2f 秒", d.windowElapsedMs / 1000.0))
    if (warmupMs > 0) RowKV("预热丢弃", "${Format.bytes(d.warmupBytes)}（计入流量）")
    if (warmupMs > 0 && d.tooShort) {
        Text(
            "样本太短：预热后不足 3 个完整窗口，不参加持续下载排名",
            style = MaterialTheme.typography.bodyLarge,
            color = c.warn,
        )
    }
    val max = (d.perSecond.maxOrNull() ?: 1L).coerceAtLeast(1L)
    SpeedSparkline(perSecond = d.perSecond, maxY = max, modifier = Modifier.fillMaxWidth().height(48.dp))
    val inMbps = vm.state.value.settings.unitMbps
    Text(
        if (d.perSecond.isEmpty()) "不足 1 秒，无完整的逐秒样本"
        else "逐秒（${if (inMbps) "Mbps" else "MB/s"}） " + d.perSecond.joinToString(" ") {
            String.format(Locale.US, "%.1f", it * (if (inMbps) 8.0 else 1.0) / 1_000_000.0)
        },
        style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
        color = c.textSecondary,
    )
    if (showAction) SecondaryButton("重测本阶段", onClick = { vm.retryNodeStage(idx, stage) })
}
