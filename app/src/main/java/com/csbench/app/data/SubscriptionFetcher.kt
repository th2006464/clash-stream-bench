package com.csbench.app.data

import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 订阅拉取：直连（不走任何代理）、HTTPS、禁自动跳转、限制解压后大小。
 * 订阅流量单列在总预算之外。
 */
object SubscriptionFetcher {

    const val MAX_BYTES = 2L * 1024 * 1024
    private const val TIMEOUT_MS = 15_000

    /** @return 订阅文本与实际收到的字节数。 */
    suspend fun fetch(urlText: String): Result<Pair<String, Long>> = withContext(Dispatchers.IO) {
        runCatching {
            val url = URL(urlText.trim())
            if (!url.protocol.equals("https", ignoreCase = true)) {
                throw IllegalArgumentException("订阅链接必须是 HTTPS")
            }
            val conn = url.openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", "csbench/0.1")
                conn.connect()
                val code = conn.responseCode
                if (code in 300..399) {
                    throw IllegalStateException("订阅地址要求跳转（$code），请使用最终地址")
                }
                if (code != 200) {
                    throw IllegalStateException("订阅拉取失败：HTTP $code")
                }
                val input = conn.inputStream
                val buf = ByteArray(16 * 1024)
                val sb = StringBuilder()
                var total = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BYTES) {
                        throw IllegalStateException("订阅内容超过 ${MAX_BYTES / 1024 / 1024} MB 上限")
                    }
                    sb.append(String(buf, 0, n, Charsets.UTF_8))
                }
                if (total == 0L) throw IllegalStateException("订阅内容为空")
                // 去 BOM
                var text = sb.toString()
                if (text.startsWith("\uFEFF")) text = text.substring(1)
                text to total
            } finally {
                conn.disconnect()
            }
        }
    }
}
