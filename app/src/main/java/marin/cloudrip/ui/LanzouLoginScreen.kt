package marin.cloudrip.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import marin.cloudrip.core.LanzouApi
import marin.cloudrip.core.Platform
import marin.cloudrip.core.SessionStore
import org.json.JSONObject

/**
 * 蓝奏云（普通版）登录页：账号 + 密码，官网 accounts.woozooo.com 原生登录。
 * 登录成功后把 Cookie（ylogin/phpdisk_info 等）与 mydisk 页解析出的 uid/vei 以 JSON 存入 SessionStore(LANZOU)。
 */
@Composable
fun LanzouLoginScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var account by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun submit() {
        if (busy) return
        if (account.isBlank() || password.isEmpty()) {
            error = g("请输入蓝奏云账号和密码", "Enter your Lanzou Cloud account and password")
            return
        }
        busy = true
        error = null
        scope.launch {
            val result = runCatching {
                val cookie = LanzouApi.login(account.trim(), password)
                val params = LanzouApi.fetchLoginParams(cookie)
                val json = JSONObject()
                    .put("cookie", cookie)
                    .put("uid", params.uid)
                    .put("vei", params.vei)
                SessionStore.setCookie(Platform.LANZOU, json.toString())
                params.uid
            }
            busy = false
            result.onSuccess { uid ->
                Toast.makeText(context, g("蓝奏云登录成功（UID $uid）", "Signed in to Lanzou Cloud (UID $uid)"), Toast.LENGTH_SHORT).show()
                onClose()
            }.onFailure {
                error = it.message ?: g("登录失败", "Sign-in failed")
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = tr("返回", "Back"))
            }
            Text(tr("登录蓝奏云", "Sign in to Lanzou Cloud"), style = MaterialTheme.typography.titleLarge)
        }
        Text(
            tr("使用蓝奏云普通版（pc.woozooo.com）的账号和密码登录。登录后可以在「云盘」页浏览自己的蓝奏云文件；若账号开启了两步验证，需要在网页端先关闭或改用网页登录。", "Sign in with your Lanzou Cloud (pc.woozooo.com) account and password. After signing in you can browse your Lanzou files on the Drive tab; if two-step verification is enabled, turn it off on the website or use web login instead."),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = account,
            onValueChange = { account = it; error = null },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(tr("账号 / 手机号 / 邮箱", "Account / Phone / Email")) },
            singleLine = true,
            enabled = !busy,
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it; error = null },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(tr("密码", "Password")) },
            singleLine = true,
            enabled = !busy,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(2.dp))
        Button(
            onClick = { submit() },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.height(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.height(8.dp))
                Text(tr("登录中…", "Signing in…"))
            } else {
                Text(tr("登录", "Sign in"))
            }
        }
    }
}
