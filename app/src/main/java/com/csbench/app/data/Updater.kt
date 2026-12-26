package com.csbench.app.data

import android.content.Context
import android.content.pm.PackageManager
import com.csbench.app.BuildConfig
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

private const val REPO = "th2006464/clash-stream-bench"
private const val MAX_APK = 100_000_000L

data class Release(val version: String, val size: Long, val digest: String) {
    val url = "https://github.com/$REPO/releases/download/v$version/clash-stream-bench-v$version.apk"
    init {
        require(size in 1..MAX_APK && digest.matches(Regex("[0-9a-f]{64}")))
        versionParts(version)
    }
}

private fun versionParts(name: String): List<Int> {
    require(name.matches(Regex("""\d{1,6}\.\d{1,6}\.\d{1,6}""")))
    return name.split('.').map { it.toInt() }
}

fun newerVersion(remote: String, installed: String): Boolean =
    versionParts(remote).zip(versionParts(installed)).firstOrNull { (x, y) -> x != y }
        ?.let { (x, y) -> x > y } ?: false

private fun <T> get(url: String, body: (HttpsURLConnection) -> T): T {
    val conn = URL(url).openConnection() as HttpsURLConnection
    try {
        conn.setRequestProperty("User-Agent", "Clash-Stream-Bench/${BuildConfig.VERSION_NAME}")
        conn.useCaches = false
        conn.connectTimeout = 12_000
        conn.readTimeout = 20_000
        if (conn.responseCode != 200 || conn.url.protocol != "https") throw java.io.IOException()
        return body(conn)
    } finally {
        conn.disconnect()
    }
}

fun latestRelease(): Release? = get("https://api.github.com/repos/$REPO/releases/latest") { conn ->
    val json = conn.inputStream.bufferedReader().use { reader ->
        val data = StringBuilder()
        val buf = CharArray(8192)
        while (true) {
            val n = reader.read(buf)
            if (n == -1) break
            require(data.length + n <= 1_000_000)
            data.append(buf, 0, n)
        }
        JSONObject(data.toString())
    }
    require(!json.getBoolean("draft") && !json.getBoolean("prerelease"))
    val tag = json.getString("tag_name")
    require(tag.startsWith("v"))
    val version = tag.drop(1)
    if (!newerVersion(version, BuildConfig.VERSION_NAME)) return@get null
    val assets = json.getJSONArray("assets")
    val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
        .single { it.getString("name") == "clash-stream-bench-$tag.apk" }
    val release = Release(version, apk.getLong("size"), apk.getString("digest").removePrefix("sha256:"))
    require(apk.getString("browser_download_url") == release.url)
    release
}

@Suppress("DEPRECATION")
private fun verifyArchive(ctx: Context, apk: File, release: Release) {
    val pm = ctx.packageManager
    val flags = if (android.os.Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES
    val local = pm.getPackageInfo(ctx.packageName, flags)
    val candidate = requireNotNull(pm.getPackageArchiveInfo(apk.path, flags))
    require(candidate.packageName == ctx.packageName && candidate.versionName == release.version)
    if (android.os.Build.VERSION.SDK_INT >= 28) {
        require(candidate.longVersionCode > local.longVersionCode)
        val trusted = requireNotNull(local.signingInfo?.apkContentsSigners).single()
        require(requireNotNull(candidate.signingInfo?.apkContentsSigners).single() == trusted)
    } else {
        require(candidate.versionCode > local.versionCode)
        val trusted = requireNotNull(local.signatures).single()
        require(requireNotNull(candidate.signatures).single() == trusted)
    }
}

suspend fun downloadUpdate(ctx: Context, release: Release, progress: (Int) -> Unit): File {
    val job = currentCoroutineContext()
    val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
    val part = File.createTempFile("download", ".apk", dir)
    val apk = File(dir, "v${release.version}.apk")
    try {
        val hash = MessageDigest.getInstance("SHA-256")
        var size = 0L
        get(release.url) { conn ->
            conn.inputStream.use { input ->
                part.outputStream().buffered().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        job.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        size += n
                        require(size <= release.size)
                        hash.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                        progress((size * 100 / release.size).toInt())
                    }
                }
            }
        }
        val digest = hash.digest().joinToString("") { "%02x".format(it) }
        require(size == release.size && digest == release.digest)
        verifyArchive(ctx, part, release)
        job.ensureActive()
        check(part.renameTo(apk))
        return apk
    } finally {
        part.delete()
    }
}
