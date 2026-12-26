package com.csbench.app

import android.app.Application
import androidx.activity.compose.BackHandler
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
import androidx.compose.runtime.saveable.rememberSaveable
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


class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            java.io.File(cacheDir, "updates").listFiles()?.forEach { it.delete() }
        }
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
    var route by rememberSaveable { mutableStateOf(Route.IMPORT) }
    var detailIdx by rememberSaveable { mutableStateOf<Int?>(null) }
    var returnRoute by rememberSaveable { mutableStateOf(Route.IMPORT) }
    // 进程重建时订阅不落盘，不能恢复指向旧节点的路由。
    LaunchedEffect(Unit) {
        if (!st.imported && route != Route.SETTINGS) {
            route = Route.IMPORT
            detailIdx = null
        }
        if (!st.imported) returnRoute = Route.IMPORT
    }
    fun openSettings() {
        returnRoute = route
        route = Route.SETTINGS
    }
    fun back() {
        when (route) {
            Route.RUN -> when {
                detailIdx != null -> detailIdx = null
                st.phase is Phase.Running -> vm.pauseForBack()
                st.phase is Phase.Paused -> vm.stopRun()
                st.phase is Phase.ChooseNext -> vm.finishSelection()
                else -> route = Route.SELECT
            }
            Route.SETTINGS -> route = returnRoute
            Route.SELECT -> route = Route.IMPORT
            Route.IMPORT -> Unit
        }
    }
    BackHandler(enabled = route != Route.IMPORT) { back() }
    LaunchedEffect(st.phase is Phase.Running || st.phase is Phase.Paused) {
        if (st.phase is Phase.Running || st.phase is Phase.Paused) detailIdx = null
    }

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
        if (uri != null) vm.importFile(uri)
    }

    // 导入成功自动进入选择页
    LaunchedEffect(st.imported, st.phase is Phase.Idle) {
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
                onOpenSettings = ::openSettings,
                onPickFile = { filePicker.launch("*/*") },
                onImported = { route = Route.SELECT },
            )
            Route.SELECT -> SelectScreen(
                vm = vm,
                onBack = { route = Route.IMPORT },
                onStarted = { route = Route.RUN },
            )
            Route.SETTINGS -> SettingsScreen(vm = vm, onBack = ::back)
            Route.RUN -> {
                // 宽窗口：列表 + 详情并排（DESIGN.md「测速流程」）
                if (wide && st.phase is Phase.Finished) {
                    Row(Modifier.fillMaxSize()) {
                        Column(Modifier.weight(1.2f)) {
                            RunScreen(
                                vm = vm,
                                onOpenDetail = { detailIdx = it },
                                onBack = ::back,
                                onOpenSettings = ::openSettings,
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            val chosen = detailIdx ?: st.results.keys.minOrNull()
                            if (chosen != null) DetailScreen(vm, chosen, onBack = ::back)
                        }
                    }
                } else {
                    val idx = detailIdx
                    if (idx == null) {
                        RunScreen(
                            vm = vm,
                            onOpenDetail = { detailIdx = it },
                            onBack = ::back,
                            onOpenSettings = ::openSettings,
                        )
                    } else {
                        DetailScreen(vm = vm, idx = idx, onBack = { detailIdx = null })
                    }
                }
            }
        }
    }
}
