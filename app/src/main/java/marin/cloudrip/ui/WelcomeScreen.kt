package marin.cloudrip.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import marin.cloudrip.R
import marin.cloudrip.core.UpdateChecker
import marin.cloudrip.util.Permissions
import kotlinx.coroutines.launch

/**
 * 首次启动欢迎引导（3 页：欢迎 / 用户协议 / 权限准备）。
 * 流体渐变光斑背景 + 弹性翻页 + 底部圆点指示器，全部状态都在本页内闭环；
 * 点「开始使用」后由 MainActivity 写入 onboarding_done 并切到主界面。
 */
@Composable
fun WelcomeScreen(onFinish: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pagerState = androidx.compose.foundation.pager.rememberPagerState(pageCount = { 3 })

    // ---- 存储权限：Android 9- 必须授权才能点「开始使用」；10+ 无需授权
    val storageRequired = Permissions.storagePermissionRequired()
    var storageGranted by remember { mutableStateOf(Permissions.storageGranted(context)) }
    var storageDenied by remember { mutableStateOf(false) }

    val storageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        storageGranted = granted
        if (!granted) storageDenied = true
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                storageGranted = Permissions.storageGranted(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val requestStorage: () -> Unit = {
        if (!storageGranted) {
            if (!storageRequired) {
                // 10+ 不需要授权，直接提示已就绪
                storageGranted = Permissions.storageGranted(context)
            } else if (storageDenied) {
                Permissions.openAppDetails(context)
            } else {
                storageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }

    val versionName = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.7.0"
        }.getOrDefault("0.7.0")
    }
    val repo = remember { UpdateChecker.repo(context) }

    val finishEnabled = !(storageRequired && !storageGranted)
    val pageCount = 3

    Box(modifier = Modifier.fillMaxSize()) {
        BlobBackground(modifier = Modifier.fillMaxSize())

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            androidx.compose.foundation.pager.HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) { page ->
                // 翻页时相邻页做轻微视差位移 + 透明度变化
                val offset = ((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction)
                    .coerceIn(-1f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            translationX = offset * 90.dp.toPx() * 0.35f
                            alpha = (1f - kotlin.math.abs(offset) * 0.55f).coerceIn(0.2f, 1f)
                        },
                ) {
                    when (page) {
                        0 -> WelcomePage(versionName, repo)
                        1 -> TermsPage()
                        else -> PermissionPage(
                            storageGranted = storageGranted,
                            storageDenied = storageDenied,
                            storageRequired = storageRequired,
                            onRequestStorage = requestStorage,
                        )
                    }
                }
            }

            OnboardingBottomBar(
                page = pagerState.currentPage,
                pageCount = pageCount,
                finishEnabled = finishEnabled,
                onPrev = {
                    scope.launch { pagerState.animateScrollToPage(pagerState.currentPage - 1) }
                },
                onNext = {
                    scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
                },
                onFinish = onFinish,
            )
        }
    }
}

// ---------------------------------------------------------------------------- 背景

/** 流体渐变光斑背景：底色渐变 + 3 个缓慢漂移的径向光斑 */
@Composable
private fun BlobBackground(modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    val baseBrush = remember(cs.surface, cs.primaryContainer, cs.tertiaryContainer) {
        Brush.verticalGradient(
            listOf(
                cs.primaryContainer.copy(alpha = 0.55f),
                cs.surface,
                cs.tertiaryContainer.copy(alpha = 0.40f),
            )
        )
    }
    val c1 = cs.primary.copy(alpha = 0.30f)
    val c2 = cs.tertiary.copy(alpha = 0.28f)
    val c3 = cs.secondary.copy(alpha = 0.26f)
    val clear = Color.Transparent

    val t = rememberInfiniteTransition(label = "blobBackground")
    val p1 by t.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(17000, easing = LinearEasing), RepeatMode.Reverse),
        label = "p1",
    )
    val p2 by t.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(22300, easing = LinearEasing), RepeatMode.Reverse),
        label = "p2",
    )
    val p3 by t.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(27600, easing = LinearEasing), RepeatMode.Reverse),
        label = "p3",
    )

    Canvas(modifier = modifier) {
        drawRect(brush = baseBrush)
        fun blob(cx: Float, cy: Float, r: Float, color: Color) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(color, color.copy(alpha = color.alpha * 0.4f), clear),
                    center = Offset(cx, cy),
                    radius = r,
                ),
                radius = r,
                center = Offset(cx, cy),
            )
        }
        val w = size.width
        val h = size.height
        val minD = size.minDimension
        blob(w * (0.12f + 0.26f * p1), h * (0.14f + 0.10f * p2), minD * 0.62f, c1)
        blob(w * (0.92f - 0.24f * p2), h * (0.42f + 0.16f * p1), minD * 0.58f, c2)
        blob(w * (0.22f + 0.40f * p3), h * (0.86f - 0.16f * p2), minD * 0.56f, c3)
    }
}

