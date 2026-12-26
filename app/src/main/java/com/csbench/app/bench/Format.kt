package com.csbench.app.bench

import java.util.Locale

/** 速度与数值格式化。统一十进制单位：1 MB/s = 8 Mbps。 */
object Format {

    fun speed(bytesPerSec: Double?, mbps: Boolean): String {
        if (bytesPerSec == null || bytesPerSec <= 0.0) return "—"
        return if (mbps) {
            String.format(Locale.US, "%.1f Mbps", bytesPerSec * 8.0 / 1_000_000.0)
        } else {
            String.format(Locale.US, "%.2f MB/s", bytesPerSec / 1_000_000.0)
        }
    }

    fun mbpsFromBytesPerSec(bytesPerSec: Double): String =
        String.format(Locale.US, "%.1f Mbps", bytesPerSec * 8.0 / 1_000_000.0)

    fun bytes(n: Long): String = when {
        n >= 1_000_000_000L -> String.format(Locale.US, "%.2f GB", n / 1e9)
        n >= 1_000_000L -> String.format(Locale.US, "%.1f MB", n / 1e6)
        n >= 1_000L -> String.format(Locale.US, "%.0f KB", n / 1e3)
        else -> "$n B"
    }

    fun ms(v: Long?): String = v?.let { "$it ms" } ?: "—"

    fun sec1(v: Double?): String =
        if (v == null) "—" else String.format(Locale.US, "%.1f 秒", v)

    fun ratioPct(v: Double?): String =
        if (v == null) "—" else String.format(Locale.US, "%.1f%%", v * 100.0)

    fun pct(v: Double): String = String.format(Locale.US, "%.0f%%", v * 100.0)

    private val dateTimeFmt =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    fun date(epochMs: Long): String = dateTimeFmt.format(java.util.Date(epochMs))
}
