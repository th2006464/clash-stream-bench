package com.csbench.app.ui.screens

import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import com.csbench.app.bench.filterNodes
import com.csbench.app.bench.Selection
import com.csbench.app.bench.sources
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
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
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

    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    val scope = rememberCoroutineScope()
    var filtering by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var onlySelected by rememberSaveable { mutableStateOf(false) }
    var hideNotices by rememberSaveable { mutableStateOf(false) }
    val matches = filterNodes(testable, query, onlySelected, hideNotices)
    val ids = matches.map { it.meta.index }.toSet()
    val count = sources(st.settings.downloadUrl, st.settings.downloadB, st.plan.crossCheck).size
    val estimate = selectedCount * 4 * count +
        (if (st.plan.runSustained) minOf(3, selectedCount) * 64 * count else 0) +
        (if (st.plan.runVideo) minOf(2, selectedCount) * 80 else 0)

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
                modifier = Modifier.weight(1f).padding(vertical = 12.dp),
            )
            TextButton(onClick = { filtering = !filtering; scope.launch { list.scrollToItem(0) } }) {
                Text(if (filtering) "完成" else "筛选")
            }
        }

        LazyColumn(
            Modifier.weight(1f),
            state = list,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                SectionCard {
                    if (filtering) {
                        OutlinedTextField(
                            value = query, onValueChange = { query = it },
                            label = { Text("搜索节点名称、地区或协议") },
                            modifier = Modifier.fillMaxWidth(), singleLine = true,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(onlySelected, { onlySelected = !onlySelected }, { Text("仅已选") })
                            FilterChip(hideNotices, { hideNotices = !hideNotices }, { Text("隐藏公告") })
                        }
                    }
                    if (query.isNotEmpty() || onlySelected || hideNotices) {
                        TextButton(onClick = { query = ""; onlySelected = false; hideNotices = false }) {
                            Text("清除筛选 · ${matches.size} 个匹配")
                        }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { vm.selectNodes(ids, Selection.ALL) }, enabled = ids.isNotEmpty()) { Text("全选") }
                        TextButton(onClick = { vm.selectNodes(ids, Selection.INVERT) }, enabled = ids.isNotEmpty()) { Text("反选") }
                        TextButton(onClick = { vm.selectNodes(ids, Selection.CLEAR) }, enabled = ids.isNotEmpty()) { Text("取消全选") }
                    }
                    Text("批量操作仅影响当前列表 · ${testable.size} 个可测 · 跳过 ${skipped.size} 个",
                        style = MaterialTheme.typography.bodyMedium, color = csColors().textSecondary)
                }
            }
            if (!filtering) item {
                SectionCard {
                    Text("测试模式", style = MaterialTheme.typography.headlineMedium)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("多源交叉验证", style = MaterialTheme.typography.bodyLarge)
                            Text("依次测量两个独立站点，分别记录延迟和下载速度。", style = MaterialTheme.typography.bodyMedium, color = csColors().textSecondary)
                        }
                        Switch(checked = st.plan.crossCheck, onCheckedChange = { vm.setPlan(st.plan.copy(crossCheck = it)) })
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("持续下载", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "默认前 3 名。每节点最多 ${64 * count} MB，含预热。",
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
                                "默认前 2 名。每节点下载约 30 秒视频，最多 80 MB。",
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
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                    RowKV("快测上限", "每节点 ${4 * count} MB")
                    RowKV("整轮预算", "${st.settings.budgetMb} MB（设置中可调）")
                    if (st.vpnActive) {
                        Text(
                            "检测到已有 VPN，可能与代理叠加，开始前请确认",
                            style = MaterialTheme.typography.bodyMedium,
                            color = csColors().warn,
                        )
                    }
                    if (st.metered) {
                        Text(
                            "当前是计费网络，开始前会再次确认",
                            style = MaterialTheme.typography.bodyMedium,
                            color = csColors().textSecondary,
                        )
                    }
                }
            }

            item {
                Text(
                    "当前列表 · ${matches.size} 个",
                    style = MaterialTheme.typography.headlineMedium,
                )
            }

            if (matches.isEmpty()) item { Text("暂无匹配节点，请调整筛选条件") }
            itemsIndexed(matches, key = { _, n -> n.meta.index }) { _, n ->
                SectionCard {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .toggleable(n.selected, role = Role.Checkbox) { vm.toggleNode(n.meta.index) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = n.selected,
                            onCheckedChange = null,
                            modifier = Modifier.padding(end = 12.dp),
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
                                        "疑似公告",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = csColors().textSecondary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (skipped.isNotEmpty() && !filtering) {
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

            item { Spacer(Modifier.height(8.dp)) }
        }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(
                "已选 $selectedCount 个 · 按当前方案最多 ${minOf(estimate, st.settings.budgetMb)} MB",
                style = MaterialTheme.typography.bodyMedium,
                color = csColors().textSecondary,
            )
            Spacer(Modifier.height(8.dp))
            PrimaryButton(
                "开始快测",
                enabled = selectedCount > 0,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    vm.startQuickRun()
                    onStarted()
                },
            )
        }
    }
}
