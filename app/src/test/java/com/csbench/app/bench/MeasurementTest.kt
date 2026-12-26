package com.csbench.app.bench

import com.csbench.app.data.*
import org.junit.Assert.*
import org.junit.Test

class MeasurementTest {
    private val download = DownloadResult(
        200, 7_000_000, 300_000, 50, 3_100, listOf(2_000_000, 1_000_000, 4_000_000),
        false, null, null, 1_000,
    )

    @Test fun partialSecondCannotWinOrQualifyForRanking() {
        assertEquals(2_000_000L, download.peakBytesPerSec)
        assertTrue(download.tooShort)
        assertNotNull(download.avgMBs)
    }

    @Test fun interruptedDownloadsHaveNoAverage() {
        assertNull(download.copy(cancelled = true).avgMBs)
        assertNull(download.copy(err = "中断").avgMBs)
    }

    @Test fun twoSuccessesUseTheMidpoint() {
        fun sample(ms: Long) = LatencySample(true, ms, ms, 204, null)
        assertEquals(150L, LatencyResult(2, 2, listOf(sample(200), sample(100))).medTtfb)
    }

    @Test fun incompleteVideoCannotBeClassifiedAsSmooth() {
        val seg = SegmentRecord("", 6.0, 2000, 0, 10, 30, 200, true, null)
        val short = HlsResult(100, 0, listOf(seg), 2000, 6.0, null)
        assertFalse(short.finished)
        assertNull(short.copy(segments = listOf(seg.copy(doneMs = 0))).segThroughputMbps)
    }

    @Test fun neverScheduleAnUnselectedStage() {
        val ids = listOf(2, 1, 3, 4)
        assertEquals(Phase.ChooseNext(emptyList(), listOf(2, 1)), RunPlan(runVideo = true).candidates(ids))
        assertEquals(Phase.ChooseNext(listOf(2, 1, 3), emptyList()), RunPlan(runSustained = true).candidates(ids))
        assertEquals(64_000_000L, Stage.SUSTAIN.byteLimit(200_000_000))
        assertEquals(51L, Stage.VIDEO.byteLimit(51))
        assertEquals(0L, Stage.QUICK.byteLimit(-1))
    }

    @Test fun utf8SurvivesShortNetworkReads() = kotlinx.coroutines.runBlocking {
        val yaml = "proxies: [测试线路 🇯🇵]"
        val bytes = yaml.toByteArray()
        val input = object : java.io.ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, 1)
        }
        assertEquals(yaml to bytes.size.toLong(), SubscriptionFetcher.readSubscription(input))
    }
}
