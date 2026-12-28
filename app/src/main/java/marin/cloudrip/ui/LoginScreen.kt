package marin.cloudrip.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import marin.cloudrip.core.BaiduApi
import marin.cloudrip.core.Pan139Api
import marin.cloudrip.core.PanApi
import marin.cloudrip.core.Platform
import marin.cloudrip.core.SessionStore
import marin.cloudrip.core.XunleiApi
import org.json.JSONTokener
import java.net.URLDecoder

/**
 * 网盘账号网页登录（应用内 WebView，电脑版 UA）：
 * 夸克 / UC / 139 / 百度 / 迅雷 都用这一页，登录成功后自动检测并保存，也可点右上角「完成」手动保存，
 * 或用「粘贴」手动贴入 Cookie。凭证只存在本机。
 */
private class LoginCfg(
    val startUrl: String,
    val ua: String,
    val domains: List<String>,
    val hint: String,
    val placeholder: String,
)

private const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

private fun cfgOf(platform: Platform): LoginCfg = when (platform) {
    Platform.QUARK -> LoginCfg(
        PanApi.QUARK_LOGIN_URL, PanApi.QUARK_LOGIN_UA, listOf("https://pan.quark.cn"),
        "在下面的网页里登录夸克网盘账号（已按电脑版网页打开），登录成功后会自动保存并返回。",
        "__pus=…; __puus=…",
    )
    Platform.UC -> LoginCfg(
        PanApi.UC_LOGIN_URL, PanApi.UC_CLIENT_UA, listOf("https://drive.uc.cn"),
        "在下面的网页里登录 UC 网盘账号（已按电脑版网页打开），登录成功后会自动保存并返回。",
        "__pus=…; __puus=…",
    )
    Platform.C139 -> LoginCfg(
        "https://yun.139.com/", DESKTOP_UA, listOf("https://mail.10086.cn", "https://yun.139.com"),
        "在下面的网页里用手机号 + 验证码 / 密码登录 139 云盘（已按电脑版网页打开），登录成功后会自动保存并返回。",
        "authorization=…; …",
    )
    Platform.BAIDU -> LoginCfg(
        "https://pan.baidu.com/", DESKTOP_UA, listOf("https://pan.baidu.com", "https://baidu.com"),
        "在下面的网页里登录百度网盘（可用百度 App 扫码），登录成功后会自动保存并返回。",
        "BDUSS=…; STOKEN=…",
    )
    Platform.XUNLEI -> LoginCfg(
        "https://pan.xunlei.com/", DESKTOP_UA, listOf("https://pan.xunlei.com"),
        "在下面的网页里登录迅雷云盘（可用迅雷 App 扫码 / 手机号登录），登录成功后会自动保存并返回。",
        "access_token=…",
    )
    else -> LoginCfg("https://pan.baidu.com/", DESKTOP_UA, emptyList(), "", "")
}

/** 从 CookieManager 收集 Cookie（按平台规则合并/过滤） */
private fun collectCookie(platform: Platform, cfg: LoginCfg): String {
    val cm = CookieManager.getInstance()
    return when (platform) {
        Platform.C139 -> {
            val out = linkedMapOf<String, String>()
            for (d in cfg.domains) {
                val raw = cm.getCookie(d) ?: continue
                for (kv in raw.split(";")) {
                    val t = kv.trim()
                    val eq = t.indexOf('=')
                    if (eq <= 0) continue
                    val k = t.substring(0, eq)
                    val v = t.substring(eq + 1)
                    if (k in Pan139Api.KEEP_KEYS && k !in out && v.isNotBlank()) out[k] = v
                }
            }
            out.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }
        Platform.BAIDU -> {
            val pan = cm.getCookie("https://pan.baidu.com").orEmpty()
            if (!pan.contains("STOKEN=")) return pan
            val root = cm.getCookie("https://baidu.com").orEmpty()
            sanitizeCookie("$pan; $root")
        }
        else -> cm.getCookie(cfg.domains.first()).orEmpty()
    }
}

private fun sanitizeCookie(raw: String): String {
    val out = linkedMapOf<String, String>()
    for (part in raw.split(';', '\r', '\n')) {
        val t = part.trim()
        val eq = t.indexOf('=')
        if (eq <= 0) continue
        val k = t.substring(0, eq).trim()
        val v = t.substring(eq + 1).trim()
        if (k.isEmpty() || v.isEmpty() || v == "undefined" || v == "null") continue
        if (k.any { it.code < 0x20 || it == ' ' } || v.any { it.code < 0x20 }) continue
        out.putIfAbsent(k, v)
    }
    return out.entries.sortedBy { it.key }.joinToString("; ") { "${it.key}=${it.value}" }
}

