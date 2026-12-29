package marin.cloudrip.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import marin.cloudrip.core.PanApi
import marin.cloudrip.core.PanFile
import marin.cloudrip.core.PanHub
import marin.cloudrip.core.ParseResult
import marin.cloudrip.core.Platform
import marin.cloudrip.core.SessionStore
import marin.cloudrip.download.DownloadEngine
import marin.cloudrip.util.formatSize

/**
 * 网盘分享文件浏览器：可进入文件夹、勾选文件、取直链后加入下载队列。
 * 浏览不需要登录；取直链需要登录对应网盘账号（未登录时顶部有登录入口）。
 */
@Composable
fun ShareBrowserScreen(
    share: ParseResult.Share,
    loginVersion: Int,
    onLogin: (Platform) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()

    // 路径栈：(fid, 名称)，空表示根目录
    var path by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var files by remember { mutableStateOf(share.files) }
    var total by remember { mutableStateOf(share.total) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var hint by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val loggedIn = remember(share.platform, loginVersion) { SessionStore.isLoggedIn(share.platform) }
    val rootFid = remember(share.platform) { PanHub.rootFid(share.platform) }
    val canDownload = PanHub.supportsDownload(share.platform)
    val loginRequired = !PanHub.anonymousDownload(share.platform)

    fun loadDir(fid: String) {
        loading = true
        error = null
        hint = null
        scope.launch {
            runCatching { PanHub.listAll(share.platform, share.pwdId, share.stoken, share.passcode, fid) }
                .onSuccess { (list, t) ->
                    files = list
                    total = t
                    selected = emptySet()
                }
                .onFailure { error = it.message ?: g("加载失败", "Failed to load") }
            loading = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        // 顶栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = {
                if (path.isEmpty()) {
                    onBack()
                } else {
                    val np = path.dropLast(1)
                    path = np
                    loadDir(np.lastOrNull()?.first ?: rootFid)
                }
            }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = tr("返回", "Back"))
            }
            Spacer(Modifier.width(4.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    share.title,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val crumbs = buildString {
                    append(g("根目录", "Root"))
                    for ((_, name) in path) append(" / ").append(name)
                }
                Text(
                    crumbs,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (!loggedIn && loginRequired) {
            val canWebLogin = canDownload && share.platform != Platform.PAN123
            val bannerText = when {
                canWebLogin ->
                    tr("未登录${platformName(share.platform)}：浏览文件不需要登录，取下载直链需要先登录账号", "Not signed in to ${platformName(share.platform)}: browsing needs no login, but getting a download link requires signing in")
                share.platform == Platform.PAN123 ->
                    tr("未登录 123 云盘：浏览文件不需要登录，取下载直链请到「账号」页用 123 账号密码登录", "Not signed in to 123 Pan: browsing needs no login, but getting a download link requires signing in with your 123 Pan account on the Account tab")
                else ->
                    tr("未登录${platformName(share.platform)}：浏览文件不需要登录，取下载直链需要先登录账号", "Not signed in to ${platformName(share.platform)}: browsing needs no login, but getting a download link requires signing in")
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.tertiaryContainer,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        bannerText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.weight(1f).padding(vertical = 8.dp),
                    )
                    if (canWebLogin) {
                        TextButton(onClick = { onLogin(share.platform) }) { Text(tr("去登录", "Sign in")) }
                    }
                }
            }
        }

        // 文件列表
        Box(Modifier.weight(1f)) {
            when {
                loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                error != null -> Text(
                    tr("加载失败：$error", "Failed to load: $error"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                )
                files.isEmpty() -> Text(
                    tr("空文件夹", "Empty folder"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.Center),
                )
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(files, key = { it.fid.ifBlank { it.name } }) { f ->
                        FileRow(
                            f = f,
                            checked = selected.contains(f.fid),
                            modifier = Modifier.animateItem(),
                            onToggle = {
                                selected = if (selected.contains(f.fid)) selected - f.fid else selected + f.fid
                                hint = null
                            },
                            onOpenDir = {
                                path = path + (f.fid to f.name)
                                loadDir(f.fid)
                            },
                        )
                    }
                }
            }
        }

        // 底部操作栏
        AnimatedVisibility(
            visible = hint != null,
            enter = fadeIn(tween(150)) + slideInVertically(bouncySpring()) { it / 2 },
            exit = fadeOut(tween(120)),
        ) {
            Text(
                hint.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }
        Surface(
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    if (selected.isEmpty()) {
                        if (canDownload) tr("勾选文件后可下载（共 $total 项）", "Select files to download ($total items)") else tr("共 $total 项 · 当前版本仅支持浏览文件", "$total items · this version only supports browsing")
                    } else tr("已选 ${selected.size} 个文件", "${selected.size} selected"),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    enabled = selected.isNotEmpty() && !busy,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                    modifier = Modifier.height(48.dp),
                    contentPadding = PaddingValues(horizontal = 20.dp),
                    onClick = {
                        if (!canDownload) {
                            hint = g("浏览文件不需要登录；${platformNamePlain(share.platform)}的下载直链需要登录后转存取得，当前版本暂不支持取链", "Browsing needs no login; download links for ${platformNamePlain(share.platform)} require signing in and trans-saving, which this version doesn't support yet")
                            return@Button
                        }
                        val chosen = files.filter { !it.isDir && selected.contains(it.fid) }
                        if (chosen.isEmpty()) return@Button
                        busy = true
                        hint = null
                        scope.launch {
                            var okCount = 0
                            var firstErr: String? = null
                            val multi = chosen.size > 1
                            val gid = if (multi) "g-" + java.util.UUID.randomUUID().toString().take(8) else ""
                            val gname = if (multi) {
                                share.title.take(24).ifBlank { g("批量下载", "Batch download") } + g(" 等 ${chosen.size} 个文件", " and ${chosen.size - 1} more")
                            } else ""
                            for (f in chosen) {
                                runCatching {
                                    val link = PanHub.getDownloadUrl(share.platform, share.pwdId, share.stoken, share.passcode, f)
                                    DownloadEngine.enqueue(
                                        ParseResult.Ready(
                                            url = link.url,
                                            fileName = f.name,
                                            size = f.size,
                                            supportsRange = true,
                                            headers = link.headers,
                                            cleanupFid = link.cleanupFid,
                                        ),
                                        groupId = gid,
                                        groupName = gname,
                                    )
                                }.onSuccess { okCount++ }
                                    .onFailure { if (firstErr == null) firstErr = it.message ?: g("取链失败", "Failed to get link") }
                            }
                            busy = false
                            hint = when {
                                okCount > 0 && firstErr == null -> g("已加入下载队列：$okCount 个文件", "Added to download queue: $okCount files")
                                okCount > 0 -> g("已加入 $okCount 个；其余失败：$firstErr", "Added $okCount; others failed: $firstErr")
                                else -> g("取链失败：${firstErr ?: "未知错误"}", "Failed to get link: ${firstErr ?: "unknown error"}")
                            }
                        }
                    },
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (busy) tr("取链中…", "Getting links…") else tr("下载选中 (${selected.size})", "Download selected (${selected.size})"))
                }
            }
        }
    }
}

@Composable
private fun FileRow(
    f: PanFile,
    checked: Boolean,
    modifier: Modifier = Modifier,
    onToggle: () -> Unit,
    onOpenDir: () -> Unit,
) {
    val container by animateColorAsState(
        targetValue = if (checked) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceContainerLow,
        animationSpec = tween(220),
        label = "fileRowColor",
    )
    Surface(
        onClick = { if (f.isDir) onOpenDir() else onToggle() },
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = container,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (f.isDir) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .padding(end = 0.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.Folder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            } else {
                Checkbox(checked = checked, onCheckedChange = { onToggle() })
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    f.name,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!f.isDir) {
                    Text(
                        formatSize(f.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (f.isDir) {
                Icon(
                    Icons.Outlined.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}