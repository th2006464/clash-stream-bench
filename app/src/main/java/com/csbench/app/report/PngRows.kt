package com.csbench.app.report

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/** 按行流式生成不透明 RGB PNG。最多 256 个节点也只需保留一个绘制区域。 */
internal fun writePng(output: OutputStream, width: Int, height: Int, draw: ((IntArray) -> Unit) -> Unit) {
    require(width > 0 && height > 0)
    val stream = DataOutputStream(output.buffered())
    fun chunk(name: String, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        val tag = name.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply { update(tag); update(bytes, offset, length) }
        stream.writeInt(length)
        stream.write(tag)
        stream.write(bytes, offset, length)
        stream.writeInt(crc.value.toInt())
    }
    stream.writeLong(0x89504e470d0a1a0aUL.toLong())
    val header = ByteArrayOutputStream()
    DataOutputStream(header).apply {
        writeInt(width)
        writeInt(height)
        write(byteArrayOf(8, 2, 0, 0, 0))
    }
    chunk("IHDR", header.toByteArray())
    val chunks = object : OutputStream() {
        override fun write(value: Int) = chunk("IDAT", byteArrayOf(value.toByte()))
        override fun write(b: ByteArray, off: Int, len: Int) = chunk("IDAT", b, off, len)
    }
    val deflater = Deflater(Deflater.BEST_SPEED)
    try {
        val encoder = DeflaterOutputStream(chunks, deflater, 32768)
        val row = ByteArray(1 + 3 * width) // 第一个字节为 0，即不做行滤波
        var rows = 0
        draw { colors ->
            require(colors.size == width && ++rows <= height)
            var i = 1
            for (c in colors) {
                row[i++] = (c ushr 16).toByte()
                row[i++] = (c ushr 8).toByte()
                row[i++] = c.toByte()
            }
            encoder.write(row)
        }
        require(rows == height)
        encoder.finish()
    } finally {
        deflater.end()
    }
    chunk("IEND", byteArrayOf())
    stream.flush()
}

fun reportName(raw: String, index: Int, anonymous: Boolean): String {
    if (anonymous || raw.length > 256) return "节点 ${index + 1}"
    val name = raw.replace(Regex("""[\p{Cc}\p{Cf}]"""), " ").trim()
    val sensitive = Regex("""(?i)://|www\.|[a-z0-9-]+\.[a-z]{2,}|@|[?=&]|(?:\d{1,3}\.){3}\d{1,3}|:.*:|[a-z0-9_-]{24,}""")
    return if (name.isBlank() || sensitive.containsMatchIn(name)) "节点 ${index + 1}" else name
}