private fun isValidFor(platform: Platform, c: String): Boolean = when (platform) {
    Platform.C139 -> Pan139Api.isValidCookie(c)
    Platform.BAIDU -> BaiduApi.isValidCookie(c)
    Platform.XUNLEI -> XunleiApi.isValidTokenString(c)
    Platform.PAN123 -> c.isNotBlank()
    else -> PanApi.isValidCookie(c)
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun LoginScreen(platform: Platform, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cfg = remember(platform) { cfgOf(platform) }
    val isXunlei = platform == Platform.XUNLEI

    var webRef by remember { mutableStateOf<WebView?>(null) }
    var finished by remember { mutableStateOf(false) }
    var showPaste by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }

    fun saveAndClose(cookie: String, fromAuto: Boolean) {
        if (finished) return
        if (!isValidFor(platform, cookie)) {
            Toast.makeText(context, "还没检测到登录状态，请先完成登录", Toast.LENGTH_SHORT).show()
            return
        }
        finished = true
        SessionStore.setCookie(platform, cookie)
        Toast.makeText(
            context,
            if (fromAuto) "已检测到${platform.label}登录，已保存" else "${platform.label}已登录",
            Toast.LENGTH_SHORT,
        ).show()
        onClose()
    }

    /** 百度要额外向服务端确认（扫码中间态 BDUSS/STOKEN 可能还没生效） */
    fun trySave(cookie: String, fromAuto: Boolean) {
        if (finished || checking) return
        if (!isValidFor(platform, cookie)) {
            if (!fromAuto) Toast.makeText(context, "还没检测到登录状态，请先完成登录", Toast.LENGTH_SHORT).show()
            return
        }
        if (platform == Platform.BAIDU) {
            checking = true
            scope.launch {
                val ok = runCatching { BaiduApi.fetchNickname(cookie) }.getOrNull() != null
                checking = false
                if (ok) saveAndClose(cookie, fromAuto)
                else if (!fromAuto) Toast.makeText(context, "百度登录态还没生效，请稍等一下再点「完成」", Toast.LENGTH_SHORT).show()
            }
        } else {
            saveAndClose(cookie, fromAuto)
        }
    }

    /** 迅雷：从 pan.xunlei.com 的 localStorage 读网页登录凭证 */
    fun readXunlei(cb: (String) -> Unit) {
        val w = webRef ?: return cb("")
        w.evaluateJavascript(XunleiApi.READ_CREDENTIAL_JS) { raw ->
            val decoded = runCatching {
                val v = JSONTokener(raw).nextValue() as? String ?: ""
                if (v.isBlank()) "" else URLDecoder.decode(v, "UTF-8")
            }.getOrDefault("")
            if (decoded.isBlank()) {
                cb("")
            } else {
                val obj = runCatching { org.json.JSONObject(decoded) }.getOrNull()
                val at = obj?.optString("access_token").orEmpty()
                val rt = obj?.optString("refresh_token").orEmpty()
                cb(if (at.isBlank()) "" else "access_token=$at; refresh_token=$rt")
            }
        }
    }

    // 自动检测登录：每 1.5 秒看一次
    LaunchedEffect(platform) {
        while (!finished) {
            delay(1500)
            if (isXunlei) {
                readXunlei { c -> if (c.isNotBlank() && !finished) trySave(c, fromAuto = true) }
            } else {
                val c = collectCookie(platform, cfg)
                if (isValidFor(platform, c)) trySave(c, fromAuto = true)
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Text(
                "登录${platform.label}",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { showPaste = true }) { Text("粘贴") }
            TextButton(onClick = {
                runCatching { CookieManager.getInstance().flush() }
                if (isXunlei) readXunlei { c -> trySave(c, fromAuto = false) }
                else trySave(collectCookie(platform, cfg), fromAuto = false)
            }) { Text("完成") }
        }
        Text(
            cfg.hint + " Cookie 只保存在本机。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.databaseEnabled = true
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    settings.setSupportZoom(true)
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    settings.layoutAlgorithm = WebSettings.LayoutAlgorithm.NARROW_COLUMNS
                    settings.userAgentString = cfg.ua
                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                            return url != null && !url.startsWith("http://") && !url.startsWith("https://")
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            view?.evaluateJavascript(
                                "(function(){var m=document.querySelector('meta[name=\"viewport\"]');" +
                                    "var c='width=device-width,initial-scale=1.0,maximum-scale=5.0,user-scalable=yes';" +
                                    "if(m){m.setAttribute('content',c);}else{var n=document.createElement('meta');n.name='viewport';n.content=c;document.head&&document.head.appendChild(n);}" +
                                    "window.dispatchEvent(new Event('resize'));})()",
                                null,
                            )
                        }
                    }
                    webRef = this
                    loadUrl(cfg.startUrl)
                }
            },
        )
    }

    if (showPaste) {
        AlertDialog(
            onDismissRequest = { showPaste = false },
            title = { Text("粘贴${platform.label}登录凭证") },
            text = {
                Column {
                    Text(
                        "如果网页里登录不了，可以在电脑浏览器登录该网盘后，从开发者工具里复制 Cookie 粘贴到这里。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = pasteText,
                        onValueChange = { pasteText = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        placeholder = { Text(cfg.placeholder) },
                        minLines = 3,
                        maxLines = 6,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val c = pasteText.trim().let { if (platform == Platform.BAIDU) sanitizeCookie(it) else it }
                    if (isValidFor(platform, c)) {
                        showPaste = false
                        trySave(c, fromAuto = false)
                    } else {
                        Toast.makeText(context, "内容不完整或格式不对，请检查后重试", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showPaste = false }) { Text("取消") }
            },
        )
    }

    DisposableEffect(Unit) {
        onDispose { runCatching { webRef?.destroy() } }
    }
}