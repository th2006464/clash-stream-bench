package com.csbench.app.bench

import com.csbench.app.data.*
import com.csbench.app.report.reportName
import com.csbench.app.report.writePng
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream

class ComparisonTest {
    private fun download(speed: Int, seconds: Int = 3) =
        DownloadResult(200, speed * 1_000_000L * seconds, 0, 200, 1000L * seconds,
            List(seconds) { speed * 1_000_000L }, false, null, null)

    @Test fun filterSelectionOnlyChangesDisplayedRows() {
        val nodes = listOf("HK 1", "hk 2", "JP", "HK 到期", "HK inactive").mapIndexed { i, s ->
            NodeUi(NodeMeta(i, s, "vless", i != 4, ""), i == 0 || i == 2, i == 3)
        }
        val ids = filterNodes(nodes, "HK   VLess", false, true).map { it.meta.index }.toSet()
        assertEquals(setOf(0, 1), ids)
        fun selected(action: Selection) = selectVisible(nodes, ids, action).filter { it.selected }.map { it.meta.index }
        assertEquals(listOf(0,1,2), selected(Selection.ALL))
        assertEquals(listOf(1,2), selected(Selection.INVERT))
        assertEquals(listOf(2), selected(Selection.CLEAR))
        assertEquals(2, filterNodes(nodes, "", true, false).size)
    }

    @Test fun noDuplicateDestinations() {
        assertEquals(1, sources("https://EXAMPLE.org", "https://example.org./b", true).size)
        assertEquals(2, sources("https://a.org","https://b.org",true).size)
        assertEquals(1, sources("https://a.org","https://b.org",false).size)
        assertNull(sourceHost("http://a.org"))
        assertNull(sourceHost("https://user@a.org"))
    }

    @Test fun zeroProbesStillAdmitSecondaryDownload() {
        val failed = LatencyResult(1,0,listOf(LatencySample(false,null,null,403,"拒绝")))
        val lat = combineLatency(listOf(failed, failed))
        val result = NodeResults(latency = lat, quick = download(1).copy(err="拒绝"), quickB = download(6), dual = true)
        assertEquals(listOf("A","B"), lat.samples.map { it.source })
        assertEquals(0, lat.okCount)
        assertEquals("仅 B 有效", result.reading.label)
        assertEquals(6.0, result.quickCheck.avgMBs!!, 0.001)
        assertEquals(6_000_000L, result.reading.peak)
    }

    @Test fun crossCheckAveragesSourcesAndFlagsDifference() {
        val r = NodeResults(quick = download(5,1), quickB = download(10), dual = true, sustain = download(50,2))
        assertFalse(r.reading.sustained)
        assertEquals("源间差异大",r.reading.label)
        assertEquals(7.5, r.reading.avgMBs!!, 0.001)
        assertEquals(listOf(7_500_000L,10_000_000L,10_000_000L),r.reading.chart)
        assertEquals(10_000_000L,r.reading.peak)
        val full = r.copy(sustainB = download(7,4)).reading
        assertTrue(full.sustained)
        assertEquals(7.0,full.avgMBs!!,0.001)
    }

    @Test fun onlyStableNumericUpgrades() {
        assertTrue(newerVersion("0.10.1","0.9.9"))
        assertFalse(newerVersion("0.2.0","0.2.0"))
        assertFalse(newerVersion("0.1.9","0.2.0"))
        assertThrows(IllegalArgumentException::class.java) { newerVersion("0.2.1-dev","0.2.0") }
        assertThrows(IllegalArgumentException::class.java) { Release("0.2.1",1000,"") }
        assertThrows(IllegalArgumentException::class.java) { Release("0.2.1",100_000_001,"a".repeat(64)) }
    }

    @Test fun reportNamesDefaultToAnonymousAndFilterSensitiveLabels() {
        assertEquals("节点 8", reportName("Tokyo",7,true))
        assertEquals("Tokyo", reportName("Tokyo",7,false))
        listOf("https://x.com/sub","192.0.2.1","user@home","a?token=123","test.example.org").forEach {
            assertEquals("节点 1", reportName(it,0,false))
        }
    }

    @Test fun decodePngAtMaximumRowCount() {
        val out = ByteArrayOutputStream()
        val height = 210 + 256*94 + 142
        writePng(out, 32, height) { send ->
            repeat(height) { y -> send(IntArray(32) { x -> (x shl 16) or y }) }
        }
        val data = DataInputStream(out.toByteArray().inputStream())
        assertEquals(0x89504e470d0a1a0aUL.toLong(), data.readLong())
        val pixels = ByteArrayOutputStream()
        while (data.available() > 0) {
            val n = data.readInt()
            val tag = ByteArray(4).also { data.readFully(it) }
            val bytes = ByteArray(n).also { data.readFully(it) }
            assertEquals(CRC32().apply { update(tag); update(bytes) }.value.toInt(), data.readInt())
            when (String(tag)) {
                "IHDR" -> {
                    val header = DataInputStream(bytes.inputStream())
                    assertEquals(32, header.readInt())
                    assertEquals(height, header.readInt())
                }
                "IDAT" -> pixels.write(bytes)
                "IEND" -> assertEquals(0, data.available())
                else -> fail("unexpected PNG chunk")
            }
        }
        val raw = InflaterInputStream(pixels.toByteArray().inputStream()).use { it.readBytes() }
        assertEquals(height * (1+32*3), raw.size)
        assertEquals(listOf(31, (height-1) shr 8, (height-1) and 255), raw.takeLast(3).map { it.toInt() and 255 })
    }
}
