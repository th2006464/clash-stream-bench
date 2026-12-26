package com.csbench.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.csbench.app.bench.BenchViewModel
import com.csbench.app.ui.components.RowKV
import com.csbench.app.ui.components.SectionCard
import com.csbench.app.ui.theme.csColors

/** 设置：测试源（需自备获准的 HTTPS 源）、档位、单位与预算。不保存任何订阅凭据。 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(vm: BenchViewModel, onBack: () -> Unit) {
    val st by vm.state.collectAsState()
    val s = st.settings
    var latencyUrl by remember(s.latencyUrl) { mutableStateOf(s.latencyUrl) }
    var downloadUrl by remember(s.downloadUrl) { mutableStateOf(s.downloadUrl) }
    var hlsUrl by remember(s.hlsUrl) { mutableStateOf(s.hlsUrl) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Row(
            Modifier.padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Text(
                "设置",
                style = MaterialTheme.typography.displaySmall,
                modifier = Modifier.padding(vertical = 16.dp),
            )
        }

        Column(
            Modifier.padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            SectionCard {
                Text("测试源", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "正式对比请使用自有或获准的 HTTPS 测试源。默认使用 Cloudflare 公共测速端点与 Apple 公开 HLS 示例。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = csColors().textSecondary,
                )
                OutlinedTextField(
                    value = latencyUrl,
                    onValueChange = { latencyUrl = it },
                    label = { Text("延迟探测地址（预期 HTTP 204）") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = downloadUrl,
                    onValueChange = { downloadUrl = it },
                    label = { Text("大文件下载地址（不可压缩）") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = hlsUrl,
                    onValueChange = { hlsUrl = it },
                    label = { Text("HLS 清单地址（主清单或媒体清单）") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                com.csbench.app.ui.components.PrimaryButton(
                    "保存测试源",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        vm.updateSettings {
                            it.copy(
                                latencyUrl = latencyUrl.trim(),
                                downloadUrl = downloadUrl.trim(),
                                hlsUrl = hlsUrl.trim(),
                            )
                        }
                    },
                )
            }

            SectionCard {
                Text("显示单位", style = MaterialTheme.typography.headlineMedium)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("以 Mbps 显示", style = MaterialTheme.typography.bodyLarge)
                        Text("1 MB/s = 8 Mbps（十进制）", style = MaterialTheme.typography.bodyMedium, color = csColors().textSecondary)
                    }
                    Switch(
                        checked = s.unitMbps,
                        onCheckedChange = { vm.updateSettings { it.copy(unitMbps = it.unitMbps.not()) } },
                    )
                }
            }

            SectionCard {
                Text("视频档位", style = MaterialTheme.typography.headlineMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(5_000, 10_000, 20_000).forEach { kbps ->
                        FilterChip(
                            selected = s.videoBitrateKbps == kbps,
                            onClick = { vm.updateSettings { it.copy(videoBitrateKbps = kbps) } },
                            label = { Text("${kbps / 1000} Mbps") },
                        )
                    }
                }
            }

            SectionCard {
                Text("流量预算", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "总预算与单项上限谁先到就停止，禁止自动追加流量。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = csColors().textSecondary,
                )
                Slider(
                    value = s.budgetMb.toFloat(),
                    onValueChange = {
                        vm.updateSettings { cur -> cur.copy(budgetMb = (it / 50).toInt() * 50) }
                    },
                    valueRange = 100f..1000f,
                )
                RowKV("本轮预算上限", "${s.budgetMb} MB")
            }
        }
    }
}
