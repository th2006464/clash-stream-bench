package com.csbench.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.csbench.app.bench.BenchUiState
import com.csbench.app.data.NodeResults
import com.csbench.app.report.renderReport
import com.csbench.app.ui.components.SecondaryButton
import kotlinx.coroutines.*

@Composable
fun ReportButton(st: BenchUiState, entries: List<Pair<Int, NodeResults>>, sort: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirm by rememberSaveable { mutableStateOf(false) }
    var anonymous by rememberSaveable { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        if (uri != null) scope.launch {
            saving = true
            try {
                withContext(Dispatchers.IO) {
                    requireNotNull(context.contentResolver.openOutputStream(uri)).use {
                        renderReport(it, st, entries, sort, anonymous)
                    }
                }
                status = "长图已保存 · ${entries.size} 个节点"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status = "无法保存，请检查剩余空间或更换目录。"
            } finally {
                saving = false
            }
        }
    }
    Column {
        SecondaryButton(if (saving) "正在保存…" else "导出长图", Modifier.fillMaxWidth(), !saving) {
            confirm = true
            status = ""
            anonymous = true
        }
        if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodyMedium)
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("导出测速报告") },
        text = {
            Column {
                Text("$sort · ${entries.size} 个节点。PNG 长图包含测速时间、网络类型和各项读数。")
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(anonymous, role = Role.Checkbox) { anonymous = it },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(anonymous, onCheckedChange = null)
                    Spacer(Modifier.width(8.dp))
                    Text("隐藏节点名称")
                }
                if (!anonymous) Text("节点名称可能含私人信息，分享前请检查。")
            }
        },
        confirmButton = { TextButton(onClick = {
            confirm = false
            save.launch("Clash-Stream-Bench-${st.startedAt}.png")
        }) { Text("选择保存位置") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
    )
}
