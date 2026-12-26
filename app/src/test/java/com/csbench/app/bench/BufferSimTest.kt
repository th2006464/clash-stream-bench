package com.csbench.app.bench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 验收标准（README 里程碑③）：重放文首两组时间序列，应得到 0 秒和 3 秒卡顿。
 * 假设：20 Mbps 码率、每片 2 秒、15 片、缓冲 4 秒后开播、清单加载 0 秒。
 */
class BufferSimTest {

    private val seg = 2.0
    private val count = 15

    /** 线路 A：每片 1 秒 → 开播等待 2 秒，0 次卡顿。 */
    @Test
    fun seriesA_noStall() {
        val series = List(count) { seg to 1.0 }
        val out = BufferSim.simulate(0.0, series)
        assertEquals(2.0, out.startupWaitSec!!, 1e-9)
        assertEquals(0, out.stallCount)
        assertEquals(0.0, out.stallSec, 1e-9)
        assertEquals(0.0, out.stallRatio!!, 1e-9)
    }

    /** 线路 B：前两片各 1 秒、第 3 片 7 秒、余下 12 片各 0.5 秒 → 开播等待 2 秒，1 次卡顿共 3 秒，占比 9.1%。 */
    @Test
    fun seriesB_oneStall() {
        val series = buildList {
            add(seg to 1.0)
            add(seg to 1.0)
            add(seg to 7.0)
            repeat(count - 3) { add(seg to 0.5) }
        }
        val out = BufferSim.simulate(0.0, series)
        assertEquals(2.0, out.startupWaitSec!!, 1e-9)
        assertEquals(1, out.stallCount)
        assertEquals(3.0, out.stallSec, 1e-9)
        assertEquals(3.0 / 33.0, out.stallRatio!!, 1e-6)
    }

    /** 清单加载时间计入启动等待。 */
    @Test
    fun manifestCountsIntoStartup() {
        val out = BufferSim.simulate(1.5, listOf(seg to 1.0, seg to 1.0))
        assertEquals(3.5, out.startupWaitSec!!, 1e-9)
    }

    /** 高水位暂停：等待期消耗缓冲，不产生虚假卡顿。 */
    @Test
    fun highWaterPauseDoesNotFakeStalls() {
        // 每片 0.2 秒下载、2 秒媒体：缓冲快速堆到 10 秒后应暂停拉取
        val series = List(30) { seg to 0.2 }
        val out = BufferSim.simulate(0.0, series)
        assertEquals(0, out.stallCount)
        assertEquals(0.0, out.stallSec, 1e-9)
    }

    /** 未开播（缓冲不足）时不算卡顿，启动等待为空。 */
    @Test
    fun notStartedNoStall() {
        val out = BufferSim.simulate(0.1, listOf(seg to 0.1))
        assertFalse(out.started)
        assertNull(out.startupWaitSec)
        assertEquals(0, out.stallCount)
    }
}
