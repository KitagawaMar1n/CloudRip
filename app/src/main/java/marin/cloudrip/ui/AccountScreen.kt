package marin.cloudrip.ui

import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import marin.cloudrip.core.Pan123Api
import marin.cloudrip.core.Platform
import marin.cloudrip.core.SessionStore

/**
 * 账号页（底部第 2 个 Tab）：网盘账号登录入口。
 * - 夸克 / UC：应用内网页登录；
 * - 123 云盘：账号密码登录（拿 authorToken，用于取直链）；
 * - 139 云盘：粘贴网页版登录 Cookie（用于取直链）。
 * 迅雷 / 百度：分享浏览已支持，取直链需要登录后转存，当前版本暂不支持。
 */
@Composable
fun AccountScreen(loginVersion: Int, onLogin: (Platform) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var bump by remember { mutableIntStateOf(0) }
    var login123 by remember { mutableStateOf(false) }
    var acc123 by remember { mutableStateOf("") }
    var pwd123 by remember { mutableStateOf("") }
    var busy123 by remember { mutableStateOf(false) }
    var err123 by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PageTitle("账号", "登录网盘账号后即可取下载直链")
        Spacer(Modifier.size(2.dp))

        AccountCard(Platform.QUARK, loginVersion + bump, onLogin = { onLogin(Platform.QUARK) })
        AccountCard(Platform.UC, loginVersion + bump, onLogin = { onLogin(Platform.UC) })
        AccountCard(Platform.PAN123, loginVersion + bump, onLogin = {
            err123 = null
            login123 = true
        })
        AccountCard(Platform.C139, loginVersion + bump, onLogin = { onLogin(Platform.C139) })
        AccountCard(Platform.BAIDU, loginVersion + bump, onLogin = { onLogin(Platform.BAIDU) })
        AccountCard(Platform.XUNLEI, loginVersion + bump, onLogin = { onLogin(Platform.XUNLEI) })

        Spacer(Modifier.size(2.dp))

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(
                    Icons.Outlined.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp, end = 12.dp),
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("关于账号登录", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "所有网盘的分享文件列表不登录也能浏览，但取下载直链需要账号登录。" +
                            "夸克 / UC / 139 / 百度 / 迅雷 都在应用内网页登录，123 用账号密码登录；" +
                            "迅雷和百度的直链通过「转存到临时目录再取链、取完自动清理」实现。" +
                            "账号信息只保存在本机，退出即清除。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    if (login123) {
        AlertDialog(
            onDismissRequest = { if (!busy123) login123 = false },
            title = { Text("登录 123 云盘") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "使用 123 云盘账号密码登录（手机号或邮箱 + 密码），登录成功后用于取分享文件的下载直链。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = acc123,
                        onValueChange = { acc123 = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("手机号 / 邮箱") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = pwd123,
                        onValueChange = { pwd123 = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("密码") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    err123?.let { msg ->
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy123 && acc123.isNotBlank() && pwd123.isNotEmpty(),
                    onClick = {
                        busy123 = true
                        err123 = null
                        scope.launch {
                            runCatching { Pan123Api.login(acc123, pwd123) }
                                .onSuccess { token ->
                                    SessionStore.setCookie(Platform.PAN123, token)
                                    busy123 = false
                                    login123 = false
                                    pwd123 = ""
                                    bump++
                                    Toast.makeText(context, "123 云盘已登录", Toast.LENGTH_SHORT).show()
                                }
                                .onFailure {
                                    busy123 = false
                                    err123 = it.message ?: "登录失败"
                                }
                        }
                    },
                ) { Text(if (busy123) "登录中…" else "登录") }
            },
            dismissButton = {
                TextButton(enabled = !busy123, onClick = { login123 = false }) { Text("取消") }
            },
        )
    }

}

private fun badgeText(platform: Platform): String = when (platform) {
    Platform.QUARK -> "夸"
    Platform.UC -> "UC"
    Platform.PAN123 -> "123"
    Platform.C139 -> "139"
    Platform.BAIDU -> "百"
    Platform.XUNLEI -> "迅"
    else -> platform.label.take(2)
}

@Composable
private fun AccountCard(platform: Platform, loginVersion: Int, onLogin: () -> Unit) {
    var tick by remember { mutableIntStateOf(0) }
    val loggedIn = remember(platform, tick, loginVersion) { SessionStore.isLoggedIn(platform) }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = pressSpring(),
        label = "accountCardScale",
    )

    val badgeColor by animateColorAsState(
        targetValue = if (loggedIn) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHigh,
        animationSpec = tween(260),
        label = "accountBadge",
    )
    val badgeContent by animateColorAsState(
        targetValue = if (loggedIn) MaterialTheme.colorScheme.onPrimaryContainer
        else MaterialTheme.colorScheme.onSurfaceVariant,
        animationSpec = tween(260),
        label = "accountBadgeContent",
    )

    Surface(
        onClick = onLogin,
        interactionSource = interaction,
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(badgeColor),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    badgeText(platform),
                    color = badgeContent,
                    fontWeight = FontWeight.Bold,
                    fontSize = when (platform) {
                        Platform.QUARK -> 20.sp
                        Platform.UC -> 15.sp
                        Platform.PAN123 -> 13.sp
                        Platform.BAIDU -> 18.sp
                        Platform.XUNLEI -> 18.sp
                        else -> 14.sp
                    },
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(platform.label, style = MaterialTheme.typography.titleMedium)
                AnimatedContent(
                    targetState = loggedIn,
                    transitionSpec = {
                        (fadeIn(tween(180)) + scaleIn(bouncySpring(), initialScale = 0.85f))
                            .togetherWith(fadeOut(tween(120)))
                    },
                    label = "accountStatus",
                ) { on ->
                    Text(
                        when {
                            on -> "已登录 · 点击可重新登录"
                            on -> "已登录 · 点击可重新登录/退出"
                            else -> "未登录 · 点击登录"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (loggedIn) {
                TextButton(onClick = {
                    SessionStore.clear(platform)
                    tick++
                }) {
                    Text("退出")
                }
            } else {
                Icon(
                    Icons.Outlined.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}