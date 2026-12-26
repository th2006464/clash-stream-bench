package com.csbench.app.bench

import bridge.Bridge
import bridge.Progress
import bridge.Session
import com.csbench.app.data.DownloadResult
import com.csbench.app.data.HlsResult
import com.csbench.app.data.LatencyResult
import com.csbench.app.data.NodeMeta
import com.csbench.app.data.parseDownload
import com.csbench.app.data.parseHls
import com.csbench.app.data.parseLatency
import com.csbench.app.data.parseNodeMeta

/** gomobile 生成代码的类型安全封装。所有方法都可能阻塞，调用方需在 IO 调度器上执行。 */
class BenchBridge : AutoCloseable {

    private val session: Session = Bridge.newSession()

    /** 解析 Clash YAML，返回可用节点数；失败抛出面向用户的错误信息。 */
    fun importYaml(content: String): Int =
        session.import_(content).toInt()

    fun nodeCount(): Int = session.nodeCount().toInt()

    fun nodeMeta(index: Int): NodeMeta =
        parseNodeMeta(session.nodeInfoJSON(index.toLong()))

    fun runLatency(index: Int, url: String, timeoutMs: Long = 5_000, attempts: Long = 3): LatencyResult =
        parseLatency(session.runLatency(index.toLong(), url, timeoutMs, attempts))

    fun runDownload(
        index: Int,
        url: String,
        warmupMs: Long,
        maxMs: Long,
        maxBytes: Long,
        prog: Progress? = Progress(),
    ): DownloadResult =
        parseDownload(session.runDownload(index.toLong(), url, warmupMs, maxMs, maxBytes, prog), warmupMs)

    fun runHls(
        index: Int,
        manifestUrl: String,
        targetBitrateKbps: Long,
        maxBytes: Long,
        maxMediaSec: Long,
        prog: Progress? = Progress(),
    ): HlsResult =
        parseHls(session.runHls(index.toLong(), manifestUrl, targetBitrateKbps, maxBytes, maxMediaSec, prog))

    /** 取消当前在途测量；由调度器明确恢复。 */
    fun cancel() = session.cancel()

    fun resume() = session.resume()

    override fun close() = session.closeSession()
}
