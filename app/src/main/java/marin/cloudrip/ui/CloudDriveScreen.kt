package marin.cloudrip.ui

import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import marin.cloudrip.core.CloudDriveApi
import marin.cloudrip.core.CloudFile
import marin.cloudrip.core.CloudQuota
import marin.cloudrip.core.ParseResult
import marin.cloudrip.core.Platform
import marin.cloudrip.core.SessionStore
import marin.cloudrip.download.DownloadEngine

private val CLOUD_PLATFORMS = listOf(
    Platform.QUARK, Platform.UC, Platform.PAN123, Platform.BAIDU, Platform.C139, Platform.PAN115,
    Platform.XUNLEI, Platform.GUANGYA, Platform.ILANZOU, Platform.LANZOU,
)

private fun formatCloudSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024 && i < units.lastIndex) {
        v /= 1024
        i++
    }
    return if (i == 0) "${bytes} B" else String.format("%.1f %s", v, units[i])
}

/**
 * 云盘页（第一批：夸克 / UC）：
 * 浏览自己网盘目录（面包屑、下拉刷新）、显示空间配额、文件/文件夹加入下载、新建文件夹、重命名、删除。
 * 未登录时提示去「账号」页登录。
 */
@Composable
fun CloudDriveScreen(loginVersion: Int, onLogin: (Platform) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var platform by remember { mutableStateOf(Platform.QUARK) }
    var loggedIn by remember { mutableStateOf(SessionStore.isLoggedIn(platform)) }
    val path = remember { mutableStateListOf<Pair<String, String>>("0" to g("全部文件", "All files")) }
    fun rootFid(p: Platform): String = CloudDriveApi.rootFid(p)
    var files by remember { mutableStateOf<List<CloudFile>>(emptyList()) }
    var quota by remember { mutableStateOf<CloudQuota?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var progressText by remember { mutableStateOf<String?>(null) }
    var actionFile by remember { mutableStateOf<CloudFile?>(null) }
    var showNewFolder by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<CloudFile?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<CloudFile?>(null) }
    var tick by remember { mutableStateOf(0) }
    var accountsTick by remember { mutableStateOf(0) }
    var showAccounts by remember { mutableStateOf(false) }
    var renameAccountTarget by remember { mutableStateOf<SessionStore.AccountSlot?>(null) }
    var renameAccountText by remember { mutableStateOf("") }
    var uploading by remember { mutableStateOf(false) }
    val accountList = remember(platform, accountsTick, loginVersion, loggedIn, tick) { SessionStore.accounts(platform) }
    val currentAccount = remember(platform, accountsTick, loginVersion, loggedIn, tick) { SessionStore.currentAccount(platform) }

    fun displayNameOf(uri: Uri): String {
        val queried = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        return queried?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "upload.bin"
    }

    val uploadLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = displayNameOf(uri)
            uploading = true
            progressText = g("正在上传：$name", "Uploading: $name")
            scope.launch {
                val tmp = File(context.cacheDir, "cloudrip_upload_${System.currentTimeMillis()}")
                runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            tmp.outputStream().use { out -> input.copyTo(out) }
                        } ?: throw IllegalStateException(g("无法读取所选文件", "Cannot read selected file"))
                        val cookie = SessionStore.cookie(platform).orEmpty()
                        CloudDriveApi.upload(platform, cookie, path.last().first, tmp, name)
                    }
                }.onSuccess {
                    progressText = null
                    uploading = false
                    Toast.makeText(context, g("上传完成：$name", "Uploaded: $name"), Toast.LENGTH_SHORT).show()
                    tick++
                }.onFailure {
                    progressText = null
                    uploading = false
                    Toast.makeText(context, g("上传失败：${it.message}", "Upload failed: ${it.message}"), Toast.LENGTH_LONG).show()
                }
                runCatching { tmp.delete() }
            }
        }
    }

    suspend fun load() {
        val cookie = SessionStore.cookie(platform)
        if (!SessionStore.isLoggedIn(platform) || cookie.isNullOrBlank()) {
            loggedIn = false
            files = emptyList()
            quota = null
            return
        }
        loggedIn = true
        loading = true
        error = null
        runCatching {
            withContext(Dispatchers.IO) {
                val list = CloudDriveApi.list(platform, cookie, path.last().first)
                val q = CloudDriveApi.quota(platform, cookie)
                list to q
            }
        }.onSuccess { (list, q) ->
            files = list.sortedWith(compareByDescending<CloudFile> { it.isDir }.thenBy { it.name.lowercase() })
            quota = q
        }.onFailure {
            error = it.message ?: g("加载失败", "Failed to load")
        }
        loading = false
    }

    // 切换平台 / 登录关闭（可能新增或切换了账号）时回到根目录并刷新账号列表
    LaunchedEffect(platform, loginVersion) {
        path.clear()
        path.add(rootFid(platform) to g("全部文件", "All files"))
        accountsTick++
    }

    // 切换平台 / 登录态变化 / 刷新时重新加载
    LaunchedEffect(platform, loginVersion, tick) {
        loggedIn = SessionStore.isLoggedIn(platform)
        if (loggedIn) load() else {
            files = emptyList()
            quota = null
            error = null
        }
    }

    fun enterDir(dir: CloudFile) {
        path.add(dir.fid to dir.name)
        tick++
    }

    fun upTo(index: Int) {
        while (path.size > index + 1) path.removeAt(path.lastIndex)
        tick++
    }

    fun downloadFile(file: CloudFile) {
        progressText = g("正在获取直链：${file.name}", "Resolving link: ${file.name}")
        scope.launch {
            val cookie = SessionStore.cookie(platform).orEmpty()
            runCatching {
                withContext(Dispatchers.IO) {
                    val link = CloudDriveApi.downloadLink(platform, cookie, file)
                    link
                }
            }.onSuccess { link ->
                val name = link.fileName.ifBlank { file.name }
                val size = when {
                    link.size > 0L -> link.size
                    file.size > 0L -> file.size
                    else -> -1L
                }
                DownloadEngine.enqueue(
                    ParseResult.Ready(
                        url = link.url,
                        fileName = name,
                        size = size,
                        supportsRange = true,
                        headers = CloudDriveApi.downloadHeaders(platform, cookie) + link.extraHeaders,
                    ),
                    groupName = platformNamePlain(platform) + g("云盘", " Drive"),
                )
                progressText = null
                Toast.makeText(context, g("已加入下载：$name", "Added to downloads: $name"), Toast.LENGTH_SHORT).show()
            }.onFailure {
                progressText = null
                Toast.makeText(context, g("取直链失败：${it.message}", "Failed to get link: ${it.message}"), Toast.LENGTH_LONG).show()
            }
        }
    }

    fun downloadFolder(dir: CloudFile) {
        progressText = g("正在读取文件夹：${dir.name}", "Reading folder: ${dir.name}")
        scope.launch {
            val cookie = SessionStore.cookie(platform).orEmpty()
            val targets = ArrayList<Pair<CloudFile, String>>()
            val err = runCatching {
                withContext(Dispatchers.IO) {
                    suspend fun walk(fid: String, prefix: String, depth: Int) {
                        if (depth > 8) return
                        val list = CloudDriveApi.list(platform, cookie, fid)
                        for (f in list) {
                            if (f.isDir) walk(f.fid, "$prefix${f.name}/", depth + 1)
                            else if (targets.size < 300) targets.add(f to (prefix + f.name))
                        }
                    }
                    walk(dir.fid, "", 0)
                }
            }.exceptionOrNull()
            if (err != null) {
                progressText = null
                Toast.makeText(context, g("读取文件夹失败：${err.message}", "Failed to read folder: ${err.message}"), Toast.LENGTH_LONG).show()
                return@launch
            }
            if (targets.isEmpty()) {
                progressText = null
                Toast.makeText(context, g("文件夹里没有可下载的文件", "No downloadable files in this folder"), Toast.LENGTH_SHORT).show()
                return@launch
            }
            var ok = 0
            targets.forEachIndexed { index, (f, relName) ->
                progressText = g("正在加入下载 ${index + 1}/${targets.size}：$relName", "Adding ${index + 1}/${targets.size}: $relName")
                runCatching {
                    withContext(Dispatchers.IO) {
                        CloudDriveApi.downloadLink(platform, cookie, f)
                    }
                }.onSuccess { link ->
                    val name = relName.substringAfterLast('/').ifBlank { f.name }
                    val size = if (link.size > 0L) link.size else f.size
                    DownloadEngine.enqueue(
                        ParseResult.Ready(
                            url = link.url,
                            fileName = name,
                            size = if (size > 0L) size else -1L,
                            supportsRange = true,
                            headers = CloudDriveApi.downloadHeaders(platform, cookie) + link.extraHeaders,
                        ),
                        groupName = platformNamePlain(platform) + g("云盘", " Drive") + "/${dir.name}",
                    )
                    ok++
                }
            }
            progressText = null
            Toast.makeText(context, g("文件夹已加入下载 $ok/${targets.size} 个文件", "Added $ok/${targets.size} files to downloads"), Toast.LENGTH_LONG).show()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PageTitle(tr("云盘", "Cloud"), tr("浏览自己的网盘文件，直接取直链下载", "Browse your cloud drives and download with direct links"))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CLOUD_PLATFORMS.forEach { p ->
                    FilterChip(
                        selected = platform == p,
                        onClick = {
                            if (platform != p) {
                                platform = p
                                path.clear()
                                path.add(rootFid(p) to g("全部文件", "All files"))
                                tick++
                            }
                        },
                        label = { Text(p.label) },
                    )
                }
            }
            IconButton(onClick = { tick++ }, enabled = loggedIn && !loading) {
                Icon(Icons.Outlined.Refresh, contentDescription = tr("刷新", "Refresh"))
            }
        }

        if (loggedIn) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    tr("当前账号：${currentAccount?.label ?: "主账号"}", "Account: ${currentAccount?.label ?: "Primary"}"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = { showAccounts = true }, enabled = !uploading) {
                    Text(tr("切换 / 添加账号", "Switch / Add account"))
                }
            }
        }

        if (!loggedIn) {
            SettingCard {
                Text(
                    tr("还没有登录${platformName(platform)}账号。登录后可以在这里浏览自己网盘的全部文件、查看空间配额并把文件/文件夹加入下载。", "Not signed in to ${platformName(platform)}. Sign in to browse all files, check storage quota and add files/folders to downloads."),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedButton(onClick = { onLogin(platform) }) { Text(tr("登录${platformName(platform)}", "Sign in to ${platformName(platform)}")) }
            }
        } else {
            // 配额
            quota?.let { q ->
                val ratio = if (q.total > 0L) (q.used.toFloat() / q.total).coerceIn(0f, 1f) else 0f
                SettingCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            tr("空间已用 ${formatCloudSize(q.used)} / ${formatCloudSize(q.total)}", "Storage used ${formatCloudSize(q.used)} / ${formatCloudSize(q.total)}"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "${(ratio * 100).toInt()}%",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { ratio },
                        modifier = Modifier.fillMaxWidth(),
                        strokeCap = androidx.compose.ui.graphics.StrokeCap.Round,
                    )
                }
            }

            // 面包屑
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    path.forEachIndexed { index, (_, name) ->
                        if (index > 0) {
                            Icon(
                                Icons.Filled.KeyboardArrowDown,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (index == path.lastIndex) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (index == path.lastIndex) MaterialTheme.colorScheme.onSurface
                            else MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .clickable(enabled = index != path.lastIndex) { upTo(index) }
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }
                }
                if (CloudDriveApi.supportsUpload(platform)) {
                    TextButton(
                        onClick = {
                            runCatching { uploadLauncher.launch(arrayOf("*/*")) }
                                .onFailure { Toast.makeText(context, g("无法打开文件选择器", "Cannot open file picker"), Toast.LENGTH_SHORT).show() }
                        },
                        enabled = !loading && !uploading,
                    ) {
                        Icon(Icons.Outlined.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(tr("上传", "Upload"))
                    }
                }
                TextButton(
                    onClick = {
                        newFolderName = ""
                        showNewFolder = true
                    },
                    enabled = !loading && !uploading,
                ) {
                    Icon(Icons.Outlined.CreateNewFolder, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(tr("新建文件夹", "New folder"))
                }
            }

            progressText?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }

            when {
                loading && files.isEmpty() -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        LinearProgressIndicator(modifier = Modifier.width(160.dp))
                    }
                }
                error != null -> {
                    SettingCard {
                        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(onClick = { tick++ }) { Text(tr("重试", "Retry")) }
                    }
                }
                files.isEmpty() -> {
                    Text(
                        if (loading) tr("加载中…", "Loading…") else tr("这个文件夹是空的", "This folder is empty"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 20.dp),
                    )
                }
                else -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        files.forEach { file ->
                            CloudFileRow(
                                file = file,
                                enabled = !loading,
                                onOpen = {
                                    if (file.isDir) enterDir(file) else downloadFile(file)
                                },
                                onDownload = { if (file.isDir) downloadFolder(file) else downloadFile(file) },
                                onRename = {
                                    renameTarget = file
                                    renameText = file.name
                                },
                                onDelete = { deleteTarget = file },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAccounts) {
        AlertDialog(
            onDismissRequest = { showAccounts = false },
            title = { Text(tr("${platformName(platform)}账号", "${platformName(platform)} accounts")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    accountList.forEach { acc ->
                        val selected = currentAccount?.id == acc.id
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (!selected) {
                                        SessionStore.switchAccount(platform, acc.id)
                                        path.clear()
                                        path.add(rootFid(platform) to g("全部文件", "All files"))
                                        accountsTick++
                                        tick++
                                    }
                                    showAccounts = false
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = selected,
                                onClick = {
                                    if (!selected) {
                                        SessionStore.switchAccount(platform, acc.id)
                                        path.clear()
                                        path.add(rootFid(platform) to g("全部文件", "All files"))
                                        accountsTick++
                                        tick++
                                    }
                                    showAccounts = false
                                },
                            )
                            Text(
                                acc.label,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            IconButton(onClick = {
                                renameAccountTarget = acc
                                renameAccountText = acc.label
                            }) {
                                Icon(Icons.Outlined.DriveFileRenameOutline, contentDescription = tr("重命名账号", "Rename account"))
                            }
                            IconButton(onClick = {
                                SessionStore.removeAccount(platform, acc.id)
                                path.clear()
                                path.add(rootFid(platform) to g("全部文件", "All files"))
                                accountsTick++
                                tick++
                            }) {
                                Icon(Icons.Outlined.Delete, contentDescription = tr("删除账号", "Delete account"))
                            }
                        }
                    }
                    Text(
                        tr("登录信息只保存在本机。删除账号会移除该账号在本机的登录凭证。", "Credentials stay on this device only. Deleting an account removes its saved credentials."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showAccounts = false
                    SessionStore.beginAddAccount(platform)
                    onLogin(platform)
                }) { Text(tr("添加新账号", "Add account")) }
            },
            dismissButton = {
                TextButton(onClick = { showAccounts = false }) { Text(tr("关闭", "Close")) }
            },
        )
    }

    renameAccountTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameAccountTarget = null },
            title = { Text(tr("账号备注", "Account label")) },
            text = {
                OutlinedTextField(
                    value = renameAccountText,
                    onValueChange = { renameAccountText = it.take(24) },
                    singleLine = true,
                    label = { Text(tr("给这个账号起个好认的名字", "A recognizable name for this account")) },
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    SessionStore.renameAccount(platform, target.id, renameAccountText)
                    renameAccountTarget = null
                    accountsTick++
                }) { Text(tr("保存", "Save")) }
            },
            dismissButton = {
                TextButton(onClick = { renameAccountTarget = null }) { Text(tr("取消", "Cancel")) }
            },
        )
    }

    if (showNewFolder) {
        AlertDialog(
            onDismissRequest = { showNewFolder = false },
            title = { Text(tr("新建文件夹", "New folder")) },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it.take(80) },
                    label = { Text(tr("文件夹名称", "Folder name")) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = newFolderName.isNotBlank(),
                    onClick = {
                        val name = newFolderName.trim()
                        showNewFolder = false
                        scope.launch {
                            val cookie = SessionStore.cookie(platform).orEmpty()
                            runCatching {
                                withContext(Dispatchers.IO) { CloudDriveApi.createFolder(platform, cookie, path.last().first, name) }
                            }.onSuccess {
                                Toast.makeText(context, g("已创建：$name", "Created: $name"), Toast.LENGTH_SHORT).show()
                                tick++
                            }.onFailure {
                                Toast.makeText(context, g("新建失败：${it.message}", "Create failed: ${it.message}"), Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                ) { Text(tr("创建", "Create")) }
            },
            dismissButton = { TextButton(onClick = { showNewFolder = false }) { Text(tr("取消", "Cancel")) } },
        )
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(tr("重命名", "Rename")) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it.take(120) },
                    label = { Text(tr("新名称", "New name")) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = renameText.isNotBlank() && renameText.trim() != target.name,
                    onClick = {
                        val newName = renameText.trim()
                        renameTarget = null
                        scope.launch {
                            val cookie = SessionStore.cookie(platform).orEmpty()
                            runCatching {
                                withContext(Dispatchers.IO) { CloudDriveApi.rename(platform, cookie, target, newName) }
                            }.onSuccess {
                                Toast.makeText(context, g("已重命名", "Renamed"), Toast.LENGTH_SHORT).show()
                                tick++
                            }.onFailure {
                                Toast.makeText(context, g("重命名失败：${it.message}", "Rename failed: ${it.message}"), Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                ) { Text(tr("保存", "Save")) }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text(tr("取消", "Cancel")) } },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(if (target.isDir) tr("删除文件夹", "Delete folder") else tr("删除文件", "Delete file")) },
            text = {
                Text(tr("确定把「${target.name}」移到${platformName(platform)}回收站吗？删除后可在官方客户端/网页回收站恢复。", "Move \"${target.name}\" to ${platformName(platform)} recycle bin? You can restore it from the official app or website."))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteTarget = null
                        scope.launch {
                            val cookie = SessionStore.cookie(platform).orEmpty()
                            runCatching {
                                withContext(Dispatchers.IO) { CloudDriveApi.delete(platform, cookie, target) }
                            }.onSuccess {
                                Toast.makeText(context, g("已删除", "Deleted"), Toast.LENGTH_SHORT).show()
                                tick++
                            }.onFailure {
                                Toast.makeText(context, g("删除失败：${it.message}", "Delete failed: ${it.message}"), Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                ) { Text(tr("删除", "Delete"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text(tr("取消", "Cancel")) } },
        )
    }
}

@Composable
private fun CloudFileRow(
    file: CloudFile,
    enabled: Boolean,
    onOpen: () -> Unit,
    onDownload: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onOpen)
                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                if (file.isDir) Icons.Outlined.Folder else Icons.Outlined.Description,
                contentDescription = null,
                tint = if (file.isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(26.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    file.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!file.isDir && file.size > 0L) {
                    Text(
                        formatCloudSize(file.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (file.isDir) {
                    Text(
                        tr("文件夹", "Folder"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (!file.isDir) {
                IconButton(onClick = onDownload, enabled = enabled) {
                    Icon(
                        Icons.Outlined.Download,
                        contentDescription = tr("下载", "Download"),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Box {
                IconButton(onClick = { menu = true }, enabled = enabled) {
                    Icon(Icons.Outlined.MoreVert, contentDescription = tr("更多", "More"))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (file.isDir) {
                        DropdownMenuItem(
                            text = { Text(tr("打开", "Open")) },
                            leadingIcon = { Icon(Icons.Outlined.FolderOpen, contentDescription = null) },
                            onClick = {
                                menu = false
                                onOpen()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(tr("下载文件夹", "Download folder")) },
                            leadingIcon = { Icon(Icons.Outlined.Download, contentDescription = null) },
                            onClick = {
                                menu = false
                                onDownload()
                            },
                        )
                    } else {
                        DropdownMenuItem(
                            text = { Text(tr("下载", "Download")) },
                            leadingIcon = { Icon(Icons.Outlined.Download, contentDescription = null) },
                            onClick = {
                                menu = false
                                onDownload()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(tr("重命名", "Rename")) },
                        leadingIcon = { Icon(Icons.Outlined.DriveFileRenameOutline, contentDescription = null) },
                        onClick = {
                            menu = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(tr("删除", "Delete"), color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(Icons.Outlined.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                        onClick = {
                            menu = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}