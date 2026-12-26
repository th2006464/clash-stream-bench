package com.csbench.app

import android.app.Application
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.csbench.app.bench.BenchViewModel
import com.csbench.app.bench.Phase
import com.csbench.app.ui.screens.DetailScreen
import com.csbench.app.ui.screens.ImportScreen
import com.csbench.app.ui.screens.RunScreen
import com.csbench.app.ui.screens.SelectScreen
import com.csbench.app.ui.screens.SettingsScreen
import com.csbench.app.ui.theme.CsBenchTheme
import com.csbench.app.ui.theme.csColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CsBenchTheme {
                AppScaffold()
            }
        }
    }
}

private enum class Route { IMPORT, SELECT, RUN, SETTINGS }

@Composable
private fun AppScaffold() {
    val context = LocalContext.current
    val vm: BenchViewModel = viewModel(factory = BenchViewModel.factory(context.applicationContext as Application))
    val st by vm.state.collectAsState()
    var route by remember { mutableStateOf(Route.IMPORT) }
    var detailIdx by remember { mutableStateOf<Int?>(null) }
    var pickedUri by remember { mutableStateOf<Uri?>(null) }

    // 首版只在应用可见时测试：退后台取消当前下载并暂停队列
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) vm.onAppBackground()
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    // 本地 YAML 文件读取
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        pickedUri = uri
    }
    LaunchedEffect(pickedUri) {
        val uri = pickedUri ?: return@LaunchedEffect
        pickedUri = null
        val text = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    val cap = 2 * 1024 * 1024
                    val buf = ByteArray(64 * 1024)
                    val out = java.io.ByteArrayOutputStream()
                    var total = 0
                    while (total <= cap) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        out.write(buf, 0, n)
                    }
                    if (total > cap) null else out.toString("UTF-8")
                }
            }.getOrNull()
        }
        if (text != null) vm.importContent(text)
    }

    // 导入成功自动进入选择页
    LaunchedEffect(st.imported, st.phase) {
        if (st.imported && route == Route.IMPORT && st.phase is Phase.Idle) {
            route = Route.SELECT
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(csColors().pageBg),
    ) {
        val wide = maxWidth >= 840.dp
        when (route) {
            Route.IMPORT -> ImportScreen(
                vm = vm,
                onOpenSettings = { route = Route.SETTINGS },
                onPickFile = { filePicker.launch("*/*") },
                onImported = { route = Route.SELECT },
            )
            Route.SELECT -> SelectScreen(
                vm = vm,
                onBack = { route = Route.IMPORT },
                onStarted = { route = Route.RUN },
            )
            Route.SETTINGS -> SettingsScreen(vm = vm, onBack = { route = Route.IMPORT })
            Route.RUN -> {
                // 宽窗口：列表 + 详情并排（DESIGN.md「测速流程」）
                if (wide) {
                    Row(Modifier.fillMaxSize()) {
                        Column(Modifier.weight(1.2f)) {
                            RunScreen(
                                vm = vm,
                                onOpenDetail = { detailIdx = it },
                                onOpenSettings = { route = Route.SETTINGS },
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            detailIdx?.let { idx ->
                                DetailScreen(vm = vm, idx = idx, onBack = { detailIdx = null })
                            }
                        }
                    }
                } else {
                    val idx = detailIdx
                    if (idx == null) {
                        RunScreen(
                            vm = vm,
                            onOpenDetail = { detailIdx = it },
                            onOpenSettings = { route = Route.SETTINGS },
                        )
                    } else {
                        DetailScreen(vm = vm, idx = idx, onBack = { detailIdx = null })
                    }
                }
            }
        }
    }
}
