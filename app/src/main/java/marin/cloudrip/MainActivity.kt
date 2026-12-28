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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.AccountCircle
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import marin.cloudrip.core.UpdateChecker
import marin.cloudrip.download.DownloadEngine
import marin.cloudrip.ui.AccountScreen
import marin.cloudrip.ui.CloudRipTheme
import marin.cloudrip.ui.DownloadScreen
import marin.cloudrip.ui.LoginScreen
import marin.cloudrip.ui.ResolveScreen
import marin.cloudrip.ui.SettingsScreen
import marin.cloudrip.ui.UpdateDialog
import marin.cloudrip.ui.WelcomeScreen
import marin.cloudrip.ui.bouncySpring
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    /** 其他应用「分享 → CloudRip」送进来的文本 */
    private val sharedText = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        DownloadEngine.init(applicationContext)
        handleIntent(intent)
        setContent {
            CloudRipTheme {
                val appCtx = applicationContext
                val prefs = remember { appCtx.getSharedPreferences(PREFS, MODE_PRIVATE) }
                var onboarded by remember { mutableStateOf(prefs.getBoolean(KEY_ONBOARDED, false)) }
                AnimatedContent(
                    targetState = onboarded,
                    transitionSpec = { fadeIn(tween(260)) togetherWith fadeOut(tween(200)) },
                    modifier = Modifier.fillMaxSize(),
                    label = "onboardingGate",
                ) { done ->
                    if (done) {
                        AppRoot(sharedText)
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    companion object {
        const val PREFS = "cloudrip_settings"
        const val KEY_ONBOARDED = "onboarding_done"
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!text.isNullOrBlank()) sharedText.value = text
        }
    }
}

/** 底部导航的 4 个 Tab：解析 / 账号 / 下载 / 设置（同 YunX 的排布） */
private enum class MainTab(
    val title: String,
    val selectedIcon: ImageVector,
    val icon: ImageVector,
) {
    Resolve("解析", Icons.Filled.Link, Icons.Outlined.Link),
    Account("账号", Icons.Filled.AccountCircle, Icons.Outlined.AccountCircle),
    Download("下载", Icons.Filled.Download, Icons.Outlined.Download),
    Settings("设置", Icons.Filled.Settings, Icons.Outlined.Settings),
}

@Composable
private fun AppRoot(sharedText: MutableStateFlow<String?>) {
    var tab by rememberSaveable { mutableStateOf(MainTab.Resolve) }
    /** 非空时全屏盖住登录页（连底部导航一起盖住）；下面的主页保持在场，登录返回后状态不丢 */
    var loginPlatform by remember { mutableStateOf<Platform?>(null) }
    /** 每次登录返回 +1，通知账号页 / 文件列表刷新登录态 */
    var loginVersion by remember { mutableIntStateOf(0) }

    // ---- 启动自动检查更新（GitHub Release）：有新版本且不是用户点过「稍后」的版本才弹窗
    val ctx = LocalContext.current
    var updateRelease by remember { mutableStateOf<UpdateChecker.Release?>(null) }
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
                LoginScreen(platform = lp, onClose = {
                    loginPlatform = null
                    loginVersion++
                })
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
                            contentDescription = t.title,
                        )
                    },
                    label = { Text(t.title) },
                )
            }
        }
    }
}