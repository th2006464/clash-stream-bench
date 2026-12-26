package com.csbench.app.data

import java.net.HttpURLConnection
import java.net.URL
import java.net.Proxy
import java.io.ByteArrayOutputStream
import java.io.InputStream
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
            val url = runCatching { URL(urlText.trim()) }.getOrNull() ?: error("订阅地址格式无效")
            if (!url.protocol.equals("https", ignoreCase = true)) {
                throw IllegalArgumentException("订阅链接必须是 HTTPS")
            }
            require(url.host.isNotBlank() && url.userInfo == null) { "订阅地址无效" }
            val conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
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
                conn.inputStream.use { readSubscription(it) }
            } catch (_: java.io.IOException) {
                error("订阅读取失败，请检查地址和网络后重试")
            } finally {
                conn.disconnect()
            }
        }
    }

    // 先收齐原始字节，避免中文和 emoji 在网络分块边界被拆成乱码。
    suspend fun readSubscription(input: InputStream): Pair<String, Long> {
        val buf = ByteArray(16 * 1024)
        val out = ByteArrayOutputStream()
        while (true) {
            coroutineContext.ensureActive()
            val n = input.read(buf)
            if (n < 0) break
            check(out.size() + n <= MAX_BYTES) { "订阅内容超过 2 MiB 上限" }
            out.write(buf, 0, n)
        }
        check(out.size() > 0) { "订阅内容为空" }
        return out.toString("UTF-8").removePrefix("\uFEFF") to out.size().toLong()
    }
}
