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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.csbench.app.bench.BenchViewModel
import com.csbench.app.bench.Format
import com.csbench.app.bench.RunPlan
import com.csbench.app.ui.components.PrimaryButton
import com.csbench.app.ui.components.RowKV
import com.csbench.app.ui.components.SectionCard
import com.csbench.app.ui.theme.csColors

/** 导入后：节点选择与模式。开始前显示已选数量、网络、档位和预计流量。 */
@Composable
fun SelectScreen(
    vm: BenchViewModel,
    onBack: () -> Unit,
    onStarted: () -> Unit,
) {
    val st by vm.state.collectAsState()
    val testable = st.nodes.filter { it.meta.supported }
    val skipped = st.nodes.filter { !it.meta.supported }
    val selectedCount = st.selectedTestable.size

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Text(
                "选择节点",
                style = MaterialTheme.typography.displaySmall,
                modifier = Modifier.padding(vertical = 16.dp),
            )
        }

        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            item {
                SectionCard {
                    Text("订阅概览", style = MaterialTheme.typography.headlineMedium)
                    RowKV("节点总数", "${st.nodes.size}", valueWeight = true)
                    RowKV("可测节点", "$selectedCount 已选 / ${testable.size} 可测")
                    if (skipped.isNotEmpty()) {
                        RowKV("跳过", "${skipped.size} 个（协议未验收或地址无效）")
                        Text(
                            "首个原因：${skipped.first().meta.reason}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = csColors().textSecondary,
                        )
                    }
                }
            }

            item {
                SectionCard {
                    Text("测试模式", style = MaterialTheme.typography.headlineMedium)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("持续下载", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "快测前 3 名各测 9 秒（预热 1 秒丢弃），约 192 MB",
                                style = MaterialTheme.typography.bodyMedium,
                                color = csColors().textSecondary,
                            )
                        }
                        Switch(
                            checked = st.plan.runSustained,
                            onCheckedChange = { vm.setPlan(st.plan.copy(runSustained = it)) },
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("视频复测", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "默认 2 个候选下载同一档 30 秒 HLS 样片",
                                style = MaterialTheme.typography.bodyMedium,
                                color = csColors().textSecondary,
                            )
                        }
                        Switch(
                            checked = st.plan.runVideo,
                            onCheckedChange = { vm.setPlan(st.plan.copy(runVideo = it)) },
                        )
                    }
                    if (st.plan.runVideo) {
                        Text("目标码率", style = MaterialTheme.typography.bodyLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(5_000, 10_000, 20_000).forEach { kbps ->
                                FilterChip(
                                    selected = st.settings.videoBitrateKbps == kbps,
                                    onClick = {
                                        vm.updateSettings { it.copy(videoBitrateKbps = kbps) }
                                    },
                                    label = { Text("${kbps / 1000} Mbps") },
                                )
                            }
                        }
                    }
                    RowKV("网络", st.netName.ifEmpty { "未知" })
                    RowKV("流量预算", "${st.settings.budgetMb} MB（设置中可调）")
                    if (st.vpnActive) {
                        Text(
                            "检测到已有 VPN，可能与代理叠加，开始前请确认",
                            style = MaterialTheme.typography.bodyMedium,
                            color = csColors().warn,
                        )
                    }
                    if (st.metered) {
                        Text(
                            "当前是计费网络，大流量阶段开始前会再次确认",
                            style = MaterialTheme.typography.bodyMedium,
                            color = csColors().textSecondary,
                        )
                    }
                }
            }

            item {
                Text(
                    "节点（${selectedCount}/${testable.size} 已选）",
                    style = MaterialTheme.typography.headlineMedium,
                )
            }

            itemsIndexed(testable, key = { _, n -> n.meta.index }) { _, n ->
                SectionCard {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { vm.toggleNode(n.meta.index) }
                            .semantics {
                                contentDescription = "${n.meta.name}，${n.meta.proto}，" +
                                    if (n.selected) "已选择" else "未选择"
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = n.selected,
                            onCheckedChange = { vm.toggleNode(n.meta.index) },
                        )
                        Column(Modifier.weight(1f)) {
                            Text(
                                n.meta.name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    n.meta.proto,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = csColors().accent,
                                )
                                if (n.announcement) {
                                    Text(
                                        "疑似公告，默认不测",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = csColors().textSecondary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (skipped.isNotEmpty()) {
                item { Text("跳过的节点", style = MaterialTheme.typography.headlineMedium) }
                itemsIndexed(skipped, key = { _, n -> n.meta.index }) { _, n ->
                    SectionCard {
                        Text(n.meta.name, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            n.meta.reason,
                            style = MaterialTheme.typography.bodyMedium,
                            color = csColors().textSecondary,
                        )
                    }
                }
            }

            item {
                PrimaryButton(
                    if (st.plan.runSustained || st.plan.runVideo) "开始快测（后续可选下载/视频）" else "开始快测",
                    enabled = selectedCount > 0,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        vm.startQuickRun()
                        onStarted()
                    },
                )
                Spacer(Modifier.height(32.dp))
            }
        }
    }
}
