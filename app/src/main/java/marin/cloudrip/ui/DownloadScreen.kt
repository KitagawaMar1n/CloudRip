package marin.cloudrip.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import marin.cloudrip.core.DownloadTask
import marin.cloudrip.core.TaskStatus
import marin.cloudrip.download.DownloadEngine
import marin.cloudrip.util.formatSize
import marin.cloudrip.util.formatSpeed

@Composable
fun DownloadScreen() {
    val tasks by DownloadEngine.tasks.collectAsState()

    if (tasks.isEmpty()) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Outlined.Download,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.outline,
                modifier = Modifier.size(56.dp),
            )
            Spacer(Modifier.size(12.dp))
            Text("还没有下载任务", style = MaterialTheme.typography.titleMedium)
            Text(
                "去「解析」页粘贴一个链接试试",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        return
    }

    val activeCount = tasks.count { it.status == TaskStatus.RUNNING || it.status == TaskStatus.QUEUED }
    val canResume = tasks.any { it.status == TaskStatus.PAUSED || it.status == TaskStatus.FAILED }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "header") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PageTitle("下载")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = {
                            tasks.filter { it.status == TaskStatus.RUNNING || it.status == TaskStatus.QUEUED }
                                .forEach { DownloadEngine.pause(it.id) }
                        },
                        enabled = activeCount > 0,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Icon(Icons.Filled.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("全部暂停")
                    }
                    TextButton(
                        onClick = {
                            tasks.filter { it.status == TaskStatus.PAUSED || it.status == TaskStatus.FAILED }
                                .forEach { DownloadEngine.resume(it.id) }
                        },
                        enabled = canResume,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("全部开始")
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(
                        onClick = { tasks.map { it.id }.forEach { DownloadEngine.remove(it) } },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Icon(Icons.Outlined.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("删除全部", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }

        items(tasks, key = { it.id }) { t ->
            TaskCard(t, modifier = Modifier.animateItem())
        }
    }
}

@Composable
private fun TaskCard(t: DownloadTask, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 第一行：图标 + 文件名 + 状态 + 暂停/继续按钮
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (t.status == TaskStatus.DONE) Icons.Filled.CheckCircle else Icons.Outlined.Description,
                        contentDescription = null,
                        tint = if (t.status == TaskStatus.DONE) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        t.fileName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        statusLine(t),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (t.status == TaskStatus.FAILED) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                when (t.status) {
                    TaskStatus.RUNNING, TaskStatus.QUEUED -> CardActionButton(
                        icon = Icons.Filled.Pause,
                        contentDescription = "暂停",
                        onClick = { DownloadEngine.pause(t.id) },
                    )
                    TaskStatus.PAUSED, TaskStatus.FAILED -> CardActionButton(
                        icon = Icons.Outlined.PlayArrow,
                        contentDescription = "继续",
                        onClick = { DownloadEngine.resume(t.id) },
                    )
                    TaskStatus.DONE -> Unit
                }
            }

            // 进度条
            val progress = t.progress
            if (progress >= 0f) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    strokeCap = StrokeCap.Round,
                )
            } else if (t.status == TaskStatus.RUNNING) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    strokeCap = StrokeCap.Round,
                )
            }

            // 速度信息（运行中）
            if (t.status == TaskStatus.RUNNING) {
                Text(
                    runningInfo(t),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // 底部：已下载大小 + 删除
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    downloadedLine(t),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { DownloadEngine.remove(t.id) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Icon(
                        Icons.Outlined.Delete,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        if (t.status == TaskStatus.DONE) "移除" else "删除",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

@Composable
private fun CardActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    FilledTonalIconButton(
        onClick = onClick,
        colors = IconButtonDefaults.filledTonalIconButtonColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
    ) {
        Icon(icon, contentDescription = contentDescription)
    }
}

private fun statusLine(t: DownloadTask): String {
    val size = if (t.totalBytes > 0) "${formatSize(t.downloaded)} / ${formatSize(t.totalBytes)}"
    else formatSize(t.downloaded)
    return when (t.status) {
        TaskStatus.QUEUED -> "排队中 · $size"
        TaskStatus.RUNNING -> "下载中 · $size"
        TaskStatus.PAUSED -> "已暂停 · $size"
        TaskStatus.DONE -> "已完成 · ${formatSize(if (t.totalBytes > 0) t.totalBytes else t.downloaded)}"
        TaskStatus.FAILED -> "失败：${t.error ?: "未知错误"}"
    }
}

/** 运行中的速度行：速度 · 剩余时间 · 线程数 */
private fun runningInfo(t: DownloadTask): String {
    val parts = ArrayList<String>()
    val sp = formatSpeed(t.speed)
    if (sp.isNotEmpty()) parts.add(sp)
    if (t.speed > 0 && t.totalBytes > t.downloaded) {
        val remainSec = (t.totalBytes - t.downloaded) / t.speed
        parts.add("剩余 ${formatDuration(remainSec)}")
    }
    val threadCount = if (t.segments.isNotEmpty()) t.segments.size else 1
    parts.add("$threadCount 线程")
    return parts.joinToString(" · ")
}

private fun downloadedLine(t: DownloadTask): String {
    val pct = if (t.progress >= 0f) " · ${(t.progress * 100).toInt()}%" else ""
    val total = if (t.totalBytes > 0) " / ${formatSize(t.totalBytes)}" else ""
    return "已下载 ${formatSize(t.downloaded)}$total$pct"
}

private fun formatDuration(seconds: Long): String {
    if (seconds < 60) return "${seconds}秒"
    val m = seconds / 60
    val s = seconds % 60
    if (m < 60) return "${m}分${s}秒"
    val h = m / 60
    return "${h}时${m % 60}分"
}