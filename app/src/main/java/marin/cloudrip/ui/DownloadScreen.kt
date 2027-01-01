package marin.cloudrip.ui
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

import android.widget.Toast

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
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.RemoveRedEye
import androidx.compose.material.icons.outlined.Share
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import marin.cloudrip.core.DownloadTask
import marin.cloudrip.core.TaskStatus
import marin.cloudrip.core.PublicStore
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
            Text(tr("还没有下载任务", "No downloads yet"), style = MaterialTheme.typography.titleMedium)
            Text(
                tr("去「解析」页粘贴一个链接试试", "Try pasting a link on the Resolve tab"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        return
    }

    val activeCount = tasks.count { it.status == TaskStatus.RUNNING || it.status == TaskStatus.QUEUED }
    val canResume = tasks.any { it.status == TaskStatus.PAUSED || it.status == TaskStatus.FAILED }
    val rows = remember(tasks) { buildRows(tasks) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "header") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PageTitle(tr("下载", "Downloads"))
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
                        Text(tr("全部暂停", "Pause all"))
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
                        Text(tr("全部开始", "Start all"))
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(
                        onClick = { tasks.map { it.id }.forEach { DownloadEngine.remove(it) } },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Icon(Icons.Outlined.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(tr("删除全部", "Delete all"), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }

        items(
            rows,
            key = { row ->
                when (row) {
                    is RowItem.Single -> row.task.id
                    is RowItem.Group -> "group-" + row.id
                }
            },
        ) { row ->
            when (row) {
                is RowItem.Single -> TaskCard(row.task, modifier = Modifier.animateItem())
                is RowItem.Group -> GroupCard(row, modifier = Modifier.animateItem())
            }
        }
    }
}

private sealed interface RowItem {
    data class Single(val task: DownloadTask) : RowItem
    data class Group(val id: String, val name: String, val tasks: List<DownloadTask>) : RowItem
}

/** 把任务列表整理成「单条 / 折叠分组」的有序行；分组出现在其第一个任务原来的位置 */
private fun buildRows(tasks: List<DownloadTask>): List<RowItem> {
    val order = ArrayList<Pair<String, Any>>()
    val groups = LinkedHashMap<String, MutableList<DownloadTask>>()
    val names = HashMap<String, String>()
    for (t in tasks) {
        if (t.groupId.isBlank()) {
            order.add("s" to t)
        } else {
            if (!groups.containsKey(t.groupId)) {
                groups[t.groupId] = ArrayList()
                names[t.groupId] = t.groupName.ifBlank { g("批量下载", "Batch download") }
                order.add("g" to t.groupId)
            }
            groups[t.groupId]!!.add(t)
        }
    }
    return order.map { (kind, value) ->
        if (kind == "s") RowItem.Single(value as DownloadTask)
        else {
            val gid = value as String
            RowItem.Group(gid, names[gid] ?: g("批量下载", "Batch download"), groups[gid].orEmpty())
        }
    }
}

@Composable
private fun GroupCard(g: RowItem.Group, modifier: Modifier = Modifier) {
    var expanded by rememberSaveable(g.id) { mutableStateOf(true) }
    val done = g.tasks.count { it.status == TaskStatus.DONE }
    val totalSize = g.tasks.sumOf { if (it.totalBytes > 0) it.totalBytes else it.downloaded }
    val allDone = done == g.tasks.size
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.large)
                .clickable { expanded = !expanded },
            shape = MaterialTheme.shapes.large,
            color = if (allDone) MaterialTheme.colorScheme.surfaceContainerHigh
            else MaterialTheme.colorScheme.secondaryContainer,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = if (expanded) Icons.Outlined.FolderOpen else Icons.Outlined.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = g.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = tr("${g.tasks.size} 个文件 · 已完成 $done · ${formatSize(totalSize)}", "${g.tasks.size} files · $done done · ${formatSize(totalSize)}"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) tr("收起", "Collapse") else tr("展开", "Expand"),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(bouncySpring()) + fadeIn(tween(140)),
            exit = shrinkVertically(tween(180)) + fadeOut(tween(100)),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                g.tasks.forEach { t -> TaskCard(t) }
            }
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
                        contentDescription = tr("暂停", "Pause"),
                        onClick = { DownloadEngine.pause(t.id) },
                    )
                    TaskStatus.PAUSED, TaskStatus.FAILED -> CardActionButton(
                        icon = Icons.Outlined.PlayArrow,
                        contentDescription = tr("继续", "Resume"),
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
                if (t.status == TaskStatus.DONE && !t.savedPath.isNullOrBlank() && java.io.File(t.savedPath!!).isDirectory) {
                    Text(
                        tr("已导出到 下载/CloudRip/${t.fileName}", "Exported to Download/CloudRip/${t.fileName}"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                } else if (t.status == TaskStatus.DONE && !t.savedPath.isNullOrBlank()) {
                    val ctx = LocalContext.current
                    if (isPreviewable(t.fileName)) {
                        TextButton(
                            onClick = {
                                val u = PublicStore.uriOf(ctx, t.savedPath!!)?.toString()
                                if (u != null) PreviewActivity.launch(ctx, u, t.fileName)
                                else Toast.makeText(ctx, g("无法打开预览", "Unable to open preview"), Toast.LENGTH_SHORT).show()
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Icon(
                                Icons.Outlined.RemoveRedEye,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(2.dp))
                            Text(tr("预览", "Preview"))
                        }
                    }
                    TextButton(
                        onClick = {
                            if (!PublicStore.openFile(ctx, t.savedPath!!, t.fileName)) {
                                Toast.makeText(ctx, g("没有可打开此文件的应用", "No app can open this file"), Toast.LENGTH_SHORT).show()
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Icon(
                            Icons.Outlined.OpenInNew,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(2.dp))
                        Text(tr("打开", "Open"))
                    }
                    TextButton(
                        onClick = {
                            if (!PublicStore.shareFile(ctx, t.savedPath!!, t.fileName)) {
                                Toast.makeText(ctx, g("分享失败", "Share failed"), Toast.LENGTH_SHORT).show()
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Share,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(2.dp))
                        Text(tr("分享", "Share"))
                    }
                }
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
                        if (t.status == TaskStatus.DONE) tr("移除", "Remove") else tr("删除", "Delete"),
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
    val kind = when {
        t.magnet -> g("磁力 · ", "Magnet · ")
        t.engineId.isNotBlank() -> "Gopeed · "
        else -> ""
    }
    return when (t.status) {
        TaskStatus.QUEUED -> kind + g("排队中 · $size", "Queued · $size")
        TaskStatus.RUNNING -> kind + g("下载中 · $size", "Downloading · $size")
        TaskStatus.PAUSED -> kind + g("已暂停 · $size", "Paused · $size")
        TaskStatus.DONE -> kind + g("已完成 · ${formatSize(if (t.totalBytes > 0) t.totalBytes else t.downloaded)}", "Completed · ${formatSize(if (t.totalBytes > 0) t.totalBytes else t.downloaded)}")
        TaskStatus.FAILED -> g("失败：${t.error ?: "未知错误"}", "Failed: ${t.error ?: "Unknown error"}")
    }
}

/** 运行中的速度行：速度 · 剩余时间 · 线程数 */
private fun runningInfo(t: DownloadTask): String {
    val parts = ArrayList<String>()
    val sp = formatSpeed(t.speed)
    if (sp.isNotEmpty()) parts.add(sp)
    if (t.speed > 0 && t.totalBytes > t.downloaded) {
        val remainSec = (t.totalBytes - t.downloaded) / t.speed
        parts.add(g("剩余 ${formatDuration(remainSec)}", "${formatDuration(remainSec)} left"))
    }
    if (t.magnet || t.engineId.isNotBlank()) {
        parts.add(g("Gopeed 内核", "Gopeed core"))
    } else {
        val threadCount = if (t.segments.isNotEmpty()) t.segments.size else 1
        parts.add(g("$threadCount 线程", "$threadCount threads"))
    }
    return parts.joinToString(" · ")
}

private fun downloadedLine(t: DownloadTask): String {
    val pct = if (t.progress >= 0f) " · ${(t.progress * 100).toInt()}%" else ""
    val total = if (t.totalBytes > 0) " / ${formatSize(t.totalBytes)}" else ""
    return g("已下载 ${formatSize(t.downloaded)}$total$pct", "Downloaded ${formatSize(t.downloaded)}$total$pct")
}

private fun formatDuration(seconds: Long): String {
    if (seconds < 60) return g("${seconds}秒", "${seconds}s")
    val m = seconds / 60
    val s = seconds % 60
    if (m < 60) return g("${m}分${s}秒", "${m}m ${s}s")
    val h = m / 60
    return g("${h}时${m % 60}分", "${h}h ${m % 60}m")
}