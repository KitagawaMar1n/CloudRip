package marin.cloudrip.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import marin.cloudrip.core.HistoryEntry
import marin.cloudrip.core.HistoryStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.RemoveRedEye
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import marin.cloudrip.core.LinkDetector
import marin.cloudrip.core.ParseResult
import marin.cloudrip.core.Parser
import marin.cloudrip.core.TorrentFile
import marin.cloudrip.core.Platform
import marin.cloudrip.download.DownloadEngine
import marin.cloudrip.download.GopeedEngine
import marin.cloudrip.util.formatSize

@Composable
fun ResolveScreen(sharedText: MutableStateFlow<String?>, loginVersion: Int, onLogin: (Platform) -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    val shared by sharedText.collectAsState()
    LaunchedEffect(shared) {
        val s = shared
        if (!s.isNullOrBlank()) {
            input = s
            sharedText.value = null
        }
    }

    val detected = remember(input) { LinkDetector.detect(input) }
    val passcode = remember(input) { LinkDetector.extractPasscode(input) }
    var parsing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ParseResult?>(null) }
    var hint by remember { mutableStateOf<String?>(null) }
    var openedShare by remember { mutableStateOf<ParseResult.Share?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val history by HistoryStore.items.collectAsState()

    // ---- 剪贴板识别：回到页面时若剪贴板里有可识别的分享链接，提示一键填入
    var clipboardLink by remember { mutableStateOf<String?>(null) }
    var clipboardPlatform by remember { mutableStateOf(Platform.EMPTY) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        fun checkClipboard() {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val text = runCatching {
                cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
            }.getOrNull().orEmpty()
            if (text.isBlank() || text == input) {
                clipboardLink = null
                return
            }
            val d = LinkDetector.detect(text)
            val ok = d.platform != Platform.EMPTY && d.platform != Platform.UNKNOWN && d.url != null
            if (ok) {
                clipboardLink = text
                clipboardPlatform = d.platform
            } else {
                clipboardLink = null
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) checkClipboard()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun doParse() {
        if (parsing) return
        parsing = true
        result = null
        hint = null
        scope.launch {
            val r = Parser.parse(input)
            result = r
            parsing = false
            // 记入解析历史（书签功能复用同一份记录）
            val plat = detected.platform
            when (r) {
                is ParseResult.Ready -> HistoryStore.record(detected.url ?: input.trim(), r.fileName, plat.label)
                is ParseResult.Share -> HistoryStore.record(detected.url ?: input.trim(), r.title, plat.label)
                is ParseResult.Images -> HistoryStore.record(detected.url ?: input.trim(), r.title, plat.label)
                is ParseResult.Unsupported -> HistoryStore.record(detected.url ?: input.trim(), r.message, plat.label)
                is ParseResult.Error -> HistoryStore.record(detected.url ?: input.trim(), g("解析失败：${r.message}", "Resolve failed: ${r.message}"), plat.label)
            }
        }
    }

    val currentShare = openedShare
    if (currentShare != null) {
        ShareBrowserScreen(currentShare, loginVersion = loginVersion, onLogin = onLogin, onBack = { openedShare = null })
        return
    }

    val validDetected = detected.platform != Platform.EMPTY &&
        detected.platform != Platform.UNKNOWN && detected.url != null
    val canParse = !parsing && validDetected

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        PageTitle(tr("解析", "Resolve"), tr("粘贴分享链接，一键解析分享内容", "Paste a share link to resolve it in one tap"))

        OutlinedTextField(
            value = input,
            onValueChange = {
                input = it
                result = null
                hint = null
            },
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            placeholder = { Text(tr("例如：\nhttps://pan.quark.cn/s/xxxx 或分享文案", "e.g.\nhttps://pan.quark.cn/s/xxxx or share text")) },
            leadingIcon = { Icon(Icons.Outlined.Link, contentDescription = null) },
            minLines = 3,
            maxLines = 6,
        )

        // 导入本地 .torrent：读字节转 magnet 填入输入框
        val torrentPicker = androidx.activity.compose.rememberLauncherForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                scope.launch {
                    val magnet = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching {
                            context.contentResolver.openInputStream(uri)?.use { input ->
                                val buf = java.io.ByteArrayOutputStream()
                                val chunk = ByteArray(16 * 1024)
                                var total = 0
                                while (true) {
                                    val n = input.read(chunk)
                                    if (n < 0) break
                                    total += n
                                    if (total > 8 * 1024 * 1024) throw java.io.IOException(g("种子文件过大", "Torrent file too large"))
                                    buf.write(chunk, 0, n)
                                }
                                TorrentFile.toMagnet(buf.toByteArray(), uri.lastPathSegment.orEmpty())
                            }
                        }.getOrNull()
                    }
                    if (magnet.isNullOrBlank()) {
                        hint = g("种子文件解析失败（不是有效的 .torrent）", "Failed to parse torrent (not a valid .torrent)")
                    } else {
                        input = magnet
                        result = null
                        clipboardLink = null
                        hint = g("已读取种子文件，点击「开始解析」", "Torrent loaded, tap Resolve to continue")
                    }
                }
            }
        }

        androidx.compose.material3.TextButton(
            onClick = { torrentPicker.launch(arrayOf("*/*")) },
            modifier = Modifier.align(Alignment.End),
        ) { Text(tr("导入 .torrent 种子文件", "Import .torrent file")) }

        // 剪贴板里检测到的链接
        AnimatedVisibility(
            visible = !clipboardLink.isNullOrBlank() && clipboardLink != input,
            enter = fadeIn(tween(150)) + scaleIn(bouncySpring(), initialScale = 0.9f),
            exit = fadeOut(tween(120)),
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.large)
                    .clickable {
                        input = clipboardLink.orEmpty()
                        clipboardLink = null
                        result = null
                        hint = null
                    },
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.tertiaryContainer,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Outlined.ContentPaste,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        tr("剪贴板检测到${platformName(clipboardPlatform)}链接，点击填入", "Clipboard has a ${platformName(clipboardPlatform)} link, tap to fill"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // 识别到的平台 / 提取码，弹簧弹出
        AnimatedVisibility(
            visible = validDetected,
            enter = fadeIn(tween(150)) + scaleIn(bouncySpring(), initialScale = 0.7f) + slideInVertically(bouncySpring()) { -it / 3 },
            exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.9f),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Chip(tr("识别为：${platformName(detected.platform)}", "Detected: ${platformName(detected.platform)}"), MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                if (passcode != null) {
                    Chip(tr("提取码 $passcode", "Code $passcode"), MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                }
            }
        }

        PillButton(
            text = tr("开始解析", "Resolve"),
            loadingText = tr("解析中…", "Resolving…"),
            loading = parsing,
            enabled = canParse,
            onClick = { doParse() },
            modifier = Modifier.fillMaxWidth(),
        )

        // 结果卡片：弹性放大淡入
        AnimatedContent(
            targetState = result,
            transitionSpec = {
                (fadeIn(tween(180)) + scaleIn(bouncySpring(), initialScale = 0.88f) + slideInVertically(bouncySpring()) { it / 6 })
                    .togetherWith(fadeOut(tween(120)) + scaleOut(tween(140), targetScale = 0.96f))
            },
            contentKey = { it?.let { r -> r::class } },
            label = "parseResult",
        ) { r ->
            when (r) {
                is ParseResult.Ready -> ReadyCard(r, onDownload = {
                    hint = g("已加入下载列表，已开始下载", "Added to downloads and started")
                }, onQuality = { q ->
                    result = r.copy(url = q.url, audioUrl = q.audioUrl ?: r.audioUrl, quality = q.label, size = q.size)
                })
                is ParseResult.Images -> ImagesCard(r) {
                    hint = g("已加入下载列表，已开始下载", "Added to downloads and started")
                }
                is ParseResult.Share -> ShareCard(r) { openedShare = r }
                is ParseResult.Unsupported -> MessageCard(r.message, isError = true)
                is ParseResult.Error -> MessageCard(tr("解析失败：${r.message}", "Resolve failed: ${r.message}"), isError = true)
                null -> Spacer(Modifier.size(0.dp))
            }
        }

        AnimatedVisibility(visible = hint != null, enter = fadeIn(tween(160)) + slideInVertically(bouncySpring()) { -it / 2 }) {
            Text(
                hint.orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        // ---- 解析历史 / 书签收藏（书签置顶）
        if (history.isNotEmpty()) {
            HistorySection(
                items = history,
                onPick = { url ->
                    input = url
                    result = null
                    hint = null
                    clipboardLink = null
                },
                onToggleBookmark = { HistoryStore.toggleBookmark(it) },
                onRemove = { HistoryStore.remove(it) },
                onClear = { HistoryStore.clear(keepBookmarks = true) },
            )
        }
    }
}

@Composable
private fun HistorySection(
    items: List<HistoryEntry>,
    onPick: (String) -> Unit,
    onToggleBookmark: (String) -> Unit,
    onRemove: (String) -> Unit,
    onClear: () -> Unit,
) {
    val sorted = remember(items) {
        items.sortedWith(compareByDescending<HistoryEntry> { it.bookmarked }.thenByDescending { it.time })
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Outlined.History,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                tr("历史与收藏", "History & bookmarks"),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onClear, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                Text(tr("清除非收藏", "Clear unstarred"), style = MaterialTheme.typography.labelMedium)
            }
        }
        sorted.take(30).forEach { e ->
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.large)
                    .clickable { onPick(e.url) },
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Row(
                    modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { onToggleBookmark(e.url) }) {
                        Icon(
                            imageVector = if (e.bookmarked) Icons.Filled.Star else Icons.Outlined.StarBorder,
                            contentDescription = if (e.bookmarked) tr("取消收藏", "Remove bookmark") else tr("收藏", "Bookmark"),
                            tint = if (e.bookmarked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            e.title.ifBlank { e.url },
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            buildString {
                                if (e.platform.isNotBlank()) append(e.platform).append(" · ")
                                append(formatTime(e.time))
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(
                        onClick = { onRemove(e.url) },
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(tr("删", "Del"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private fun formatTime(ts: Long): String {
    if (ts <= 0) return ""
    val now = System.currentTimeMillis()
    val sameYear = SimpleDateFormat("yyyy", Locale.getDefault()).format(Date(now)) ==
        SimpleDateFormat("yyyy", Locale.getDefault()).format(Date(ts))
    val fmt = if (sameYear) "MM-dd HH:mm" else "yyyy-MM-dd HH:mm"
    return SimpleDateFormat(fmt, Locale.getDefault()).format(Date(ts))
}

@Composable
private fun Chip(text: String, container: androidx.compose.ui.graphics.Color, content: androidx.compose.ui.graphics.Color) {
    Surface(shape = CircleShape, color = container) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            color = content,
        )
    }
}

@Composable
private fun MessageCard(text: String, isError: Boolean) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isError) {
                Icon(
                    Icons.Outlined.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(end = 10.dp),
                )
            }
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun ShareCard(r: ParseResult.Share, onOpen: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.Cloud,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        r.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        tr("${platformName(r.platform)} · 根目录共 ${r.total} 项", "${platformName(r.platform)} · ${r.total} items in root"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (r.files.isNotEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (f in r.files.take(3)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    if (f.isDir) Icons.Outlined.Folder else Icons.Outlined.Description,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    f.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (r.total > 3) {
                            Text(
                                tr("还有 ${r.total - 3} 项…", "${r.total - 3} more…"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            PillButton(tr("打开文件列表", "Open file list"), onClick = onOpen, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun ReadyCard(
    r: ParseResult.Ready,
    onDownload: () -> Unit,
    onQuality: (ParseResult.QualityOption) -> Unit = {},
) {
    val ctx = LocalContext.current
    val engineState by GopeedEngine.state.collectAsState()
    androidx.compose.runtime.LaunchedEffect(r.url) { GopeedEngine.syncInstalledState(ctx) }
    val kernelReady = engineState != GopeedEngine.State.NOT_INSTALLED && GopeedEngine.isInstalled(ctx)
    val zh = LocalAppZh.current
    fun tt(a: String, b: String): String = if (zh) a else b
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.secondaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.Description,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        r.fileName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        buildString {
                            if (r.quality.isNotBlank()) {
                                append(tt("画质 ", "Quality "))
                                append(r.quality)
                                append(" · ")
                            }
                            if (r.audioUrl != null) {
                                append(tt("DASH 音视频分轨 · 下载完成后自动合轨为 MP4", "DASH split A/V · merged to MP4 after download"))
                            } else if (r.magnet) {
                                append(tt("磁力 / BT 任务 · 由 Gopeed 内核解析种子并下载", "Magnet / BT task · parsed and downloaded by Gopeed core"))
                                append(if (kernelReady) tt(" · 内核已就绪", " · core ready") else tt(" · 内核未安装", " · core not installed"))
                            } else {
                                append(formatSize(r.size))
                                append(" · ")
                                append(
                                    when {
                                        r.hls -> tt("HLS 分片视频流", "HLS segmented stream")
                                        r.supportsRange -> tt("支持分片并发 / 断点续传", "Range / resumable download supported")
                                        else -> tt("不支持 Range，单线程下载", "No Range support, single-thread download")
                                    }
                                )
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (r.qualities.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        tr("选择清晰度（当前：${r.quality.ifBlank { r.qualities.first().label }}）", "Quality (current: ${r.quality.ifBlank { r.qualities.first().label }})"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        r.qualities.forEach { q ->
                            FilterChip(
                                selected = q.url == r.url,
                                onClick = { if (q.url != r.url) onQuality(q) },
                                label = { Text(q.label) },
                            )
                        }
                    }
                }
            }
            if (isPreviewable(r.fileName) && r.audioUrl == null && !r.magnet) {
                val ctx = LocalContext.current
                androidx.compose.material3.OutlinedButton(
                    onClick = { PreviewActivity.launch(ctx, r.url, r.fileName, r.headers) },
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp),
                ) {
                    Icon(Icons.Outlined.RemoveRedEye, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(tr("在线预览", "Preview online"))
                }
            }
            PillButton(
                if (r.magnet && !kernelReady) tr("需先安装磁力内核（设置 → 磁力 / BT 引擎）", "Install magnet core first (Settings → Magnet / BT engine)") else if (r.magnet) tr("开始磁力下载", "Start magnet download") else tr("开始下载", "Start download"),
                enabled = !(r.magnet && !kernelReady),
                onClick = {
                    DownloadEngine.enqueue(r)
                    onDownload()
                },
                modifier = Modifier.fillMaxWidth(),
            )
            if (r.magnet && !kernelReady) {
                Text(
                    tr("磁力 / BT 下载依赖 Gopeed 内核（libgojni.so）：请到「设置 → 磁力 / BT 引擎」在线获取，或导入本地的 libgopeed-<abi>.aar。", "Magnet / BT downloads require the Gopeed core (libgojni.so): get it online in Settings → Magnet / BT engine, or import a local libgopeed-<abi>.aar."),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val ctxCopy = LocalContext.current
            androidx.compose.material3.TextButton(
                onClick = {
                    val cm = ctxCopy.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText(g("CloudRip 直链", "CloudRip direct link"), r.url))
                    android.widget.Toast.makeText(ctxCopy, g("直链已复制", "Direct link copied"), android.widget.Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (r.magnet) tr("复制磁力链接", "Copy magnet link") else tr("复制直链", "Copy direct link"))
            }
        }
    }
}

/** 图文笔记（如小红书图集）：两列网格，每张可单独下载，也可「全部下载」加入同一分组 */
@Composable
private fun ImagesCard(r: ParseResult.Images, onDownload: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(r.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                tr("共 ${r.items.size} 张图片 · ${platformName(r.platform)}图文", "${r.items.size} images · ${platformName(r.platform)} post"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            r.items.chunked(2).forEachIndexed { rowIdx, row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    row.forEachIndexed { colIdx, item ->
                        val index = rowIdx * 2 + colIdx + 1
                        Surface(
                            onClick = { DownloadEngine.enqueue(item) },
                            modifier = Modifier.weight(1f).height(124.dp),
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Column(
                                modifier = Modifier.fillMaxSize().padding(10.dp),
                                verticalArrangement = Arrangement.Bottom,
                            ) {
                                Icon(
                                    Icons.Outlined.Image,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(28.dp),
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(tr("第 $index 张", "Image $index"), style = MaterialTheme.typography.titleSmall)
                                Text(
                                    item.fileName.take(24),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
            PillButton(
                tr("全部下载（${r.items.size} 张）", "Download all (${r.items.size})"),
                onClick = {
                    val gid = "g-" + java.util.UUID.randomUUID().toString().take(8)
                    val gname = r.title.take(24) + g(" 等 ${r.items.size} 个文件", " and ${r.items.size - 1} more")
                    r.items.forEach { DownloadEngine.enqueue(it, gid, gname) }
                    onDownload()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
