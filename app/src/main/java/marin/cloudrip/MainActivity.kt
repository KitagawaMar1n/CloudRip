package marin.cloudrip

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarDefaults
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import marin.cloudrip.core.Platform
import marin.cloudrip.core.Announcement
import marin.cloudrip.core.UpdateChecker
import marin.cloudrip.core.TorrentFile
import marin.cloudrip.download.DownloadEngine
import marin.cloudrip.ui.LocalAppZh
import marin.cloudrip.ui.tr
import marin.cloudrip.ui.g
import marin.cloudrip.ui.AccountScreen
import marin.cloudrip.ui.CloudDriveScreen
import marin.cloudrip.ui.CloudRipTheme
import marin.cloudrip.ui.AnnouncementDialog
import marin.cloudrip.ui.FloatResolveService
import marin.cloudrip.ui.DownloadScreen
import marin.cloudrip.core.SessionStore
import marin.cloudrip.ui.GuangYaLoginScreen
import marin.cloudrip.ui.ILanzouLoginScreen
import marin.cloudrip.ui.LanzouLoginScreen
import marin.cloudrip.ui.LoginScreen
import marin.cloudrip.ui.XunleiLoginScreen
import marin.cloudrip.ui.ResolveScreen
import marin.cloudrip.ui.SettingsScreen
import marin.cloudrip.ui.UpdateDialog
import marin.cloudrip.ui.WelcomeScreen
import marin.cloudrip.ui.bouncySpring
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    /** 其他应用「分享 → CloudRip」送进来的文本 */
    private val sharedText = MutableStateFlow<String?>(null)
    /** 深链 cloudrip://downloads 时直接打开的 Tab（null = 默认解析页） */
    private val deepTab = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        DownloadEngine.init(applicationContext)
        FloatResolveService.resumeIfEnabled(applicationContext)
        handleIntent(intent)
        setContent {
            CloudRipTheme {
                val appCtx = applicationContext
                val langMode by marin.cloudrip.core.LangPrefs.mode.collectAsState()
                val zh = remember(langMode) { marin.cloudrip.core.LangPrefs.isChinese(appCtx, langMode) }
                val prefs = remember { appCtx.getSharedPreferences(PREFS, MODE_PRIVATE) }
                var onboarded by remember { mutableStateOf(prefs.getBoolean(KEY_ONBOARDED, false)) }
                CompositionLocalProvider(LocalAppZh provides zh) {
                AnimatedContent(
                    targetState = onboarded,
                    transitionSpec = { fadeIn(tween(260)) togetherWith fadeOut(tween(200)) },
                    modifier = Modifier.fillMaxSize(),
                    label = "onboardingGate",
                ) { done ->
                    if (done) {
                        AppRoot(sharedText, deepTab)
                    } else {
                        WelcomeScreen(onFinish = {
                            prefs.edit().putBoolean(KEY_ONBOARDED, true).apply()
                            onboarded = true
                        })
                    }
                }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    companion object {
        const val PREFS = "cloudrip_settings"
        const val KEY_ONBOARDED = "onboarding_done"
    }

    private fun handleIntent(intent: Intent?) {
        // 打开 / 分享 .torrent 种子文件：读入 bencode 转成 magnet 再交给解析页
        if (intent?.action == Intent.ACTION_VIEW && intent.data?.scheme != "cloudrip") {
            val uri = intent.data
            if (uri != null) {
                val mime = intent.type ?: runCatching { contentResolver.getType(uri) }.getOrNull()
                if (TorrentFile.isTorrent(mime, uri.lastPathSegment)) {
                    importTorrent(uri)
                    return
                }
            }
        }
        if (intent?.action == Intent.ACTION_SEND) {
            val stream: android.net.Uri? = if (android.os.Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (stream != null && TorrentFile.isTorrent(intent.type, stream.lastPathSegment)) {
                importTorrent(stream)
                return
            }
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!text.isNullOrBlank()) sharedText.value = text
        }
        // 深链：cloudrip://resolve?url=<链接>（或 ?text= / 路径段）；cloudrip://downloads 直接打开下载页
        if (intent?.action == Intent.ACTION_VIEW && intent.data?.scheme == "cloudrip") {
            val uri = intent.data
            if (uri?.host == "downloads") {
                deepTab.value = MainTab.Download.name
            } else {
                val q = uri?.getQueryParameter("url") ?: uri?.getQueryParameter("text") ?: uri?.lastPathSegment
                if (!q.isNullOrBlank() && q != "resolve") sharedText.value = q
            }
        }
    }

    /** 读取 .torrent 内容并转成 magnet；成功写入 sharedText 触发解析页自动解析，失败给出 Toast */
    private fun importTorrent(uri: android.net.Uri) {
        Thread {
            val magnet = runCatching {
                contentResolver.openInputStream(uri)?.use { input ->
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        total += n
                        if (total > 8 * 1024 * 1024) throw java.io.IOException(g("种子文件过大", "Torrent file is too large"))
                        buf.write(chunk, 0, n)
                    }
                    TorrentFile.toMagnet(buf.toByteArray(), uri.lastPathSegment.orEmpty())
                }
            }.getOrNull()
            runOnUiThread {
                if (magnet.isNullOrBlank()) {
                    android.widget.Toast.makeText(this, g("种子文件解析失败（不是有效的 .torrent）", "Failed to parse torrent file (not a valid .torrent)"), android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    sharedText.value = magnet
                }
            }
        }.start()
    }
}

/** 底部导航的 4 个 Tab：解析 / 账号 / 下载 / 设置（同 YunX 的排布） */
private enum class MainTab(
    val title: String,
    val selectedIcon: ImageVector,
    val icon: ImageVector,
) {
    Resolve("解析", Icons.Filled.Link, Icons.Outlined.Link),
    Cloud("云盘", Icons.Filled.Cloud, Icons.Outlined.Cloud),
    Account("账号", Icons.Filled.AccountCircle, Icons.Outlined.AccountCircle),
    Download("下载", Icons.Filled.Download, Icons.Outlined.Download),
    Settings("设置", Icons.Filled.Settings, Icons.Outlined.Settings),
}

@Composable
private fun AppRoot(sharedText: MutableStateFlow<String?>, deepTab: MutableStateFlow<String?>) {
    val langCtx = LocalContext.current
    val langMode by marin.cloudrip.core.LangPrefs.mode.collectAsState()
    val zh = remember(langMode) { marin.cloudrip.core.LangPrefs.isChinese(langCtx, langMode) }
    CompositionLocalProvider(LocalAppZh provides zh) {
        AppRootInner(sharedText, deepTab)
    }
}

@Composable
private fun AppRootInner(sharedText: MutableStateFlow<String?>, deepTab: MutableStateFlow<String?>) {
    var tab by rememberSaveable { mutableStateOf(MainTab.Resolve) }
    val pendingDeepTab by deepTab.collectAsState()
    LaunchedEffect(pendingDeepTab) {
        when (pendingDeepTab) {
            MainTab.Download.name -> { tab = MainTab.Download; deepTab.value = null }
            MainTab.Account.name -> { tab = MainTab.Account; deepTab.value = null }
            MainTab.Settings.name -> { tab = MainTab.Settings; deepTab.value = null }
        }
    }
    /** 非空时全屏盖住登录页（连底部导航一起盖住）；下面的主页保持在场，登录返回后状态不丢 */
    var loginPlatform by remember { mutableStateOf<Platform?>(null) }
    /** 每次登录返回 +1，通知账号页 / 文件列表刷新登录态 */
    var loginVersion by remember { mutableIntStateOf(0) }

    // ---- 启动自动检查更新（GitHub Release）：有新版本且不是用户点过「稍后」的版本才弹窗
    val ctx = LocalContext.current
    var updateRelease by remember { mutableStateOf<UpdateChecker.Release?>(null) }
    var announcement by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        val repo = UpdateChecker.repo(ctx)
        // 有本地缓存且未读：立刻弹出，不必等网络
        val cached = Announcement.cached(ctx)
        if (!cached.isNullOrBlank() && Announcement.isNew(ctx, cached)) announcement = cached
        val text = Announcement.fetchOrCached(ctx, repo) ?: return@LaunchedEffect
        if (Announcement.isNew(ctx, text) && text != cached) announcement = text
    }
    LaunchedEffect(Unit) {
        if (!UpdateChecker.autoCheck(ctx)) return@LaunchedEffect
        val rel = UpdateChecker.fetchLatest(UpdateChecker.repo(ctx)).getOrNull() ?: return@LaunchedEffect
        val cur = UpdateChecker.currentVersion(ctx)
        if (UpdateChecker.isNewer(rel.tag, cur) && UpdateChecker.skippedTag(ctx) != rel.tag) {
            updateRelease = rel
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        MainScaffold(
            tab = tab,
            sharedText = sharedText,
            loginVersion = loginVersion,
            onTabSelected = { tab = it },
            onLogin = { loginPlatform = it },
        )

        // 登录页盖在上面：从右侧整屏弹性滑入，关闭时整屏滑出
        AnimatedContent(
            targetState = loginPlatform,
            transitionSpec = {
                if (targetState != null) {
                    (slideInHorizontally(bouncySpring()) { it } + fadeIn(tween(160)))
                        .togetherWith(fadeOut(tween(120)))
                } else {
                    fadeIn(tween(200))
                        .togetherWith(slideOutHorizontally(tween(240)) { it } + fadeOut(tween(180)))
                }
            },
            modifier = Modifier.fillMaxSize(),
            label = "loginOverlay",
        ) { lp ->
            if (lp != null) {
                val close: () -> Unit = {
                    SessionStore.cancelPendingAdd(lp)
                    loginPlatform = null
                    loginVersion++
                }
                if (lp == Platform.GUANGYA) {
                    GuangYaLoginScreen(onClose = close)
                } else if (lp == Platform.ILANZOU) {
                    ILanzouLoginScreen(onClose = close)
                } else if (lp == Platform.LANZOU) {
                    LanzouLoginScreen(onClose = close)
                } else if (lp == Platform.XUNLEI) {
                    XunleiLoginScreen(onClose = close)
                } else {
                    LoginScreen(platform = lp, onClose = close)
                }
            } else {
                Box(modifier = Modifier.fillMaxSize())
            }
        }
    }

    updateRelease?.let { rel ->
        UpdateDialog(
            release = rel,
            currentVersion = UpdateChecker.currentVersion(ctx),
            onDismiss = {
                UpdateChecker.setSkippedTag(ctx, rel.tag)
                updateRelease = null
            },
        )
    }

    if (updateRelease == null) {
        announcement?.let { text ->
            AnnouncementDialog(
                text = text,
                onClose = {
                    Announcement.markSeen(ctx, text)
                    announcement = null
                },
            )
        }
    }
}

@Composable
private fun MainScaffold(
    tab: MainTab,
    sharedText: MutableStateFlow<String?>,
    loginVersion: Int,
    onTabSelected: (MainTab) -> Unit,
    onLogin: (Platform) -> Unit,
) {
    val stateHolder = rememberSaveableStateHolder()
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        bottomBar = { MainBottomBar(tab, onTabSelected) },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            AnimatedContent(
                targetState = tab,
                transitionSpec = {
                    // 按 Tab 顺序决定方向：向右切 → 新页从右侧弹性滑入；向左切反向
                    val forward = targetState.ordinal > initialState.ordinal
                    val sign = if (forward) 1 else -1
                    (slideInHorizontally(bouncySpring()) { sign * it / 5 } + fadeIn(tween(180)))
                        .togetherWith(slideOutHorizontally(tween(200)) { -sign * it / 5 } + fadeOut(tween(140)))
                },
                modifier = Modifier.fillMaxSize(),
                label = "mainTab",
            ) { t ->
                stateHolder.SaveableStateProvider(t.name) {
                    when (t) {
                        MainTab.Resolve -> ResolveScreen(sharedText, loginVersion, onLogin)
                        MainTab.Cloud -> CloudDriveScreen(loginVersion, onLogin)
                        MainTab.Account -> AccountScreen(loginVersion, onLogin)
                        MainTab.Download -> DownloadScreen()
                        MainTab.Settings -> SettingsScreen()
                    }
                }
            }
        }
    }
}