// ---------------------------------------------------------------------------- 第 1 页：欢迎

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WelcomePage(versionName: String, repo: String) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val iconScale by animateFloatAsState(
        targetValue = 1f,
        animationSpec = bouncySpring(),
        label = "iconPop",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(34.dp))

        // 应用图标：彩色渐变衬底 + 圆角图标
        Box(
            modifier = Modifier
                .size(118.dp)
                .graphicsLayer {
                    scaleX = iconScale
                    scaleY = iconScale
                }
                .shadow(18.dp, RoundedCornerShape(32.dp), ambientColor = cs.primary, spotColor = cs.primary)
                .clip(RoundedCornerShape(32.dp))
                .background(
                    Brush.linearGradient(
                        listOf(cs.primary, cs.primary.copy(alpha = 0.75f), cs.tertiary)
                    )
                ),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(R.drawable.ic_logo_cloudrip),
                contentDescription = "CloudRip",
                modifier = Modifier.size(88.dp).clip(RoundedCornerShape(22.dp)),
                contentScale = ContentScale.Fit,
            )
        }

        Spacer(Modifier.height(22.dp))
        Text(
            text = "CloudRip",
            style = MaterialTheme.typography.headlineLarge,
            fontWeight = FontWeight.Bold,
            color = cs.onSurface,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "CloudRip · v$versionName",
            style = MaterialTheme.typography.labelLarge,
            color = cs.onSurfaceVariant,
        )
        Spacer(Modifier.height(14.dp))
        Text(
            text = tr("全网盘分享链接解析\n多线程极速下载，一个应用全搞定", "Resolve share links from any cloud drive\nFast multi-thread downloads, all in one app"),
            style = MaterialTheme.typography.bodyLarge,
            color = cs.onSurfaceVariant,
            textAlign = TextAlign.Center,
            lineHeight = 24.sp,
        )

        Spacer(Modifier.height(22.dp))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(
                marin.cloudrip.core.Platform.QUARK, marin.cloudrip.core.Platform.UC, marin.cloudrip.core.Platform.XUNLEI,
                marin.cloudrip.core.Platform.BAIDU, marin.cloudrip.core.Platform.PAN123, marin.cloudrip.core.Platform.C139,
                marin.cloudrip.core.Platform.DOUYIN, marin.cloudrip.core.Platform.KUAISHOU, marin.cloudrip.core.Platform.BILIBILI,
                marin.cloudrip.core.Platform.XHS,
            ).forEach { FactChip(platformName(it)) }
        }

        Spacer(Modifier.height(22.dp))
        // GitHub 更新源卡片
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.large)
                .clickable {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/$repo"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                },
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerHigh.copy(alpha = 0.82f)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "GitHub · $repo",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = tr("检查更新 · 反馈问题（仓库可在设置中修改）", "Check for updates · Report issues (repo editable in Settings)"),
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = Icons.Outlined.OpenInNew,
                    contentDescription = null,
                    tint = cs.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun FactChip(text: String) {
    val cs = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(cs.surfaceContainerHighest.copy(alpha = 0.75f))
            .border(1.dp, cs.outlineVariant.copy(alpha = 0.4f), CircleShape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(text = text, style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
    }
}

// ---------------------------------------------------------------------------- 第 2 页：协议

@Composable
private fun TermsPage() {
    val cs = MaterialTheme.colorScheme
    val items = listOf(
        tr("本地工具", "Local tool") to tr("CloudRip 只提供分享链接解析与下载能力，不存储、不上传你的网盘文件；登录 Cookie 仅保存在本机，退出登录或卸载应用即清除。", "CloudRip only resolves and downloads share links. Your cloud drive files are never stored or uploaded; login cookies stay on this device and are cleared when you log out or uninstall the app."),
        tr("版权声明", "Copyright") to tr("所有解析到的文件版权归原权利人所有，请仅用于个人学习、备份等合法用途，切勿用于侵权传播或任何商业用途。", "All resolved files belong to their rightful owners. Use them only for legal purposes such as personal study or backup, and never for infringement or commercial use."),
        tr("使用规范", "Terms of use") to tr("请遵守你所在地区的法律法规以及各网盘、视频平台的服务条款；因滥用导致的账号受限、封禁或其他责任由使用者自行承担。", "Please follow local laws and the terms of each cloud drive and video platform. Any account restrictions, bans, or other consequences from misuse are the user's own responsibility."),
        tr("服务现状", "Service status") to tr("第三方平台接口随时可能调整，本软件按“现状”提供，不保证所有链接都能解析或下载成功。", "Third-party platform APIs may change at any time. This software is provided \"as is\", without guarantee that every link can be resolved or downloaded."),
        tr("开源致谢", "Open-source credits") to tr("功能设计参考了 YunX 等开源项目，界面与代码为独立实现。", "Feature design is inspired by open-source projects such as YunX; the UI and code are an independent implementation."),
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp),
    ) {
        Spacer(Modifier.height(20.dp))
        Text(
            text = tr("用户协议与免责声明", "User Agreement & Disclaimer"),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            color = cs.onSurface,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = tr("使用前请仔细阅读以下条款，点击「下一步」继续即表示你已阅读并同意全部内容。", "Please read the following terms carefully. Tapping Next means you have read and agree to all of them."),
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerHigh.copy(alpha = 0.82f)),
        ) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                items.forEachIndexed { idx, (title, body) ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(cs.primary.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "${idx + 1}",
                                style = MaterialTheme.typography.labelMedium,
                                color = cs.primary,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onSurface,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = body,
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurfaceVariant,
                                lineHeight = 21.sp,
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

// ---------------------------------------------------------------------------- 第 3 页：权限准备

@Composable
private fun PermissionPage(
    storageGranted: Boolean,
    storageDenied: Boolean,
    storageRequired: Boolean,
    onRequestStorage: () -> Unit,
) {
    val context = LocalContext.current
    var notificationsEnabled by remember { mutableStateOf(Permissions.notificationsEnabled(context)) }
    var batteryIgnored by remember { mutableStateOf(Permissions.batteryOptimizationIgnored(context)) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsEnabled = Permissions.notificationsEnabled(context)
                batteryIgnored = Permissions.batteryOptimizationIgnored(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        notificationsEnabled = Permissions.notificationsEnabled(context)
    }

    val cs = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp),
    ) {
        Spacer(Modifier.height(20.dp))
        Text(
            text = tr("权限准备", "Permissions"),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            color = cs.onSurface,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = if (storageRequired) {
                tr("为了下载稳定、完成后能及时提醒你，请开启以下权限；其中通知和后台运行可跳过，存储权限在 Android 9 及以下必须授权。", "For reliable downloads and completion alerts, please enable the permissions below. Notifications and background running are optional; storage is required on Android 9 and below.")
            } else {
                tr("为了下载稳定、完成后能及时提醒你，建议开启以下权限；通知和后台运行可以跳过，稍后也能在设置里调整。", "For reliable downloads and completion alerts, we recommend enabling the permissions below. Notifications and background running are optional and can be changed later in Settings.")
            },
            style = MaterialTheme.typography.bodyMedium,
            color = cs.onSurfaceVariant,
            lineHeight = 21.sp,
        )
        Spacer(Modifier.height(16.dp))

        // 1) 通知权限
        PermissionCard(
            icon = Icons.Outlined.Notifications,
            title = tr("通知权限", "Notifications"),
            desc = tr("下载进度常驻通知栏，下载完成 / 失败时提醒你。", "Show download progress in the notification bar and notify you on completion or failure."),
            granted = notificationsEnabled,
            grantedText = tr("已开启", "Enabled"),
            actionText = if (Permissions.canRequestNotifications(context)) tr("去开启", "Enable") else tr("去设置", "Open settings"),
            onAction = {
                if (Permissions.canRequestNotifications(context)) {
                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    Permissions.openNotificationSettings(context)
                }
            },
        )
        Spacer(Modifier.height(12.dp))

        // 2) 后台运行
        PermissionCard(
            icon = Icons.Outlined.BatteryChargingFull,
            title = tr("后台运行", "Background running"),
            desc = tr("将 CloudRip 加入电池优化白名单，锁屏或切到后台时下载不被系统冻结。", "Add CloudRip to the battery optimization whitelist so downloads keep running when the screen is off or the app is in the background."),
            granted = batteryIgnored,
            grantedText = tr("已加入白名单", "Whitelisted"),
            actionText = tr("去设置", "Open settings"),
            onAction = { Permissions.requestIgnoreBatteryOptimizations(context) },
        )
        Spacer(Modifier.height(12.dp))

        // 3) 存储权限
        PermissionCard(
            icon = Icons.Outlined.Storage,
            title = tr("存储权限", "Storage"),
            desc = if (storageRequired) {
                tr("Android 9 及以下保存下载文件需要此权限，未授权无法开始使用。", "Android 9 and below need this permission to save downloads; you can't start using the app without it.")
            } else {
                tr("当前系统无需额外存储权限，下载文件保存在应用专属目录。", "This system needs no extra storage permission; downloads are saved in the app's own folder.")
            },
            granted = storageGranted,
            grantedText = if (storageRequired) tr("已授权", "Granted") else tr("无需授权", "Not required"),
            actionText = if (storageRequired && !storageGranted) {
                if (storageDenied) tr("去系统设置开启", "Enable in system settings") else tr("去授权", "Grant")
            } else null,
            onAction = onRequestStorage,
        )

        Spacer(Modifier.height(18.dp))
        Text(
            text = if (storageRequired) {
                tr("存储权限未授权前无法点击「开始使用」；其余权限授权完成后会自动显示为已开启。", "You can't tap Get started until storage is granted; other permissions show as enabled automatically once granted.")
            } else {
                tr("以上权限都可以稍后在系统设置中随时更改。", "All permissions can be changed later in system settings.")
            },
            style = MaterialTheme.typography.bodySmall,
            color = cs.onSurfaceVariant,
            lineHeight = 19.sp,
        )
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun PermissionCard(
    icon: ImageVector,
    title: String,
    desc: String,
    granted: Boolean,
    grantedText: String,
    actionText: String?,
    onAction: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .clickable(enabled = !granted && actionText != null) { onAction() },
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerHigh.copy(alpha = 0.82f)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(cs.primary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(imageVector = icon, contentDescription = null, tint = cs.primary, modifier = Modifier.size(21.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(text = title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    if (granted) {
                        Icon(
                            imageVector = Icons.Outlined.CheckCircle,
                            contentDescription = null,
                            tint = cs.primary,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(text = grantedText, style = MaterialTheme.typography.labelMedium, color = cs.primary)
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    lineHeight = 18.sp,
                )
            }
            if (!granted && actionText != null) {
                FilledTonalButton(
                    onClick = onAction,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Text(text = actionText, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------- 底部导航

@Composable
private fun OnboardingBottomBar(
    page: Int,
    pageCount: Int,
    finishEnabled: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onFinish: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val isLast = page == pageCount - 1
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp)
            .padding(top = 6.dp, bottom = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 圆点指示器：当前页拉长并变色，带弹性
        Row(
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(pageCount) { i ->
                val selected = i == page
                val w by animateDpAsState(
                    targetValue = if (selected) 26.dp else 8.dp,
                    animationSpec = bouncySpring(),
                    label = "dotW$i",
                )
                val color by animateColorAsState(
                    targetValue = if (selected) cs.primary else cs.outlineVariant,
                    animationSpec = tween(220),
                    label = "dotC$i",
                )
                Box(
                    modifier = Modifier
                        .size(width = w, height = 8.dp)
                        .clip(CircleShape)
                        .background(color),
                )
            }
        }
        Spacer(Modifier.height(16.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (page > 0) {
                OutlinedButton(
                    onClick = onPrev,
                    modifier = Modifier.height(54.dp).weight(1f),
                    shape = CircleShape,
                    border = androidx.compose.foundation.BorderStroke(1.dp, cs.outline.copy(alpha = 0.6f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.onSurface),
                ) {
                    Text(tr("上一步", "Back"), style = MaterialTheme.typography.titleMedium)
                }
            }
            PillButton(
                text = if (isLast) tr("开始使用", "Get started") else tr("下一步", "Next"),
                onClick = { if (isLast) { if (finishEnabled) onFinish() } else onNext() },
                modifier = Modifier.weight(1.4f),
                enabled = !isLast || finishEnabled,
            )
        }
    }
}