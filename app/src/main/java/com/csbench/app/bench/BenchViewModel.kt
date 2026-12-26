package com.csbench.app.bench

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import bridge.Progress
import com.csbench.app.data.*
import kotlinx.coroutines.*
import java.util.regex.Pattern
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** 界面节点（含勾选状态）。 */
data class NodeUi(
    val meta: NodeMeta,
    val selected: Boolean,
    val announcement: Boolean,
)

/** 运行中的实时读数。 */
data class LiveInfo(
    val bytes: Long = 0,
    val elapsedMs: Long = 0,
    val bps: Long = 0,
    val phase: String = "",
)

sealed class Phase {
    object Idle : Phase()
    data class Importing(val note: String) : Phase()
    data class Running(
        val stage: Stage,
        val current: Int?,
        val currentName: String,
        val done: Int,
        val total: Int,
        val live: LiveInfo? = null,
    ) : Phase()

    /** 快测结束：等待用户选择持续下载 / 视频复测候选，或结束。 */
    data class ChooseNext(
        val sustainDefault: List<Int>,
        val videoDefault: List<Int>,
    ) : Phase()

    data class Paused(val reason: String) : Phase()
    data class Finished(val summary: String?) : Phase()
}

data class BenchUiState(
    val imported: Boolean = false,
    val nodes: List<NodeUi> = emptyList(),
    val phase: Phase = Phase.Idle,
    val results: Map<Int, NodeResults> = emptyMap(),
    /** 测试正文累计字节（不含订阅拉取）。 */
    val totalBytes: Long = 0,
    val subBytes: Long = 0,
    val vpnActive: Boolean = false,
    val metered: Boolean = false,
    val netName: String = "",
    val settings: BenchSettings = BenchSettings(),
    val plan: RunPlan = RunPlan(),
    val startedAt: Long = 0,
    val endedAt: Long = 0,
    val runNetwork: String = "",
    val runSources: BenchSettings? = null,
    /** 已保存的订阅配置（仅元数据）。 */
    val savedConfigs: List<SavedConfig> = emptyList(),
) {
    val budgetBytes: Long get() = settings.budgetMb * 1_000_000L
    val selectedTestable: List<NodeUi> get() = nodes.filter { it.selected && it.meta.supported }
}

data class RunPlan(
    val runSustained: Boolean = false,
    val runVideo: Boolean = false,
    val crossCheck: Boolean = true,
) {
    fun candidates(ranked: List<Int>) = Phase.ChooseNext(
        sustainDefault = if (runSustained) ranked.take(3) else emptyList(),
        videoDefault = if (runVideo) ranked.take(2) else emptyList(),
    )
}

fun Stage.byteLimit(remaining: Long): Long = remaining.coerceIn(0L, when (this) {
    Stage.LATENCY -> 0L
    Stage.QUICK -> 4_000_000L
    Stage.SUSTAIN -> 64_000_000L
    Stage.VIDEO -> 80_000_000L
})

/** 疑似公告节点：默认取消勾选，可手动恢复。 */
private val ANNOUNCE = Pattern.compile("剩余|流量|到期|过期|官网|网址|套餐|重置|expire|traffic|Telegram|电报|群")

class BenchViewModel(private val app: Application) : ViewModel() {

    private val _state = MutableStateFlow(BenchUiState())
    val state: StateFlow<BenchUiState> = _state

    private val bridge = BenchBridge()
    private var runJob: Job? = null
    private var resumeSignal: CompletableDeferred<Unit>? = null
    private val savedStore = SavedConfigStore(app)

