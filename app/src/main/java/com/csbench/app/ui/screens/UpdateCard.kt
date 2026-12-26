package com.csbench.app.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import com.csbench.app.BuildConfig
import com.csbench.app.bench.Format
import com.csbench.app.data.Release
import com.csbench.app.data.downloadUpdate
import com.csbench.app.data.latestRelease
import com.csbench.app.ui.components.SectionCard
import com.csbench.app.ui.theme.csColors
import kotlinx.coroutines.*
import java.io.File

@Composable
fun UpdateCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("手动检查 GitHub 正式版。安装前请先导出测速结果。") }
    var release by remember { mutableStateOf<Release?>(null) }
    var task by remember { mutableStateOf<Job?>(null) }
    var percent by remember { mutableIntStateOf(0) }
    var ready by remember { mutableStateOf<File?>(null) }
    fun install() {
        val apk = ready ?: return
        if (!apk.isFile) {
            message = "安装包已被系统清理，请重新下载。"
            ready = null
            return
        }
        try {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", apk)
            ctx.startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            message = "已校验安装包，请在系统界面确认更新。"
        } catch (_: Exception) {
            message = "无法打开安装界面，请检查系统安装权限。"
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (ctx.packageManager.canRequestPackageInstalls()) install()
        else message = "尚未允许安装。可再次点安装，在系统设置中授权。"
    }
    fun requestInstall() {
        if (ctx.packageManager.canRequestPackageInstalls()) install()
        else try {
            permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")))
        } catch (_: Exception) {
            message = "请前往系统设置，允许本应用安装更新。"
        }
    }
    SectionCard {
        Text("应用更新 · v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.headlineMedium)
        Text(message, style = MaterialTheme.typography.bodyMedium, color = csColors().textSecondary)
        val update = release
        if (task != null) {
            if (update != null) {
                LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
                Text("已下载 $percent% · 离开设置将取消下载")
            }
            TextButton(onClick = { task?.cancel() }) { Text("取消") }
        } else {
            TextButton(onClick = {
                if (ready != null) requestInstall()
                else task = scope.launch {
                    try {
                        if (update == null) {
                            message = "正在检查更新…"
                            val latest = withContext(Dispatchers.IO) {
                                try {
                                    latestRelease()
                                } catch (_: java.io.IOException) {
                                    delay(750)
                                    latestRelease()
                                }
                            }
                            release = latest
                            message = if (latest == null) "当前已是最新版本。"
                            else "发现 v${latest.version} · ${Format.bytes(latest.size)}。系统可能要求允许本应用安装更新。"
                        } else {
                            message = "正在下载并校验 v${update.version}…"
                            percent = 0
                            ready = withContext(Dispatchers.IO) { downloadUpdate(ctx, update) { percent = it } }
                            requestInstall()
                        }
                    } catch (e: CancellationException) {
                        message = "已取消"
                        throw e
                    } catch (_: IllegalArgumentException) {
                        release = null
                        message = "版本、文件或签名校验失败，已阻止安装。请重新检查。"
                    } catch (_: Exception) {
                        release = null
                        message = if (update == null) "暂时无法获取版本。请检查 GitHub 连接，稍后重试。"
                        else "下载未完成，请检查网络及存储空间后重新检查更新。"
                    } finally {
                        task = null
                    }
                }
            }) {
                Text(when {
                    ready != null -> "安装更新"
                    update != null -> "下载并安装"
                    else -> "检查更新"
                })
            }
        }
    }
}
