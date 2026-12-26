package com.csbench.app.bench

/**
 * 视频缓冲模拟，严格按 README「视频分片实测与缓冲模拟」的伪代码实现：
 *
 * ```
 * 若已开播
 *     缺口 = max(0, 本片下载耗时 - 请求开始时的缓冲)
 *     若缺口 > 0，卡顿次数加一，累计卡顿秒数加上缺口
 *     缓冲 = max(0, 请求开始时的缓冲 - 本片下载耗时)
 * 缓冲 = 缓冲 + 本片媒体时长
 * 若尚未开播且缓冲 >= 起播阈值，记录从首次请求清单至此刻的等待时间并开播
 * ```
 *
 * 附加规则：缓冲达到高水位暂停拉取，降到低水位再请求；等待期间正常消耗缓冲。
 * 纯函数，便于用 README 的时间序列回放验收。
 */
object BufferSim {

    data class Params(
        val startAtSec: Double = 4.0,
        val highWaterSec: Double = 10.0,
        val lowWaterSec: Double = 8.0,
    )

    /**
     * @param manifestLoadSec 清单加载耗时（计入启动等待）
     * @param segments 每片 (媒体时长 EXTINF 秒, 下载耗时 秒)
     */
    fun simulate(
        manifestLoadSec: Double,
        segments: List<Pair<Double, Double>>,
        params: Params = Params(),
    ): VideoSimOut {
        var buffer = 0.0
        var clock = manifestLoadSec.coerceAtLeast(0.0)
        var started = false
        var startupWait = 0.0
        var stallCount = 0
        var stallSec = 0.0
        var mediaTotal = 0.0

        for ((extinf, dl) in segments) {
            mediaTotal += extinf
            // 高水位暂停拉取：等待缓冲回落到低水位，期间照常消耗
            if (started && buffer >= params.highWaterSec) {
                clock += (buffer - params.lowWaterSec).coerceAtLeast(0.0)
                buffer = params.lowWaterSec
            }
            val reqStartBuf = buffer
            clock += dl
            if (started) {
                val gap = (dl - reqStartBuf).coerceAtLeast(0.0)
                if (gap > 0.0) {
                    stallCount++
                    stallSec += gap
                }
                buffer = (reqStartBuf - dl).coerceAtLeast(0.0)
            }
            buffer += extinf
            if (!started && buffer >= params.startAtSec) {
                started = true
                startupWait = clock
            }
        }
        return VideoSimOut(started, if (started) startupWait else null, stallCount, stallSec, mediaTotal)
    }
}

data class VideoSimOut(
    val started: Boolean,
    val startupWaitSec: Double?,
    val stallCount: Int,
    val stallSec: Double,
    val mediaSec: Double,
) {
    /** 卡顿占比 = 卡顿秒数 ÷（已播放媒体秒数 + 卡顿秒数）。 */
    val stallRatio: Double?
        get() = if (mediaSec + stallSec <= 0.0) null else stallSec / (mediaSec + stallSec)
}
