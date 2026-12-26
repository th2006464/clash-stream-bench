package com.csbench.app.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "settings")

/** 测试源与显示设置。只存地址与档位，不存任何订阅内容或凭据。 */
data class BenchSettings(
    val latencyUrl: String = "https://cp.cloudflare.com/generate_204",
    val downloadUrl: String = "https://proof.ovh.net/files/100Mb.dat",
    val latencyB: String = "https://www.gstatic.com/generate_204",
    val downloadB: String = "https://fsn1-speed.hetzner.com/100MB.bin",
    val hlsUrl: String = "https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_ts/master.m3u8",
    val videoBitrateKbps: Int = 10_000,
    val unitMbps: Boolean = false,
    val budgetMb: Int = 400,
    val autoSaveConfigs: Boolean = true,
) {
    val videoBitrateLabel: String get() = "${videoBitrateKbps / 1000} Mbps"
}

object SettingsStore {
    private val K_LATENCY = stringPreferencesKey("latency_url")
    private val K_DOWNLOAD = stringPreferencesKey("download_url")
    private val K_LATENCY_B = stringPreferencesKey("latency_b")
    private val K_DOWNLOAD_B = stringPreferencesKey("download_b")
    private val K_HLS = stringPreferencesKey("hls_url")
    private val K_BITRATE = intPreferencesKey("video_bitrate_kbps")
    private val K_UNIT = booleanPreferencesKey("unit_mbps")
    private val K_BUDGET = intPreferencesKey("budget_mb")
    private val K_AUTOSAVE = booleanPreferencesKey("auto_save_configs")

    // 只迁移旧版自带地址。手动设置过的其他地址照常保留。
    private fun downloadUrl(p: androidx.datastore.preferences.core.Preferences): String {
        val old = p[K_DOWNLOAD]
        return if (old == null || (old == "https://speed.cloudflare.com/__down?bytes=104857600" && p[K_DOWNLOAD_B] == null))
            BenchSettings().downloadUrl else old
    }

    fun flow(context: Context): Flow<BenchSettings> =
        context.dataStore.data.map { p ->
            BenchSettings(
                latencyUrl = p[K_LATENCY] ?: BenchSettings().latencyUrl,
                downloadUrl = downloadUrl(p),
                latencyB = p[K_LATENCY_B] ?: BenchSettings().latencyB,
                downloadB = p[K_DOWNLOAD_B] ?: BenchSettings().downloadB,
                hlsUrl = p[K_HLS] ?: BenchSettings().hlsUrl,
                videoBitrateKbps = p[K_BITRATE] ?: 10_000,
                unitMbps = p[K_UNIT] ?: false,
                budgetMb = p[K_BUDGET] ?: 400,
                autoSaveConfigs = p[K_AUTOSAVE] ?: true,
            )
        }

    suspend fun update(context: Context, transform: (BenchSettings) -> BenchSettings) {
        context.dataStore.edit { p ->
            val cur = BenchSettings(
                latencyUrl = p[K_LATENCY] ?: BenchSettings().latencyUrl,
                downloadUrl = downloadUrl(p),
                latencyB = p[K_LATENCY_B] ?: BenchSettings().latencyB,
                downloadB = p[K_DOWNLOAD_B] ?: BenchSettings().downloadB,
                hlsUrl = p[K_HLS] ?: BenchSettings().hlsUrl,
                videoBitrateKbps = p[K_BITRATE] ?: 10_000,
                unitMbps = p[K_UNIT] ?: false,
                budgetMb = p[K_BUDGET] ?: 400,
                autoSaveConfigs = p[K_AUTOSAVE] ?: true,
            )
            val next = transform(cur)
            p[K_LATENCY] = next.latencyUrl
            p[K_DOWNLOAD] = next.downloadUrl
            p[K_LATENCY_B] = next.latencyB
            p[K_DOWNLOAD_B] = next.downloadB
            p[K_HLS] = next.hlsUrl
            p[K_BITRATE] = next.videoBitrateKbps
            p[K_UNIT] = next.unitMbps
            p[K_BUDGET] = next.budgetMb
            p[K_AUTOSAVE] = next.autoSaveConfigs
        }
    }
}
