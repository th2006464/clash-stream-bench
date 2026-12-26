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
import com.csbench.app.data.BenchSettings
import com.csbench.app.data.NodeMeta
import com.csbench.app.data.NodeResults
import com.csbench.app.data.SettingsStore
import com.csbench.app.data.Stage
import com.csbench.app.data.SubscriptionFetcher
import com.csbench.app.data.VideoSimData
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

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
) {
    val budgetBytes: Long get() = settings.budgetMb * 1_000_000L
    val selectedTestable: List<NodeUi> get() = nodes.filter { it.selected && it.meta.supported }
}

data class RunPlan(
    val runSustained: Boolean = false,
    val runVideo: Boolean = false,
)

/** 疑似公告节点：默认取消勾选，可手动恢复。 */
private val ANNOUNCE = Pattern.compile("剩余|流量|到期|过期|官网|网址|套餐|重置|expire|traffic|Telegram|电报|群")

class BenchViewModel(private val app: Application) : ViewModel() {

    private val _state = MutableStateFlow(BenchUiState())
    val state: StateFlow<BenchUiState> = _state

    private val bridge = BenchBridge()
    private var runJob: Job? = null
    private var resumeSignal: CompletableDeferred<Unit>? = null

    /** 用户主动停止（区别于后台暂停/闸门暂停）。 */
    @Volatile private var userStopped = false

    /** 生命周期暂停：退后台取消当前下载并暂停队列。 */
    @Volatile private var lifecyclePaused = false

    /** 计费网络下用户已明确同意大流量测试。 */
    @Volatile private var meteredConfirmed = false

    init {
        viewModelScope.launch {
            SettingsStore.flow(app).collect { s ->
                _state.update { it.copy(settings = s) }
            }
        }
        registerNetworkMonitor()
    }

