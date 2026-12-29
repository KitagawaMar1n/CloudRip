package marin.cloudrip.download

import marin.cloudrip.ui.g

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import marin.cloudrip.MainActivity
import marin.cloudrip.R
import marin.cloudrip.core.DownloadTask
import marin.cloudrip.core.TaskStatus
import java.util.Locale
import kotlin.math.abs

/** 下载通知的渠道、进度通知、完成/失败通知统一在这里构建 */
object DownloadNotifier {

    const val CHANNEL_ID = "cloudrip_downloads"
    const val PROGRESS_ID = 0x434C01

    /** 建渠道；每次发通知前都可安全重复调用 */
    fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val ch = NotificationChannel(
                CHANNEL_ID,
                g("下载任务", "Downloads"),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = g("显示下载进度、完成与失败提醒", "Shows download progress, completion, and failure alerts")
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(ch)
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var v = bytes.toDouble()
        var i = 0
        while (v >= 1024 && i < units.lastIndex) {
            v /= 1024.0
            i++
        }
        return if (i == 0) "${bytes} B" else String.format(Locale.US, "%.2f %s", v, units[i])
    }

    private fun ifNoop(ctx: Context): Intent =
        Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

    private fun tapIntent(ctx: Context): PendingIntent =
        PendingIntent.getActivity(
            ctx,
            1,
            ifNoop(ctx),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun pauseAllIntent(ctx: Context): PendingIntent =
        PendingIntent.getBroadcast(
            ctx,
            2,
            Intent(ctx, DownloadActionReceiver::class.java).setAction(ACTION_PAUSE_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    const val ACTION_PAUSE_ALL = "marin.cloudrip.action.PAUSE_ALL"

    /** 只要还有排队/进行中的任务就保持一条聚合进度通知 */
    fun buildProgress(ctx: Context, tasks: List<DownloadTask>): Notification {
        ensureChannel(ctx)
        val running = tasks.filter { it.status == TaskStatus.RUNNING }
        val queued = tasks.filter { it.status == TaskStatus.QUEUED }
        val active = running + queued
        val doneCount = tasks.count { it.status == TaskStatus.DONE }

        val totalBytes = active.sumOf { if (it.totalBytes > 0) it.totalBytes else 0L }
        val doneBytes = active.sumOf { it.downloaded }
        val speed = running.sumOf { it.speed }
        val anyUnknown = active.any { it.totalBytes <= 0 }

        val title = when {
            running.size == 1 -> running.first().fileName
            running.isNotEmpty() -> g("正在下载 ${running.size} 个任务", "Downloading ${running.size} tasks")
            else -> g("等待下载（${queued.size} 个排队）", "Waiting to download (${queued.size} queued)")
        }

        val parts = ArrayList<String>()
        if (totalBytes > 0) {
            parts.add("${formatBytes(doneBytes)} / ${formatBytes(totalBytes)}")
        } else if (doneBytes > 0) {
            parts.add(g("已下载 ${formatBytes(doneBytes)}", "Downloaded ${formatBytes(doneBytes)}"))
        }
        if (speed > 0) parts.add("${formatBytes(speed)}/s")
        if (queued.isNotEmpty() && running.isNotEmpty()) parts.add(g("排队 ${queued.size}", "${queued.size} queued"))
        if (doneCount > 0) parts.add(g("已完成 $doneCount", "$doneCount completed"))
        val text = if (parts.isEmpty()) g("正在准备下载…", "Preparing download…") else parts.joinToString(" · ")

        val b = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(tapIntent(ctx))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, g("暂停全部", "Pause all"), pauseAllIntent(ctx))

        if (totalBytes > 0 && !anyUnknown) {
            val max = 1000
            val pct = ((doneBytes.toDouble() / totalBytes.toDouble()) * max).toInt().coerceIn(0, max)
            b.setProgress(max, pct, false)
                .setSubText("${
                    String.format(Locale.US, "%.1f", doneBytes * 100.0 / totalBytes)
                }%")
        } else {
            b.setProgress(0, 0, true)
        }
        return b.build()
    }

    /** 把聚合进度通知刷新到最新状态（前台服务已启动时由系统托管，这里用于同 ID 更新） */
    fun postProgress(ctx: Context, tasks: List<DownloadTask>) {
        val active = tasks.any { it.status == TaskStatus.RUNNING || it.status == TaskStatus.QUEUED }
        if (!active) return
        runCatching {
            NotificationManagerCompat.from(ctx).notify(PROGRESS_ID, buildProgress(ctx, tasks))
        }
    }

    fun cancelProgress(ctx: Context) {
        runCatching { NotificationManagerCompat.from(ctx).cancel(PROGRESS_ID) }
    }

    fun notifyDone(ctx: Context, task: DownloadTask) {
        ensureChannel(ctx)
        val done = task.downloaded.coerceAtLeast(0)
        val sizeText = if (done > 0) " · ${formatBytes(done)}" else ""
        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download_done)
            .setContentTitle(g("下载完成", "Download complete"))
            .setContentText(task.fileName + sizeText)
            .setContentIntent(tapIntent(ctx))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(notificationId(task), n) }
    }

    fun notifyFailed(ctx: Context, task: DownloadTask) {
        ensureChannel(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(g("下载失败", "Download failed"))
            .setContentText(task.fileName + (task.error?.let { g("：$it", ": $it") } ?: ""))
            .setContentIntent(tapIntent(ctx))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(notificationId(task) + 7, n) }
    }

    private fun notificationId(task: DownloadTask): Int = 0x1000 + abs(task.id.hashCode() % 0x5000)
}

/** 通知栏「暂停全部」按钮的接收器 */
class DownloadActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == DownloadNotifier.ACTION_PAUSE_ALL) {
            DownloadEngine.pauseAll()
        }
    }
}

/**
 * 下载前台服务：有任务在跑时把本应用提为前台（dataSync），持续刷新聚合进度通知，
 * 全部任务结束/暂停后自动撤掉进度通知并退出。
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var inForeground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DownloadNotifier.ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val tasks = DownloadEngine.tasks.value
        try {
            val n = DownloadNotifier.buildProgress(this, tasks)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    DownloadNotifier.PROGRESS_ID,
                    n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(DownloadNotifier.PROGRESS_ID, n)
            }
            inForeground = true
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (job == null) {
            job = scope.launch {
                val prev = HashMap<String, TaskStatus>()
                DownloadEngine.tasks.collect { list ->
                    // 1) 状态迁移：完成 / 失败 各发一条独立通知
                    if (prev.isNotEmpty()) {
                        for (t in list) {
                            val old = prev[t.id] ?: continue
                            if (old == t.status) continue
                            when (t.status) {
                                TaskStatus.DONE -> DownloadNotifier.notifyDone(this@DownloadService, t)
                                TaskStatus.FAILED -> DownloadNotifier.notifyFailed(this@DownloadService, t)
                                else -> Unit
                            }
                        }
                    }
                    prev.clear()
                    for (t in list) prev[t.id] = t.status

                    // 2) 刷新聚合进度；没有活动任务就收工
                    val active = list.any {
                        it.status == TaskStatus.RUNNING || it.status == TaskStatus.QUEUED
                    }
                    if (active) {
                        DownloadNotifier.postProgress(this@DownloadService, list)
                    } else {
                        finish()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun finish() {
        if (inForeground) {
            inForeground = false
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            }
        }
        DownloadNotifier.cancelProgress(this)
        stopSelf()
    }

    override fun onDestroy() {
        job = null
        scope.cancel()
        super.onDestroy()
    }
}