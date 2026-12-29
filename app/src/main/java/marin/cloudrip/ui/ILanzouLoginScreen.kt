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
import marin.cloudrip.core.PanILanzouApi
import marin.cloudrip.core.Platform
import marin.cloudrip.core.SessionStore
import org.json.JSONObject

/**
 * 蓝奏云优享版登录页（应用内账号密码表单）。
 * 登录成功后把 appToken + uuid + userId + 昵称以 JSON 存入 SessionStore(ILANZOU)。
 */
@Composable
fun ILanzouLoginScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var account by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun submit() {
        if (busy) return
        if (account.isBlank() || password.isEmpty()) {
            error = g("请输入蓝奏优享账号和密码", "Enter your Lanzou Pro account and password")
            return
        }
        busy = true
        error = null
        scope.launch {
            val result = runCatching {
                val token = PanILanzouApi.login(account.trim(), password)
                val uuid = PanILanzouApi.currentUuid()
                val info = PanILanzouApi.accountInfo(token, uuid)
                val json = JSONObject()
                    .put("appToken", token)
                    .put("uuid", uuid)
                    .put("userId", info?.userId.orEmpty())
                    .put("nickname", info?.nick ?: account.trim())
                SessionStore.setCookie(Platform.ILANZOU, json.toString())
                info?.nick ?: account.trim()
            }
            busy = false
            result.onSuccess { nick ->
                Toast.makeText(context, g("蓝奏优享登录成功：$nick", "Signed in to Lanzou Pro: $nick"), Toast.LENGTH_SHORT).show()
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
            Text(tr("登录蓝奏云优享版", "Sign in to Lanzou Pro"), style = MaterialTheme.typography.titleLarge)
        }
        Text(
            tr("使用蓝奏云优享版的账号和密码登录（不是蓝奏云普通版）。登录后可以在「云盘」页浏览自己的优享网盘。", "Sign in with your Lanzou Pro account and password (not the regular Lanzou Cloud). After signing in you can browse your Lanzou Pro drive on the Drive tab."),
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
