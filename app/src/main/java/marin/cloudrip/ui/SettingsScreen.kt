package marin.cloudrip.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.shape.RoundedCornerShape
import marin.cloudrip.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import marin.cloudrip.core.Announcement
import marin.cloudrip.core.AuthBackup
import marin.cloudrip.core.PublicStore
import marin.cloudrip.core.UpdateChecker
import marin.cloudrip.core.SessionStore
import marin.cloudrip.core.LangPrefs
import marin.cloudrip.download.DownloadEngine
import marin.cloudrip.download.GopeedEngine
import marin.cloudrip.download.KernelProvisioner
import marin.cloudrip.util.formatSize

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen() {
    var engine by remember { mutableStateOf(DownloadEngine.engine) }
    var threads by remember { mutableIntStateOf(DownloadEngine.threadsPerTask) }
    var wifiOnly by remember { mutableStateOf(DownloadEngine.wifiOnly) }
    var baiduP2p by remember { mutableStateOf(DownloadEngine.baiduP2p) }
    var concurrent by remember { mutableIntStateOf(DownloadEngine.maxConcurrent) }

    val context = LocalContext.current
    val isZh = LocalAppZh.current
    fun tt(zh: String, en: String): String = if (isZh) zh else en
    val scope = rememberCoroutineScope()
    val versionName = remember { UpdateChecker.currentVersion(context) }
    var repo by remember { mutableStateOf(UpdateChecker.repo(context)) }
    var autoCheck by remember { mutableStateOf(UpdateChecker.autoCheck(context)) }
    var checking by remember { mutableStateOf(false) }
    var editRepo by remember { mutableStateOf(false) }

    // 手动检查的结果：成功 → 弹更新弹窗或提示已是最新；失败 → 弹错误
    var foundRelease by remember { mutableStateOf<UpdateChecker.Release?>(null) }
    var announcementText by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    // ---- 自定义保存目录（SAF）
    var saveLabel by remember { mutableStateOf(PublicStore.saveLocationLabel(context)) }
    val treeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            PublicStore.setSaveTreeUri(context, uri.toString())
            saveLabel = PublicStore.saveLocationLabel(context)
        }
    }

    // ---- 磁力 / BT 引擎（Gopeed 内核）
    val engineState by GopeedEngine.state.collectAsState()
    val provisionPhase by KernelProvisioner.phase.collectAsState()
    var engineVersion by remember { mutableStateOf("") }
    var gopeedSubdir by remember { mutableStateOf(GopeedEngine.subdirName(context)) }
    androidx.compose.runtime.LaunchedEffect(Unit) { GopeedEngine.syncInstalledState(context) }
    androidx.compose.runtime.LaunchedEffect(engineState) {
        engineVersion = if (engineState == GopeedEngine.State.RUNNING) {
            withContext(Dispatchers.IO) { runCatching { GopeedEngine.engineVersion() }.getOrDefault("") }
        } else ""
    }
    val aarLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) KernelProvisioner.importLocal(context, uri)
    }

    // ---- 认证备份
    var exportDialog by remember { mutableStateOf(false) }
    var importDialog by remember { mutableStateOf(false) }
    var backupPass by remember { mutableStateOf("") }
    var pendingImport by remember { mutableStateOf<ByteArray?>(null) }
    var backupMsg by remember { mutableStateOf<String?>(null) }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val bytes = runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                backupMsg = g("读取备份文件失败", "Failed to read backup file")
            } else {
                pendingImport = bytes
                backupPass = ""
                importDialog = true
            }
        }
    }

    fun runCheck() {
        if (checking) return
        checking = true
        message = null
        scope.launch {
            val res = UpdateChecker.fetchLatest(repo)
            checking = false
            res.onSuccess { rel ->
                if (UpdateChecker.isNewer(rel.tag, versionName)) {
                    foundRelease = rel
                } else {
                    message = g("当前已是最新版本（v$versionName）\n最新 Release：${rel.tag}", "You are on the latest version (v$versionName)\nLatest release: ${rel.tag}")
                }
            }.onFailure { e ->
                message = g("检查更新失败：${e.message ?: e.javaClass.simpleName}", "Update check failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PageTitle(tr("设置", "Settings"))

        SectionLabel(tr("下载", "Downloads"))
        SettingCard {
            Text(tr("下载引擎", "Download engine"), style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = engine == DownloadEngine.Engine.BUILTIN,
                    onClick = {
                        engine = DownloadEngine.Engine.BUILTIN
                        DownloadEngine.setEngine(context, DownloadEngine.Engine.BUILTIN)
                    },
                    label = { Text(tr("内置下载器", "Built-in")) },
                    shape = MaterialTheme.shapes.small,
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                )
                FilterChip(
                    selected = engine == DownloadEngine.Engine.GOPEED,
                    onClick = {
                        if (!GopeedEngine.isInstalled(context)) {
                            Toast.makeText(
                                context,
                                g("请先在下方「磁力 / BT 引擎」导入 Gopeed 内核", "Import the Gopeed core under Magnet / BT engine first"),
                                Toast.LENGTH_SHORT,
                            ).show()
                        } else {
                            engine = DownloadEngine.Engine.GOPEED
                            DownloadEngine.setEngine(context, DownloadEngine.Engine.GOPEED)
                        }
                    },
                    label = { Text(tr("Gopeed 引擎", "Gopeed")) },
                    shape = MaterialTheme.shapes.small,
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                )
            }
            Text(
                tr("Gopeed 引擎接管普通 HTTP 直链与磁力 / BT 下载；HLS、B 站 DASH 合轨、百度 P2P 仍走内置下载器。切换后对之后新建的任务生效。", "Gopeed handles regular HTTP links plus magnet / BT; HLS, Bilibili DASH merging and Baidu P2P still use the built-in downloader. Applies to new tasks."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(tr("仅 Wi-Fi 下载", "Wi-Fi only"), style = MaterialTheme.typography.titleMedium)
                    Text(
                        tr("开启后蜂窝网络下不会开始新任务，切回 Wi-Fi 自动继续", "Cellular networks will not start new tasks; resumes automatically on Wi-Fi"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = wifiOnly,
                    onCheckedChange = { on ->
                        wifiOnly = on
                        DownloadEngine.setWifiOnly(context, on)
                    },
                )
            }
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(tr("百度网盘 P2P 加速", "Baidu Netdisk P2P acceleration"), style = MaterialTheme.typography.titleMedium)
                    Text(
                        tr("从百度 P2P 节点下载并用 CDN 补齐缺失分片，失败自动回退 CDN；关闭后只用普通直链", "Download via Baidu P2P peers and fill gaps from CDN, falling back to CDN on failure; off = direct links only"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = baiduP2p,
                    onCheckedChange = { on ->
                        baiduP2p = on
                        DownloadEngine.setBaiduP2p(context, on)
                    },
                )
            }
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )
            // 悬浮窗速析
            val floatRunning = FloatResolveService.running.value
            var overlayGranted by remember { mutableStateOf(FloatResolveService.canOverlay(context)) }
            val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
            androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
                val obs = androidx.lifecycle.LifecycleEventObserver { _, ev ->
                    if (ev == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                        overlayGranted = FloatResolveService.canOverlay(context)
                    }
                }
                lifecycleOwner.lifecycle.addObserver(obs)
                onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(tr("悬浮窗速析", "Floating resolver"), style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (!overlayGranted) tr("需要「显示在其他应用上层」权限，点开关去授权", "Requires the draw-over-apps permission; tap the switch to grant it")
                        else tr("开启后屏幕边缘出现悬浮球，复制链接点一下即可解析", "Shows a floating ball on screen edge; copy a link and tap to resolve"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = floatRunning,
                    onCheckedChange = { on ->
                        if (on) {
                            if (!overlayGranted) {
                                runCatching {
                                    context.startActivity(
                                        android.content.Intent(
                                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            android.net.Uri.parse("package:${context.packageName}"),
                                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            } else FloatResolveService.start(context)
                        } else {
                            FloatResolveService.stop(context)
                        }
                    },
                )
            }
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )
            Text(tr("单任务分片并发数", "Threads per task"), style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(4, 8, 12, 16).forEach { n ->
                    FilterChip(
                        selected = threads == n,
                        onClick = {
                            threads = n
                            DownloadEngine.setThreadsSetting(n)
                        },
                        label = { Text("$n") },
                        shape = MaterialTheme.shapes.small,
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                    )
                }
            }
            Text(
                tr("只影响之后新建的任务；当前 $threads 线程", "Applies to new tasks only · Current: $threads threads"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )

            Text(tr("同时下载的任务数", "Concurrent downloads"), style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1, 2, 3, 5).forEach { n ->
                    FilterChip(
                        selected = concurrent == n,
                        onClick = {
                            concurrent = n
                            DownloadEngine.setConcurrentSetting(n)
                        },
                        label = { Text("$n") },
                        shape = MaterialTheme.shapes.small,
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                    )
                }
            }
            Text(
                tr("超出数量的任务排队等待；当前 $concurrent 个", "Extra tasks wait in queue · Current: $concurrent"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )

            Text(tr("保存位置", "Save location"), style = MaterialTheme.typography.titleMedium)
            Text(
                saveLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { treeLauncher.launch(null) }) { Text(tr("选择目录", "Choose folder")) }
                if (PublicStore.saveTreeUri(context) != null) {
                    TextButton(onClick = {
                        PublicStore.setSaveTreeUri(context, null)
                        saveLabel = PublicStore.saveLocationLabel(context)
                    }) { Text(tr("恢复默认", "Reset default")) }
                }
            }
            Text(
                tr("下载完成后文件导出到这里；默认是系统「下载/CloudRip」。自定义目录走系统文件夹选择（SAF），不需要存储权限，选择后立即生效。", "Downloaded files are exported here. Default is system Download/CloudRip. Custom folders use the system folder picker (SAF), no storage permission needed, effective immediately."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionLabel(tr("磁力 / BT 引擎", "Magnet / BT engine"))
        SettingCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(tr("Gopeed 内核", "Gopeed core"), style = MaterialTheme.typography.titleMedium)
                    Text(
                        when (engineState) {
                            GopeedEngine.State.NOT_INSTALLED ->
                                tr("未安装 · 需要 ${GopeedEngine.kernelAssetName()}（约 25 MB）", "Not installed · needs ${GopeedEngine.kernelAssetName()} (~25 MB)")
                            GopeedEngine.State.INSTALLED ->
                                tr("已导入 · libgojni.so ${formatSize(GopeedEngine.soSize(context))}", "Imported · libgojni.so ${formatSize(GopeedEngine.soSize(context))}") +
                                    if (GopeedEngine.pendingRestartForNewKernel) tr(" · 新内核需重启应用生效", " · restart app to apply new core") else ""
                            GopeedEngine.State.RUNNING ->
                                tr("运行中 · 核心版本 ${engineVersion.ifBlank { "未知" }}", "Running · core version ${engineVersion.ifBlank { "unknown" }}")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (engineState == GopeedEngine.State.NOT_INSTALLED) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        tr("本机 ABI：${GopeedEngine.preferredAbi()}", "Device ABI: ${GopeedEngine.preferredAbi()}"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (engineState == GopeedEngine.State.NOT_INSTALLED) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = { KernelProvisioner.startOnline(context) },
                        enabled = !KernelProvisioner.isRunning(),
                    ) { Text(tr("在线获取内核", "Download core online")) }
                    OutlinedButton(
                        onClick = { aarLauncher.launch(arrayOf("*/*")) },
                        enabled = !KernelProvisioner.isRunning(),
                    ) { Text(tr("导入本地 AAR", "Import local AAR")) }
                }
            } else {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val res = runCatching {
                                withContext(Dispatchers.IO) {
                                    if (GopeedEngine.state.value == GopeedEngine.State.RUNNING) GopeedEngine.stop()
                                    GopeedEngine.uninstall(context)
                                }
                            }
                            res.onSuccess {
                                Toast.makeText(context, g("内核已卸载", "Core uninstalled"), Toast.LENGTH_SHORT).show()
                            }.onFailure {
                                Toast.makeText(context, g("卸载失败：${it.message}", "Uninstall failed: ${it.message}"), Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                ) { Text(tr("卸载内核", "Uninstall core"), color = MaterialTheme.colorScheme.error) }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(tr("磁力 / BT 保存子目录", "Magnet / BT subfolder"), style = MaterialTheme.typography.titleMedium)
                    Text(
                        tr("应用专属下载目录下的子文件夹，默认 CloudRip；重启应用后生效（下载完成仍会导出到系统「下载」）", "Subfolder under the app-specific download dir, default CloudRip; takes effect after restart (completed files are still exported to system Downloads)"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = gopeedSubdir,
                    onValueChange = { raw ->
                        gopeedSubdir = raw.take(40)
                        GopeedEngine.setSubdir(context, gopeedSubdir)
                    },
                    singleLine = true,
                    modifier = Modifier.width(130.dp),
                )
            }
            OutlinedButton(onClick = {
                gopeedSubdir = GopeedEngine.setSubdir(context, gopeedSubdir)
                message = g("已保存磁力保存子目录：${gopeedSubdir}（内核运行中请重启应用生效）", "Magnet subfolder saved: ${gopeedSubdir} (restart the app if the core is running)")
            }) { Text(tr("保存子目录", "Save subfolder")) }
            Text(
                tr(
                    "磁力 / BT 任务由内置 Gopeed 内核（libgojni.so）解析种子并下载；内核来自 GitHub 仓库 " +
                        "${KernelProvisioner.KERNEL_REPO} 的 Release，按本机 ABI 自动挑包、下载后自动解包导入。" +
                        "下载完成会自动导出到系统「下载/CloudRip」，BT 下载完成后不做种。",
                    "Magnet / BT tasks are handled by the built-in Gopeed core (libgojni.so); the core comes from releases of ${KernelProvisioner.KERNEL_REPO}, picked for this device ABI, downloaded and imported automatically. Completed files are exported to system Downloads/CloudRip, and BT stops seeding once done."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionLabel(tr("外观", "Appearance"))
        SettingCard {
            val dynamicOn by ThemePrefs.dynamic.collectAsState()
            val supported = ThemePrefs.supported()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        tr("跟随壁纸取色", "Wallpaper-based colors"),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        if (supported) tr("使用系统 Material You 动态配色，颜色随壁纸变化；关闭则使用 CloudRip 自带青色主题", "Uses Material You dynamic colors from the wallpaper; off uses CloudRip's built-in teal theme")
                        else tr("需要 Android 12 及以上系统才支持动态取色", "Dynamic colors require Android 12 or later"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = dynamicOn,
                    enabled = supported,
                    onCheckedChange = { ThemePrefs.setDynamic(context, it) },
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            val themeMode by ThemePrefs.mode.collectAsState()
            Text(tr("深浅色模式", "Theme mode"), style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to tr("跟随系统", "System default"), 1 to tr("浅色", "Light"), 2 to tr("深色", "Dark")).forEach { (m, label) ->
                    FilterChip(
                        selected = themeMode == m,
                        onClick = { ThemePrefs.setMode(context, m) },
                        label = { Text(label) },
                        shape = MaterialTheme.shapes.small,
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                    )
                }
            }
        }

        SectionLabel(tr("语言", "Language"))
        SettingCard {
            val langMode by LangPrefs.mode.collectAsState()
            Text(tr("界面语言", "App language"), style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    LangPrefs.SYSTEM to tr(tr("跟随系统", "System default"), "System default"),
                    LangPrefs.ZH to "简体中文",
                    LangPrefs.EN to "English",
                ).forEach { (m, label) ->
                    FilterChip(
                        selected = langMode == m,
                        onClick = { LangPrefs.setMode(context, m) },
                        label = { Text(label) },
                        shape = MaterialTheme.shapes.small,
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                    )
                }
            }
            Text(
                tr("目前底部导航与设置页已支持中英文切换，其余页面将在后续版本跟进。", "Bottom navigation and Settings are translated now; other pages will follow in later updates."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionLabel(tr("更新", "Updates"))
        SettingCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        tr("检查更新", "Check for updates"),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        tr("当前版本 v$versionName · 通过 GitHub Release 检测", "Version v$versionName · checked via GitHub Releases"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilledTonalButton(
                    onClick = { runCheck() },
                    shape = MaterialTheme.shapes.large,
                ) {
                    Text(if (checking) tr("检查中…", "Checking…") else tr("检查更新", "Check for updates"))
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(tr("打开软件时自动检查", "Check automatically at launch"), style = MaterialTheme.typography.titleSmall)
                    Text(
                        tr("发现新版本时弹窗提示，可选择「稍后」跳过该版本", "Shows a dialog on new versions; choose Later to skip that version"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = autoCheck,
                    onCheckedChange = {
                        autoCheck = it
                        UpdateChecker.setAutoCheck(context, it)
                    },
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(tr("查看公告", "View announcement"), style = MaterialTheme.typography.titleSmall)
                    Text(
                        tr("拉取并显示最新公告（已读过的也会显示）", "Fetch and show the latest announcement (even if already read)"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilledTonalButton(
                    onClick = {
                        // 有缓存先秒开，再后台拉最新内容覆盖
                        val cached = Announcement.cached(context)
                        if (!cached.isNullOrBlank()) announcementText = cached
                        scope.launch {
                            val text = Announcement.fetchOrCached(context, UpdateChecker.repo(context))
                            if (text.isNullOrBlank()) {
                                if (cached.isNullOrBlank()) {
                                    Toast.makeText(
                                        context,
                                        g("公告加载失败，请检查网络", "Failed to load announcement; check your network"),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            } else {
                                announcementText = text
                            }
                        }
                    },
                    shape = MaterialTheme.shapes.large,
                ) { Text(tr("查看", "View")) }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { editRepo = true }
                    .padding(vertical = 2.dp),
            ) {
                Text(tr("更新仓库（GitHub owner/repo）", "Update repo (GitHub owner/repo)"), style = MaterialTheme.typography.titleSmall)
                Text(
                    repo,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    tr("默认指向参考项目仓库，点击可改成你自己的仓库；仓库发布带 .apk 的 Release 即可推送更新。", "Defaults to the reference repo; tap to use your own. Push updates by publishing Releases with an .apk."),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionLabel(tr("账号与安全", "Accounts & security"))
        SettingCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(tr("导出认证备份", "Export auth backup"), style = MaterialTheme.typography.titleSmall)
                    Text(
                        tr("用口令派生的 AES-256-GCM 密钥加密全部平台登录凭证，生成 .crbak 文件保存到「下载/CloudRip」并唤起分享", "Encrypts all platform credentials with a passphrase-derived AES-256-GCM key into a .crbak file in Download/CloudRip and opens share sheet"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilledTonalButton(onClick = {
                    backupPass = ""
                    backupMsg = null
                    exportDialog = true
                }) { Text(tr("导出", "Export")) }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(tr("导入认证备份", "Import auth backup"), style = MaterialTheme.typography.titleSmall)
                    Text(
                        tr("选择之前导出的 .crbak 文件并输入口令；同名平台会覆盖本机凭证", "Pick a previously exported .crbak file and enter its passphrase; same platforms overwrite local credentials"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilledTonalButton(onClick = { importLauncher.launch(arrayOf("*/*")) }) { Text(tr("导入", "Import")) }
            }
        }

        SectionLabel(tr("关于", "About"))
        SettingCard {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text("CloudRip", style = MaterialTheme.typography.titleMedium)
                Text(
                    tr("v$versionName · 原创实现 · marin.cloudrip", "v$versionName · Original implementation · marin.cloudrip"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}) · ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(tr("保存目录", "Save folder"), style = MaterialTheme.typography.titleSmall)
                Text(
                    saveLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                tr("文件保存在应用专属目录，不需要存储权限；卸载应用时会被系统一并删除，重要文件请自行导出。", "Files live in the app-specific directory without storage permission and are removed on uninstall; export important files yourself."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            OutlinedButton(
                onClick = {
                    val shared = marin.cloudrip.core.Diag.share(context)
                    if (!shared) android.widget.Toast.makeText(context, tt("导出失败", "Export failed"), android.widget.Toast.LENGTH_SHORT).show()
                },
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(tr("导出诊断日志", "Export diagnostics"), style = MaterialTheme.typography.titleSmall)
            }
            OutlinedButton(
                onClick = {
                    val items = marin.cloudrip.core.HistoryStore.items.value
                    if (items.isEmpty()) {
                        android.widget.Toast.makeText(context, tt("暂无解析历史", "No resolve history yet"), android.widget.Toast.LENGTH_SHORT).show()
                    } else {
                        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
                        fun esc(v: String): String = "\"" + v.replace("\"", "\"\"") + "\""
                        val csv = buildString {
                            appendLine("url,title,platform,time,bookmarked")
                            items.forEach { h ->
                                appendLine(listOf(esc(h.url), esc(h.title), esc(h.platform), esc(fmt.format(java.util.Date(h.time))), if (h.bookmarked) "1" else "0").joinToString(","))
                            }
                        }
                        val uri = marin.cloudrip.core.PublicStore.saveBytesToDownloads(
                            context,
                            "cloudrip-history-${System.currentTimeMillis()}.csv",
                            "text/csv",
                            csv.toByteArray(Charsets.UTF_8),
                        )
                        android.widget.Toast.makeText(context, if (uri != null) g("已导出解析历史（${items.size} 条）到下载目录", "Exported ${items.size} history entries to Downloads") else tt("导出失败", "Export failed"), android.widget.Toast.LENGTH_SHORT).show()
                    }
                },
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(tr("导出解析历史（CSV）", "Export history (CSV)"), style = MaterialTheme.typography.titleSmall)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val repoSlug = UpdateChecker.repo(context)
                listOf(
                    tr("项目主页", "Homepage") to "https://github.com/$repoSlug",
                    tr("问题反馈", "Issues") to "https://github.com/$repoSlug/issues",
                    tr("发布页", "Releases") to "https://github.com/$repoSlug/releases",
                ).forEach { (label, url) ->
                    TextButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text(label, maxLines = 1) }
                }
            }
        }

        SectionLabel(tr("支持开发", "Support development"))
        SettingCard {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    tr("如果 CloudRip 对你有帮助，欢迎扫码赞赏支持开发", "If CloudRip helps you, scan the QR code to support development"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Image(
                    painter = painterResource(R.drawable.support_qr),
                    contentDescription = tr("支持开发赞赏码", "Development support QR code"),
                    modifier = Modifier
                        .width(240.dp)
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(16.dp)),
                    contentScale = ContentScale.Fit,
                )
                Text(
                    tr("感谢你的支持！", "Thank you for your support!"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    // ---- 修改更新仓库弹窗
    if (editRepo) {
        var text by remember {
            mutableStateOf(
                UpdateChecker.repo(context).let { if (it == UpdateChecker.DEFAULT_REPO) "" else it }
            )
        }
        AlertDialog(
            onDismissRequest = { editRepo = false },
            title = { Text(tr("设置更新仓库", "Update repository")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        tr(
                            "填写 GitHub 的 owner/repo，也可以直接粘贴 https://github.com/owner/repo 地址。留空则恢复默认（${UpdateChecker.DEFAULT_REPO}）。",
                            "Enter GitHub owner/repo, or paste a https://github.com/owner/repo URL. Leave empty to restore the default (${UpdateChecker.DEFAULT_REPO})."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("owner/repo") },
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val clean = UpdateChecker.normalizeRepo(text)
                    val finalRepo = clean.ifEmpty { UpdateChecker.DEFAULT_REPO }
                    UpdateChecker.setRepo(context, finalRepo)
                    repo = UpdateChecker.repo(context)
                    editRepo = false
                }) { Text(tr("保存", "Save")) }
            },
            dismissButton = {
                TextButton(onClick = { editRepo = false }) { Text(tr("取消", "Cancel")) }
            },
        )
    }

    // ---- 导出备份：输入口令
    if (exportDialog) {
        AlertDialog(
            onDismissRequest = { exportDialog = false },
            title = { Text(tr("设置备份口令", "Set backup passphrase")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        tr("口令至少 4 位，导入时需要输入同一口令；忘记口令无法恢复。", "At least 4 characters; use the same passphrase to import. A forgotten passphrase cannot be recovered."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = backupPass,
                        onValueChange = { backupPass = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        label = { Text(tr("备份口令", "Passphrase")) },
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val pass = backupPass
                    if (pass.length < 4) {
                        Toast.makeText(context, tt("口令至少 4 位", "At least 4 characters"), Toast.LENGTH_SHORT).show()
                    } else {
                        val (payload, count) = AuthBackup.buildPayload()
                        val bytes = AuthBackup.encrypt(payload, pass)
                        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
                        val name = "CloudRip-backup-$ts.crbak"
                        val uri = PublicStore.saveBytesToDownloads(context, name, "application/octet-stream", bytes)
                        exportDialog = false
                        if (uri == null) {
                            backupMsg = g("保存备份失败（无法写入下载目录）", "Failed to save backup (cannot write to Downloads)")
                        } else {
                            backupMsg = g("已导出 $count 个平台的凭证：$name", "Exported credentials for $count platforms: $name")
                            runCatching {
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "application/octet-stream"
                                    putExtra(Intent.EXTRA_STREAM, Uri.parse(uri))
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(Intent.createChooser(share, tt("分享认证备份", "Share auth backup")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }
                    }
                }) { Text(tr("导出", "Export")) }
            },
            dismissButton = { TextButton(onClick = { exportDialog = false }) { Text(tr("取消", "Cancel")) } },
        )
    }

    // ---- 导入备份：输入口令
    if (importDialog) {
        AlertDialog(
            onDismissRequest = { importDialog = false; pendingImport = null },
            title = { Text(tr("输入备份口令", "Enter backup passphrase")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        tr("口令错误或文件损坏将无法导入；导入会覆盖同平台的现有账号。", "Wrong passphrase or corrupted file cannot be imported; existing accounts for the same platforms will be overwritten."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = backupPass,
                        onValueChange = { backupPass = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        label = { Text(tr("备份口令", "Passphrase")) },
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val bytes = pendingImport
                    val pass = backupPass
                    importDialog = false
                    pendingImport = null
                    if (bytes == null) return@TextButton
                    val payload = AuthBackup.decrypt(bytes, pass)
                    if (payload == null) {
                        backupMsg = g("导入失败：口令错误或备份文件已损坏", "Import failed: wrong passphrase or corrupted backup file")
                    } else {
                        val n = runCatching { AuthBackup.applyPayload(payload, merge = true) }.getOrElse { e ->
                            backupMsg = g("导入失败：${e.message ?: "格式错误"}", "Import failed: ${e.message ?: "invalid format"}")
                            return@TextButton
                        }
                        backupMsg = g("已恢复 $n 个平台的登录凭证，可到「账号」页查看", "Restored credentials for $n platforms; view them on the Account tab")
                    }
                }) { Text(tr("导入", "Import")) }
            },
            dismissButton = { TextButton(onClick = { importDialog = false; pendingImport = null }) { Text(tr("取消", "Cancel")) } },
        )
    }

    // ---- 备份结果提示
    backupMsg?.let { msg ->
        AlertDialog(
            onDismissRequest = { backupMsg = null },
            title = { Text(tr("认证备份", "Auth backup")) },
            text = { Text(msg, style = MaterialTheme.typography.bodyMedium) },
            confirmButton = { TextButton(onClick = { backupMsg = null }) { Text(tr("知道了", "Got it")) } },
        )
    }

    // ---- 手动查看公告
    announcementText?.let { text ->
        AnnouncementDialog(
            text = text,
            onClose = {
                Announcement.markSeen(context, text)
                announcementText = null
            },
        )
    }

    // ---- 手动检查发现新版本
    foundRelease?.let { rel ->
        UpdateDialog(
            release = rel,
            currentVersion = versionName,
            onDismiss = { foundRelease = null },
            dismissText = g("关闭", "Close"),
        )
    }

    // ---- 内核获取/导入进度弹窗（进行中不可点空白关闭）
    if (provisionPhase !is KernelProvisioner.Phase.Idle) {
        KernelPhaseDialog(
            phase = provisionPhase,
            onCancel = { KernelProvisioner.cancel() },
            onDismiss = { KernelProvisioner.reset() },
        )
    }

    // ---- 已是最新 / 检查失败提示
    message?.let { msg ->
        AlertDialog(
            onDismissRequest = { message = null },
            title = { Text(tr("检查更新", "Check for updates")) },
            text = { Text(msg, style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(onClick = { message = null }) { Text(tr("知道了", "Got it")) }
            },
        )
    }
}

/** 内核在线获取 / 本地导入的进度弹窗：进行中只能「取消」，完成后点「关闭」 */
@Composable
private fun KernelPhaseDialog(
    phase: KernelProvisioner.Phase,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val downloading = phase as? KernelProvisioner.Phase.Downloading
    val done = phase as? KernelProvisioner.Phase.Done
    val failed = phase as? KernelProvisioner.Phase.Failed
    val finished = done != null || failed != null
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = {
            Text(
                when {
                    done != null -> tr("内核已导入", "Core imported")
                    failed != null -> tr("内核获取失败", "Failed to get core")
                    else -> tr("获取 Gopeed 内核", "Get Gopeed core")
                }
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    when (phase) {
                        is KernelProvisioner.Phase.FetchingRelease -> tr("正在获取最新版本…", "Fetching latest release…")
                        is KernelProvisioner.Phase.Downloading -> tr("正在下载内核包…", "Downloading core package…")
                        is KernelProvisioner.Phase.Importing -> tr("正在解包导入 libgojni.so…", "Extracting and importing libgojni.so…")
                        is KernelProvisioner.Phase.Done -> tr("${phase.fileName} 已解出 libgojni.so ${formatSize(phase.bytes)}", "${phase.fileName} extracted libgojni.so ${formatSize(phase.bytes)}")
                        is KernelProvisioner.Phase.Failed -> phase.message
                        else -> ""
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (failed != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
                when {
                    downloading != null -> {
                        val known = downloading.total > 0L
                        if (known) {
                            LinearProgressIndicator(
                                progress = { (downloading.downloaded.toFloat() / downloading.total).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text(
                                "${(downloading.downloaded * 100 / downloading.total)}% · ${formatSize(downloading.downloaded)} / ${formatSize(downloading.total)}" +
                                    if (downloading.speedBps > 0L) " · ${formatSize(downloading.speedBps)}/s" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(
                                tr("已下载 ${formatSize(downloading.downloaded)}", "Downloaded ${formatSize(downloading.downloaded)}") +
                                    if (downloading.speedBps > 0L) " · ${formatSize(downloading.speedBps)}/s" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    !finished -> LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (done != null) {
                    Text(
                        if (GopeedEngine.pendingRestartForNewKernel)
                            tr("内核文件已换新，但本进程已加载过旧内核，需要重启应用才会用上新内核。", "The core file was replaced, but this process already loaded the old core; restart the app to use the new one.")
                        else tr("内核文件已就位，磁力 / BT 任务会自动启动引擎。", "The core file is ready; magnet / BT tasks will start the engine automatically."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            if (finished) {
                TextButton(onClick = onDismiss) { Text(tr("关闭", "Close")) }
            } else {
                TextButton(onClick = onCancel) { Text(tr("取消", "Cancel"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        },
    )
}
