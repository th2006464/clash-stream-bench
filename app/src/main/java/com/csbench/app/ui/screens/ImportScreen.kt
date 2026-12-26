package com.csbench.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.csbench.app.bench.BenchViewModel
import com.csbench.app.bench.Phase
import com.csbench.app.bench.Format
import com.csbench.app.ui.components.PrimaryButton
import com.csbench.app.ui.components.SectionCard
import com.csbench.app.ui.components.SecondaryButton
import com.csbench.app.ui.theme.csColors

/** 导入页：粘贴订阅链接或本地 YAML。主操作「导入订阅」。 */
@Composable
fun ImportScreen(
    vm: BenchViewModel,
    onOpenSettings: () -> Unit,
    onPickFile: () -> Unit,
    onImported: () -> Unit,
) {
    val st by vm.state.collectAsState()
    var url by remember { mutableStateOf("") }
    var showUrl by remember { mutableStateOf(false) }
    var pasteMode by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "节点测速",
                style = MaterialTheme.typography.displaySmall,
                modifier = Modifier.padding(vertical = 24.dp),
            )
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Default.Settings, contentDescription = "设置")
            }
        }

        val importing = st.phase is Phase.Importing
        SectionCard {
            Text(
                "导入 Clash 订阅",
                style = MaterialTheme.typography.headlineMedium,
            )
            Text(
                "粘贴 HTTPS 订阅链接，或选择本地 Clash YAML。订阅只在本地解析，不会上传。",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("订阅链接") },
                visualTransformation = if (showUrl) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showUrl = !showUrl }) {
                        Icon(
                            if (showUrl) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = if (showUrl) "隐藏链接" else "显示链接",
                        )
                    }
                },
                enabled = !importing,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                PrimaryButton(
                    "拉取订阅",
                    enabled = !importing && url.isNotBlank(),
                    onClick = { vm.importFromUrl(url) },
                )
                SecondaryButton(
                    "选择本地文件",
                    enabled = !importing,
                    onClick = onPickFile,
                )
            }
            TextButton(onClick = { pasteMode = !pasteMode }) {
                Text(if (pasteMode) "收起粘贴解析" else "直接粘贴 YAML 文本")
            }
            if (pasteMode) {
                OutlinedTextField(
                    value = pasteText,
                    onValueChange = { pasteText = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp),
                    label = { Text("Clash YAML 内容") },
                    enabled = !importing,
                )
                PrimaryButton(
                    "解析粘贴内容",
                    enabled = !importing && pasteText.contains("proxies"),
                    onClick = {
                        vm.importContent(pasteText)
                    },
                )
            }
        }

        when (val ph = st.phase) {
            is Phase.Importing -> Row(
                Modifier.padding(top = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator()
                Text(ph.note, style = MaterialTheme.typography.bodyLarge)
            }
            is Phase.Finished -> SectionCard(Modifier.padding(top = 24.dp)) {
                Text(
                    ph.summary ?: "完成",
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (st.imported) csColors().textPrimary else csColors().warn,
                )
                if (st.imported) {
                    Text("可测节点已就绪", style = MaterialTheme.typography.bodyMedium)
                    PrimaryButton("查看节点", onClick = onImported)
                } else {
                    Text("请检查订阅内容后重试", style = MaterialTheme.typography.bodyMedium)
                }
            }
            else -> {}
        }

        if (st.subBytes > 0) {
            Text(
                "订阅拉取用量（单列）：${Format.bytes(st.subBytes)}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 16.dp, bottom = 24.dp),
                color = csColors().textSecondary,
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}
