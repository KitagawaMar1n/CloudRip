package marin.cloudrip.crash

import android.app.Application
import android.content.Intent
import android.os.Build
import android.util.Log
import marin.cloudrip.ui.g
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 全局未捕获异常处理：把崩溃堆栈写到 filesDir/crash/last_crash.txt 并打开 CrashActivity 展示 */
object CrashHandler {

    const val CRASH_FILE = "last_crash.txt"

    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val text = buildReport(app, thread, error)
                val file = File(File(app.filesDir, "crash").apply { mkdirs() }, CRASH_FILE)
                file.writeText(text)
                val intent = Intent(app, CrashActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    putExtra("path", file.absolutePath)
                }
                app.startActivity(intent)
            }
            runCatching { Thread.sleep(350) }
            previous?.uncaughtException(thread, error)
        }
    }

    fun crashFile(app: Application): File = File(File(app.filesDir, "crash"), CRASH_FILE)

    private fun buildReport(app: Application, thread: Thread, error: Throwable): String {
        val sw = StringWriter()
        error.printStackTrace(PrintWriter(sw))
        val version = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "?"
        }.getOrDefault("?")
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        return buildString {
            appendLine(g("时间：$time", "Time: $time"))
            appendLine(g("版本：CloudRip v$version (${app.packageName})", "Version: CloudRip v$version (${app.packageName})"))
            appendLine(g("设备：${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", "Device: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"))
            appendLine(g("线程：${thread.name}", "Thread: ${thread.name}"))
            appendLine()
            append(sw.toString())
        }
    }
}