    // 所有队列状态在 Main 上变更。IO 层只返回一次测量结果。
    private var interruption = 0
    private var currentNetwork: Network? = null
    private val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val monitor = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            viewModelScope.launch {
                val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                val name = when {
                    vpn -> "VPN"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
                    else -> "其他网络"
                }
                val st = _state.value
                val changed = currentNetwork != null && currentNetwork != network
                currentNetwork = network
                _state.update { it.copy(vpnActive = vpn, metered = metered, netName = name) }
                if (changed || vpn != st.vpnActive || metered != st.metered) {
                    pause("网络已变化。继续将重测中断项，已用流量仍计入本轮。")
                }
            }
        }

        override fun onLost(network: Network) {
            viewModelScope.launch {
                if (network == currentNetwork) {
                    currentNetwork = null
                    _state.update { it.copy(netName = "", vpnActive = false, metered = false) }
                    pause("网络连接已断开，请联网后继续。")
                }
            }
        }
    }

    init {
        viewModelScope.launch {
            SettingsStore.flow(app).collect { s -> _state.update { it.copy(settings = s) } }
        }
        viewModelScope.launch { refreshSavedConfigs() }
        cm.registerDefaultNetworkCallback(monitor)
    }

    private suspend fun refreshSavedConfigs() {
        val items = runCatching { savedStore.list() }.getOrDefault(emptyList())
        _state.update { it.copy(savedConfigs = items) }
    }

    /** 从已保存配置直接导入；正文仅在内存解密。 */
    fun loadSavedConfig(id: String) {
        val entry = _state.value.savedConfigs.firstOrNull { it.id == id } ?: return
        startImport("读取已保存配置…", entry.name) {
            val text = savedStore.load(id) ?: error("已保存的配置无法解密，请重新导入后保存")
            text to 0L
        }
    }

    fun deleteSavedConfig(id: String) {
        viewModelScope.launch {
            runCatching { savedStore.delete(id) }
            refreshSavedConfigs()
        }
    }

    private fun pause(reason: String) {
        if (_state.value.phase !is Phase.Running) return
        interruption++
        resumeSignal = CompletableDeferred()
        _state.update { it.copy(phase = Phase.Paused(reason)) }
        bridge.cancel()
    }

    fun resumeRun() {
        val st = _state.value
        if (st.phase !is Phase.Paused) return
        if (currentNetwork == null) {
            _state.update { it.copy(phase = Phase.Paused("当前没有可用网络，请联网后继续。")) }
            return
        }
        resumeSignal?.complete(Unit)
    }

    fun pauseForBack() = pause("已暂停测试。继续可重测中断项，再次返回将停止测试。")

    fun onAppBackground() {
        pause("已退到后台。回到前台后点「继续」将重测中断项。")
    }

    private suspend fun awaitReady() {
        resumeSignal?.await()
        resumeSignal = null
        bridge.resume()
    }

    fun stopRun() {
        runJob?.cancel()
        bridge.cancel()
        resumeSignal = null
        stopLive()
        _state.update { it.copy(endedAt = System.currentTimeMillis(), phase = Phase.Finished("已停止")) }
    }

    fun finishSelection() {
        if (_state.value.phase is Phase.ChooseNext) {
            _state.update { it.copy(phase = Phase.Finished(null)) }
        }
    }

    fun importFromUrl(url: String) {
        val host = runCatching { android.net.Uri.parse(url.trim()).host }.getOrNull()
        startImport("拉取订阅…", host?.takeIf { it.isNotBlank() } ?: "订阅") {
            SubscriptionFetcher.fetch(url).getOrThrow()
        }
    }

    fun importContent(text: String) = startImport("解析节点…", "粘贴的配置") { text to 0L }

    fun importFile(uri: android.net.Uri) {
        val label = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "本地文件"
        startImport("读取文件…", label) {
            val content = app.contentResolver.openInputStream(uri)?.use { SubscriptionFetcher.readSubscription(it) }
                ?: error("无法打开所选文件")
            content.first to 0L
        }
    }

    private fun startImport(note: String, label: String, load: suspend () -> Pair<String, Long>) {
        if (_state.value.phase is Phase.Importing || runJob?.isCompleted == false) return
        _state.update {
            it.copy(imported = false, nodes = emptyList(), results = emptyMap(),
                totalBytes = 0, subBytes = 0, phase = Phase.Importing(note))
        }
        viewModelScope.launch {
            try {
                val (text, bytes) = withContext(Dispatchers.IO) { load() }
                _state.update { it.copy(subBytes = bytes, phase = Phase.Importing("解析节点…")) }
                val nodes = withContext(Dispatchers.IO) {
                    bridge.importYaml(text)
                    List(bridge.nodeCount()) { i ->
                        val meta = bridge.nodeMeta(i)
                        val announce = ANNOUNCE.matcher(meta.name).find()
                        NodeUi(meta, selected = false, announcement = announce)
                    }
                }
                if (nodes.none { it.meta.supported }) {
                    val reason = nodes.firstOrNull()?.meta?.reason ?: "订阅为空"
                    _state.update { it.copy(phase = Phase.Finished("没有可测节点，$reason")) }
                } else {
                    _state.update { it.copy(imported = true, nodes = nodes, phase = Phase.Idle) }
                    // 导入成功即保存（可在设置关闭），避免每次重新导入。
                    // 保存失败不影响本轮导入，只跳过。
                    if (_state.value.settings.autoSaveConfigs) {
                        runCatching {
                            savedStore.save(text, label, nodes.count { it.meta.supported })
                        }
                        refreshSavedConfigs()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = when (e) {
                    is java.io.IOException, is SecurityException -> "无法读取文件，请重新选择"
                    else -> e.message ?: "导入失败，请检查订阅格式"
                }
                _state.update { it.copy(phase = Phase.Finished(message)) }
            }
        }
    }

    fun toggleNode(index: Int) {
        _state.update { st ->
            val nodes = st.nodes.toMutableList()
            val n = nodes.getOrNull(index) ?: return@update st
            nodes[index] = n.copy(selected = !n.selected)
            st.copy(nodes = nodes)
        }
    }

    fun selectNodes(ids: Set<Int>, action: Selection) {
        _state.update { it.copy(nodes = selectVisible(it.nodes, ids, action)) }
    }

    fun setPlan(plan: RunPlan) {
        _state.update { it.copy(plan = plan) }
    }

    fun updateSettings(transform: (BenchSettings) -> BenchSettings) {
        viewModelScope.launch { SettingsStore.update(app, transform) }
    }

    private fun runTask(block: suspend () -> Phase) {
        if (runJob?.isCompleted == false) return
        runJob = viewModelScope.launch {
            try {
                val st = _state.value
                if (currentNetwork == null || st.vpnActive || st.metered) {
                    resumeSignal = CompletableDeferred()
                    _state.update {
                        it.copy(phase = Phase.Paused("请确认当前网络和本轮流量上限后继续。"))
                    }
                }
                val end = block()
                _state.update { it.copy(phase = end, endedAt = System.currentTimeMillis()) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update { it.copy(endedAt = System.currentTimeMillis(), phase = Phase.Finished("测量失败，请检查测试源后重试")) }
            }
        }
    }

    fun startQuickRun() {
        val targets = _state.value.selectedTestable.map { it.meta.index }
        if (targets.isEmpty()) return
        runTask {
            _state.update { it.copy(totalBytes = 0, results = targets.associateWith { _ -> NodeResults(dual = it.plan.crossCheck) }, startedAt = System.currentTimeMillis(),
                endedAt = 0, runNetwork = it.netName, runSources = it.settings) }
            runLatencyStage(targets)
            // 探测站失效不能阻断带宽测试，所有勾选节点都做有上限的实际下载。
            if (!measure(Stage.QUICK, targets)) return@runTask budgetEnd()
            val ranked = rankedByQuick()
            val plan = _state.value.plan
            when {
                ranked.isEmpty() -> Phase.Finished("快测均无有效样本，请点节点查看失败原因或单独测试视频。")
                plan.runSustained || plan.runVideo -> plan.candidates(ranked)
                else -> Phase.Finished(null)
            }
        }
    }

    fun continueStages(sustainIdx: Set<Int>, videoIdx: Set<Int>) {
        if (_state.value.phase !is Phase.ChooseNext) return
        val plan = _state.value.plan
        runTask {
            if (plan.runSustained && !measure(Stage.SUSTAIN, sustainIdx.toList())) return@runTask budgetEnd()
            if (plan.runVideo && !measure(Stage.VIDEO, videoIdx.toList())) return@runTask budgetEnd()
            Phase.Finished(null)
        }
    }

    fun retryNodeStage(index: Int, stage: Stage) {
        if (_state.value.phase !is Phase.Finished) return
        runTask {
            if (stage == Stage.LATENCY) runLatencyStage(listOf(index))
            else if (!measure(stage, listOf(index))) return@runTask budgetEnd()
            Phase.Finished("补测结束")
        }
    }

    // 每批最多四个请求。暂停时等本批 IO 全部返回后再恢复，禁止旧请求覆盖暂停状态。
    private suspend fun runLatencyStage(targets: List<Int>) {
        val st = _state.value
        val config = st.runSources ?: st.settings
        val urls = sources(config.latencyUrl, config.latencyB, st.plan.crossCheck)
        var done = 0
        for (batch in targets.chunked(4)) {
            while (true) {
                awaitReady()
                val epoch = interruption
                setRunning(Stage.LATENCY, null, "", done, targets.size, null)
                val results = coroutineScope {
                    batch.map { idx ->
                        async(Dispatchers.IO) {
                            combineLatency(urls.map { url ->
                                runCatching {
                                    bridge.runLatency(idx, url, 8_000, if (urls.size == 1) 3 else 2)
                                }.getOrElse {
                                    LatencyResult(1, 0, listOf(LatencySample(false, null, null, null, "探测地址无效或受限")))
                                }
                            })
                        }
                    }.awaitAll()
                }
                if (epoch != interruption) continue
                batch.zip(results).forEach { (idx, latency) -> merge(idx) { it.copy(latency = latency) } }
                done += batch.size
                break
            }
        }
    }

    private fun budgetEnd() = Phase.Finished("本轮流量预算已用完，可调整预算后补测")

    private suspend fun measure(stage: Stage, targets: List<Int>): Boolean {
        val initial = _state.value
        val config = initial.runSources ?: initial.settings
        val urls = if (stage == Stage.VIDEO) listOf(config.hlsUrl)
            else sources(config.downloadUrl, config.downloadB, initial.plan.crossCheck)
        for ((done, idx) in targets.withIndex()) {
            for ((sourceIndex, url) in urls.withIndex()) {
                while (true) {
                    awaitReady()
                    val st = _state.value
                    val limit = stage.byteLimit(st.budgetBytes - st.totalBytes)
                    if (limit <= 0) return false
                    val epoch = interruption
                    val prog = Progress()
                    val suffix = if (urls.size == 2) " · 源 ${if (sourceIndex == 0) "A" else "B"}" else ""
                    setRunning(stage, idx, nodeName(idx) + suffix, done * urls.size + sourceIndex, targets.size * urls.size, LiveInfo(phase = "连接中"))
                    startLive(prog)
                    val prev = st.results[idx] ?: NodeResults()
                    val result = try {
                        withContext(Dispatchers.IO) { probe(stage, idx, limit, prog, prev, config, url, sourceIndex) }
                    } finally {
                        stopLive()
                        // 失败、中断和重试都消耗预算。以 Go 读取的实际字节为准。
                        addBytes(prog.bytes())
                    }
                    if (epoch != interruption) continue
                    // 只有新样本真正返回才替换旧结果，预算耗尽或中断时保留上一轮。
                    merge(idx) {
                        when {
                            sourceIndex > 0 || stage == Stage.VIDEO -> result
                            stage == Stage.QUICK -> result.copy(quickB = null, dual = urls.size == 2)
                            else -> result.copy(sustainB = null, dual = urls.size == 2)
                        }
                    }
                    break
                }
            }
        }
        return true
    }

    private fun probe(
        stage: Stage, idx: Int, limit: Long, prog: Progress,
        prev: NodeResults, settings: BenchSettings, url: String, sourceIndex: Int,
    ): NodeResults {
        if (stage == Stage.VIDEO) {
            val h = runCatching {
                bridge.runHls(idx, settings.hlsUrl, settings.videoBitrateKbps.toLong(), limit, 30, prog)
            }.getOrElse { HlsResult(0, 0, emptyList(), prog.bytes(), 0.0, "请检查视频源地址") }
            val sim = if (h.finished) {
                val out = BufferSim.simulate(h.manifestMs / 1000.0, h.segments.map { it.extinfSec to it.dlSec })
                VideoSimData(out.started, out.startupWaitSec, out.stallCount, out.stallSec, out.mediaSec, out.stallRatio)
            } else null
            return prev.copy(video = h, sim = sim)
        }
        val warmup = if (stage == Stage.SUSTAIN) 1_000L else 0L
        val window = if (stage == Stage.SUSTAIN) 8_000L else 2_000L
        val d = runCatching {
            bridge.runDownload(idx, url, warmup, window, limit, prog)
        }.getOrElse {
            DownloadResult(0, 0, 0, 0, 0, emptyList(), false, null, "请检查下载地址", warmup)
        }
        return when {
            stage == Stage.QUICK && sourceIndex == 0 -> prev.copy(quick = d)
            stage == Stage.QUICK -> prev.copy(quickB = d)
            sourceIndex == 0 -> prev.copy(sustain = d)
            else -> prev.copy(sustainB = d)
        }
    }

    private fun addBytes(n: Long) {
        _state.update { it.copy(totalBytes = it.totalBytes + n) }
    }

    private fun nodeName(idx: Int): String =
        _state.value.nodes.getOrNull(idx)?.meta?.name ?: "#$idx"

    private fun setRunning(stage: Stage, current: Int?, name: String, done: Int, total: Int, live: LiveInfo?) {
        _state.update { it.copy(phase = Phase.Running(stage, current, name, done, total, live)) }
    }

    private var liveJob: Job? = null

    private fun startLive(prog: Progress) {
        stopLive()
        liveJob = viewModelScope.launch {
            while (isActive) {
                val ph = _state.value.phase
                if (ph is Phase.Running) {
                    _state.update {
                        it.copy(
                            phase = ph.copy(
                                live = LiveInfo(
                                    bytes = prog.bytes(),
                                    elapsedMs = prog.elapsedMs(),
                                    bps = prog.bps(),
                                    phase = prog.phase(),
                                ),
                            ),
                        )
                    }
                }
                delay(250)
            }
        }
    }

    private fun stopLive() {
        liveJob?.cancel()
        liveJob = null
    }

    private fun merge(idx: Int, f: (NodeResults) -> NodeResults) {
        _state.update { st ->
            val cur = st.results[idx] ?: NodeResults()
            st.copy(results = st.results + (idx to f(cur)))
        }
    }

    /** 按快测均速排序的节点索引（降序，仅有效样本）。 */
    fun rankedByQuick(): List<Int> =
        _state.value.results.entries
            .filter { it.value.quickCheck.avgMBs != null }
            .sortedByDescending { it.value.quickCheck.avgMBs!! }
            .map { it.key }

    override fun onCleared() {
        cm.unregisterNetworkCallback(monitor)
        bridge.close()
        super.onCleared()
    }

    companion object {
        fun factory(app: Application) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = BenchViewModel(app) as T
        }
    }
}
