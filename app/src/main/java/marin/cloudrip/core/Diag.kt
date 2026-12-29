package marin.cloudrip.core

import marin.cloudrip.ui.platformNamePlain

import marin.cloudrip.ui.g

import android.content.Context
import android.os.Build
import marin.cloudrip.download.DownloadEngine
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 诊断日志导出：把设备信息、登录状态（不含任何 Cookie 明文）、下载任务摘要、
 * 解析历史摘要、最近一次崩溃堆栈写成纯文本并调用系统分享。
 */
object Diag {

    private fun fmt(ts: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ts))

    fun build(ctx: Context): String {
        val sb = StringBuilder()
        sb.appendLine(g("CloudRip 诊断日志", "CloudRip diagnostics"))
        sb.appendLine(g("生成时间: ${fmt(System.currentTimeMillis())}", "Generated: ${fmt(System.currentTimeMillis())}"))
        sb.appendLine(g("版本: ${UpdateChecker.currentVersion(ctx)} (${ctx.packageName})", "Version: ${UpdateChecker.currentVersion(ctx)} (${ctx.packageName})"))
        sb.appendLine(g("系统: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", "System: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"))
        sb.appendLine(g("设备: ${Build.MANUFACTURER} ${Build.MODEL}", "Device: ${Build.MANUFACTURER} ${Build.MODEL}"))
        sb.appendLine()

        val loginPlatforms = Platform.values()
            .filter { it != Platform.DIRECT && it != Platform.UNKNOWN && it != Platform.EMPTY && it != Platform.MAGNET }
            .filter { SessionStore.isLoggedIn(it) }
            .joinToString(", ") { platformNamePlain(it) }
        sb.appendLine(g("== 已登录平台: ${loginPlatforms.ifEmpty { "无" }}", "== Signed-in platforms: ${loginPlatforms.ifEmpty { "none" }}"))

        val tasks = DownloadEngine.tasks.value
        sb.appendLine(g("== 下载任务（共 ${tasks.size} 条，展示最近 30 条）", "== Download tasks (${tasks.size} total, latest 30 shown)"))
        tasks.take(30).forEach { t ->
            val err = t.error?.take(120)?.replace('\n', ' ').orEmpty()
            sb.appendLine("${t.status} | ${t.fileName.take(60)} | ${t.downloaded}/${t.totalBytes} | ${if (t.hls) "HLS" else ""}${if (t.mergeAudioUrl.isNotEmpty()) "DASH" else ""} | ${err}")
        }
        sb.appendLine()

        val history = HistoryStore.items.value
        sb.appendLine(g("== 解析历史（共 ${history.size} 条，展示最近 15 条）", "== Resolve history (${history.size} total, latest 15 shown)"))
        history.take(15).forEach { h ->
            sb.appendLine("${if (h.bookmarked) "★ " else ""}${h.platform} | ${h.title.take(50)} | ${h.url.take(100)}")
        }
        sb.appendLine()

        sb.appendLine(g("== 最近一次崩溃", "== Last crash"))
        val crash = File(ctx.filesDir, "crash/last_crash.txt")
        if (crash.exists()) {
            val text = runCatching { crash.readText() }.getOrDefault("")
            sb.appendLine(text.takeLast(4000))
        } else {
            sb.appendLine(g("无", "None"))
        }
        return sb.toString()
    }

    /** 写入 filesDir/diag 并弹出系统分享面板，返回是否成功唤起 */
    fun share(ctx: Context): Boolean = runCatching {
        val dir = File(ctx.filesDir, "diag").apply { mkdirs() }
        val f = File(dir, "cloudrip-log-${System.currentTimeMillis()}.txt")
        f.writeText(build(ctx))
        PublicStore.shareFile(ctx, f.absolutePath, f.name)
    }.getOrDefault(false)
}