    private fun registerNetworkMonitor() {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                val cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                val name = when {
                    vpn -> "VPN"
                    wifi -> "Wi-Fi"
                    cellular -> "移动网络"
                    else -> "其他网络"
                }
                val wasMetered = _state.value.metered
                val wasRunning = _state.value.phase is Phase.Running
                _state.update { it.copy(vpnActive = vpn, metered = metered, netName = name) }
                if (metered != wasMetered) meteredConfirmed = false
                // 检测到 VPN 传输：默认暂停，不擅自关闭它
                if (vpn && wasRunning) {
                    pauseForGateFromCallback("检测到已有 VPN，可能与代理叠加。确认后点「继续」恢复测试")
                }
            }
        }
        cm.registerDefaultNetworkCallback(cb)
    }

    /** 从网络回调（非协程）触发的暂停：取消当前测量并等待用户继续。 */
    private fun pauseForGateFromCallback(reason: String) {
        bridge.cancel()
        if (resumeSignal == null) resumeSignal = CompletableDeferred()
        _state.update { it.copy(phase = Phase.Paused(reason)) }
    }

    // ---- 导入 ------------------------------------------------------------

    fun importFromUrl(url: String) {
        viewModelScope.launch {
            _state.update { it.copy(phase = Phase.Importing("拉取订阅…")) }
            SubscriptionFetcher.fetch(url)
                .onSuccess { (text, bytes) ->
                    _state.update { it.copy(subBytes = bytes) }
                    importContent(text)
                }
                .onFailure { e ->
                    _state.update { it.copy(phase = Phase.Finished(e.message ?: "订阅拉取失败")) }
                }
        }
    }

    fun importContent(text: String) {
        viewModelScope.launch {
            _state.update { it.copy(phase = Phase.Importing("解析节点…")) }
            try {
                val supported = withContext(Dispatchers.IO) { bridge.importYaml(text) }
                val count = bridge.nodeCount()
                val nodes = (0 until count).map { i ->
                    val meta = bridge.nodeMeta(i)
                    val announce = ANNOUNCE.matcher(meta.name).find()
                    NodeUi(meta = meta, selected = meta.supported && !announce, announcement = announce)
                }
                if (supported == 0) {
                    _state.update {
                        it.copy(phase = Phase.Finished("没有可测节点：${firstReason(nodes)}"))
                    }
                    return@launch
                }
                _state.update {
                    it.copy(
                        imported = true,
                        nodes = nodes,
                        results = emptyMap(),
                        totalBytes = 0,
                        phase = Phase.Idle,
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(phase = Phase.Finished(e.message ?: "解析失败")) }
            }
        }
    }

    private fun firstReason(nodes: List<NodeUi>): String =
        nodes.firstOrNull { !it.meta.supported }?.meta?.reason ?: "订阅为空"

    fun toggleNode(index: Int) {
        _state.update { st ->
            val nodes = st.nodes.toMutableList()
            val n = nodes.getOrNull(index) ?: return@update st
            nodes[index] = n.copy(selected = !n.selected)
            st.copy(nodes = nodes)
        }
    }

    fun setPlan(plan: RunPlan) {
        _state.update { it.copy(plan = plan) }
    }

    fun updateSettings(transform: (BenchSettings) -> BenchSettings) {
        viewModelScope.launch { SettingsStore.update(app, transform) }
    }

    // ---- 运行控制 ---------------------------------------------------------

    /** 开始轻量快测（延迟 + 快测），plan 决定之后是否进入候选选择。 */
    fun startQuickRun() {
        if (_state.value.phase is Phase.Running) return
        userStopped = false
        runJob = viewModelScope.launch {
            val targets = _state.value.selectedTestable.map { it.meta.index }
            if (targets.isEmpty()) return@launch

            gateIfNeeded(heavy = false)
            runLatencyStage(targets)
            if (userStopped) {
                _state.update { it.copy(phase = Phase.Finished("已停止")) }
                return@launch
            }
            runQuickStage(quickCandidates())
            if (userStopped) {
                _state.update { it.copy(phase = Phase.Finished("已停止")) }
                return@launch
            }
            if (_state.value.plan.runSustained || _state.value.plan.runVideo) {
                val ranked = rankedByQuick()
                _state.update {
                    it.copy(
                        phase = Phase.ChooseNext(
                            sustainDefault = ranked.take(3),
                            videoDefault = ranked.take(2),
                        ),
                    )
                }
            } else {
                _state.update { it.copy(phase = Phase.Finished(null)) }
            }
        }
    }

    /** 快测完成后继续：执行持续下载与视频复测。 */
    fun continueStages(sustainIdx: Set<Int>, videoIdx: Set<Int>) {
        if (_state.value.phase !is Phase.ChooseNext) return
        userStopped = false
        runJob = viewModelScope.launch {
            if (sustainIdx.isNotEmpty()) {
                gateIfNeeded(heavy = true)
                runDownloadStage(Stage.SUSTAIN, sustainIdx.toList(), warmupMs = 1_000, maxMs = 8_000, maxBytes = 63L * 1000 * 1000)
            }
            if (videoIdx.isNotEmpty() && !userStopped) {
                gateIfNeeded(heavy = true)
                runVideoStage(videoIdx)
            }
            _state.update { it.copy(phase = Phase.Finished(if (userStopped) "已停止" else null)) }
        }
    }

    fun stopRun() {
        userStopped = true
        lifecyclePaused = false
        bridge.cancel()
        resumeSignal?.complete(Unit)
        resumeSignal = null
        runJob?.cancel()
        runJob = null
        stopLive()
        _state.update {
            it.copy(phase = if (it.imported) Phase.Finished("已停止") else Phase.Idle)
        }
    }

    /** 闸门/后台暂停后的继续。 */
    fun resumeRun() {
        lifecyclePaused = false
        resumeSignal?.complete(Unit)
        resumeSignal = null
    }

    /** 首版只在应用可见时测试：退后台取消当前下载并暂停队列。 */
    fun onAppBackground() {
        if (_state.value.phase is Phase.Running) {
            lifecyclePaused = true
            bridge.cancel()
            pauseForGateFromCallback("已退到后台，测试已暂停。回到前台后点「继续」将重测中断的节点")
        }
    }

    /** 单节点补测某阶段（全失败可单独重试 / 手动补测）。 */
    fun retryNodeStage(index: Int, stage: Stage) {
        if (_state.value.phase is Phase.Running) return
        userStopped = false
        runJob = viewModelScope.launch {
            gateIfNeeded(stage == Stage.SUSTAIN || stage == Stage.VIDEO)
            when (stage) {
                Stage.LATENCY -> runLatencyStage(listOf(index))
                Stage.QUICK -> runQuickStage(listOf(index))
                Stage.SUSTAIN -> runDownloadStage(Stage.SUSTAIN, listOf(index), 1_000, 8_000, 63L * 1000 * 1000)
                Stage.VIDEO -> runVideoStage(setOf(index))
            }
            _state.update { it.copy(phase = Phase.Finished("补测完成")) }
        }
    }

    /** VPN 与计费网络闸门：默认暂停，用户明确选择后才继续。 */
    private suspend fun gateIfNeeded(heavy: Boolean) {
        val st = _state.value
        if (st.vpnActive) {
            pauseForGate("检测到已有 VPN，可能与代理叠加。确认后点「继续」恢复测试")
            return
        }
        if (heavy && st.metered && !meteredConfirmed) {
            pauseForGate("当前是计费网络（${st.netName}），大流量测试默认暂停。确认后点「继续」")
            meteredConfirmed = true
        }
    }

    private suspend fun pauseForGate(reason: String) {
        _state.update { it.copy(phase = Phase.Paused(reason)) }
        val sig = resumeSignal ?: CompletableDeferred<Unit>().also { resumeSignal = it }
        sig.await()
    }

    // ---- 阶段实现 ---------------------------------------------------------

    /** 延迟阶段：每节点 3 次独立新连接，最多 4 个节点并行。 */
    private suspend fun runLatencyStage(targets: List<Int>) {
        val url = _state.value.settings.latencyUrl
        val sem = Semaphore(4)
        val done = AtomicInteger()
        coroutineScope {
            targets.forEach { idx ->
                launch(Dispatchers.IO) {
                    sem.withPermit {
                        if (userStopped) return@withPermit
                        setRunning(Stage.LATENCY, idx, nodeName(idx), done.get(), targets.size, null)
                        val r = runCatching { bridge.runLatency(idx, url) }
                        val n = done.incrementAndGet()
                        r.onSuccess { res -> merge(idx) { it.copy(latency = res) } }
                        setRunning(Stage.LATENCY, null, "", n, targets.size, null)
                    }
                }
            }
        }
        setRunning(Stage.LATENCY, null, "", targets.size, targets.size, null)
    }

    /** 快测候选：延迟阶段至少成功 1 次的已选节点（不按延迟淘汰）。 */
    private fun quickCandidates(): List<Int> {
        val st = _state.value
        return st.selectedTestable
            .map { it.meta.index }
            .filter { idx -> (st.results[idx]?.latency?.okCount ?: 0) >= 1 }
    }

    /** 快测：单连接、最多 2 秒或 4 MB，一次只跑一个节点。 */
    private suspend fun runQuickStage(targets: List<Int>) {
        if (targets.isEmpty()) {
            _state.update { it.copy(phase = Phase.Finished("延迟阶段全部失败。可在节点详情里单独重试")) }
            return
        }
        runDownloadStage(Stage.QUICK, targets, warmupMs = 0, maxMs = 2_000, maxBytes = 4L * 1000 * 1000)
    }

    /** 下载类阶段共用：单节点串行、预算检查、中断重测、实时读数。 */
    private suspend fun runDownloadStage(
        stage: Stage,
        targets: List<Int>,
        warmupMs: Long,
        maxMs: Long,
        maxBytes: Long,
    ) {
        val url = _state.value.settings.downloadUrl
        var done = 0
        for (idx in targets) {
            if (userStopped) break
            if (!budgetLeft(maxBytes)) { noteBudget(); return }
            done = runOneDownload(stage, idx, done, targets.size, url, warmupMs, maxMs, maxBytes)
        }
    }

    private suspend fun runOneDownload(
        stage: Stage,
        idx: Int,
        doneIn: Int,
        total: Int,
        url: String,
        warmupMs: Long,
        maxMs: Long,
        maxBytes: Long,
    ): Int {
        var done = doneIn
        val name = nodeName(idx)
        setRunning(stage, idx, name, done, total, LiveInfo(phase = "连接中"))
        val prog = Progress()
        startLive(prog)
        var r = withContext(Dispatchers.IO) {
            runCatching { bridge.runDownload(idx, url, warmupMs, maxMs, maxBytes, prog) }
        }
        stopLive()
        // 后台暂停导致的中断：恢复后重测中断项
        while (r.isSuccess && r.getOrNull()?.cancelled == true && lifecyclePaused && !userStopped) {
            pauseForGate("已退到后台，测试已暂停。回到前台后点「继续」将重测中断的节点")
            if (userStopped) break
            setRunning(stage, idx, name, done, total, LiveInfo(phase = "重测"))
            val prog2 = Progress()
            startLive(prog2)
            r = withContext(Dispatchers.IO) {
                runCatching { bridge.runDownload(idx, url, warmupMs, maxMs, maxBytes, prog2) }
            }
            stopLive()
        }
        r.onSuccess { d ->
            addBytes(d.bytes + d.warmupBytes)
            merge(idx) {
                when (stage) {
                    Stage.QUICK -> it.copy(quick = d)
                    Stage.SUSTAIN -> it.copy(sustain = d)
                    else -> it
                }
            }
        }
        done++
        setRunning(stage, null, "", done, total, null)
        return done
    }

    /** 视频复测：同一档约 30 秒样片，逐片下载 + 缓冲模拟。 */
    private suspend fun runVideoStage(targets: Set<Int>) {
        val st = _state.value
        val url = st.settings.hlsUrl
        val bitrate = st.settings.videoBitrateKbps.toLong()
        var done = 0
        for (idx in targets) {
            if (userStopped) break
            if (!budgetLeft(80L * 1000 * 1000)) { noteBudget(); return }
            val name = nodeName(idx)
            setRunning(Stage.VIDEO, idx, name, done, targets.size, LiveInfo(phase = "读取清单"))
            val prog = Progress()
            startLive(prog)
            val r = withContext(Dispatchers.IO) {
                runCatching { bridge.runHls(idx, url, bitrate, 80L * 1000 * 1000, 30, prog) }
            }
            stopLive()
            r.onSuccess { h ->
                addBytes(h.bytesTotal)
                val sim = if (h.segments.isNotEmpty()) {
                    val out = BufferSim.simulate(
                        manifestLoadSec = h.manifestMs / 1000.0,
                        segments = h.segments.map { it.extinfSec to it.dlSec },
                    )
                    VideoSimData(out.started, out.startupWaitSec, out.stallCount, out.stallSec, out.mediaSec, out.stallRatio)
                } else null
                merge(idx) { it.copy(video = h, sim = sim) }
            }
            done++
            setRunning(Stage.VIDEO, null, "", done, targets.size, null)
        }
    }

    // ---- 辅助 -------------------------------------------------------------

    private fun budgetLeft(nextMax: Long): Boolean =
        _state.value.totalBytes + nextMax <= _state.value.budgetBytes

    private fun noteBudget() {
        _state.update {
            it.copy(phase = Phase.Finished("达到流量预算，剩余节点未测。可在设置中调整预算后手动补测"))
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
            .filter { it.value.quick?.avgMBs != null }
            .sortedByDescending { it.value.quick!!.avgMBs!! }
            .map { it.key }

    override fun onCleared() {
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