/**
 * 底部导航条：Material 3 Expressive 的 ShortNavigationBar，
 * 选中项自带形状指示器 + 弹簧动效；外层同色 Box 把高度托到 80dp。
 */
@Composable
private fun tabLabel(t: MainTab): String = when (t) {
    MainTab.Resolve -> tr("解析", "Resolve")
    MainTab.Cloud -> tr("云盘", "Cloud")
    MainTab.Account -> tr("账号", "Account")
    MainTab.Download -> tr("下载", "Downloads")
    MainTab.Settings -> tr("设置", "Settings")
}

@Composable
private fun MainBottomBar(current: MainTab, onTabSelected: (MainTab) -> Unit) {
    val barColor = ShortNavigationBarDefaults.containerColor
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 80.dp)
            .background(barColor),
        contentAlignment = Alignment.Center,
    ) {
        ShortNavigationBar(containerColor = barColor) {
            MainTab.entries.forEach { t ->
                ShortNavigationBarItem(
                    selected = current == t,
                    onClick = { onTabSelected(t) },
                    icon = {
                        Icon(
                            imageVector = if (current == t) t.selectedIcon else t.icon,
                            contentDescription = tabLabel(t),
                        )
                    },
                    label = { Text(tabLabel(t)) },
                )
            }
        }
    }
}