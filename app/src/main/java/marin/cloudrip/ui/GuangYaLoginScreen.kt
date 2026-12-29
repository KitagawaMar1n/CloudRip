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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import marin.cloudrip.core.GuangYaSession

/**
 * 光鸭云盘登录页（应用内表单，不是网页登录）：
 * - 密码登录：手机号/邮箱/账号 + 密码（带 SDK 人机验证初始化）；
 * - 短信登录：手机号 → 发送验证码 → 验证码登录（老用户登录，新用户自动注册）。
 * 登录成功后把 access/refresh token + 设备标识加密存入 SessionStore(GUANGYA)。
 */
@Composable
fun GuangYaLoginScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var smsMode by remember { mutableStateOf(false) }
    var account by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }
    var smsCode by remember { mutableStateOf("") }
    var smsSent by remember { mutableStateOf(false) }
    var sendingSms by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun finish(nickname: String) {
        Toast.makeText(context, if (nickname.isNotBlank()) g("光鸭云盘已登录：$nickname", "Signed in to GuangYa Drive: $nickname") else g("光鸭云盘已登录", "Signed in to GuangYa Drive"), Toast.LENGTH_SHORT).show()
        onClose()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { if (!busy) onClose() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = tr("返回", "Back"))
            }
            Text(tr("登录光鸭云盘", "Sign in to GuangYa Drive"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        }

        Spacer(Modifier.height(8.dp))
        Text(
            tr("登录后可以下载分享者未开启免登录下载的受限分享（自动转存到临时目录取链，下载完成自动清理），" +
                "登录信息只保存在本机。", "After signing in you can download restricted shares that require login (temporarily saved to a temp folder to get the link, cleaned up after download). " +
                "Login info is stored only on this device."),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !smsMode, onClick = { if (!busy) smsMode = false }, label = { Text(tr("密码登录", "Password")) })
            FilterChip(selected = smsMode, onClick = { if (!busy) smsMode = true }, label = { Text(tr("短信验证码", "SMS code")) })
        }

        Spacer(Modifier.height(12.dp))
        if (!smsMode) {
            OutlinedTextField(
                value = account,
                onValueChange = { account = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(tr("手机号 / 邮箱 / 账号", "Phone / Email / Account")) },
                singleLine = true,
                enabled = !busy,
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(tr("密码", "Password")) },
                singleLine = true,
                enabled = !busy,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        runCatching { GuangYaSession.loginWithPassword(account, password) }
                            .onSuccess { creds ->
                                busy = false
                                finish(creds.nickname)
                            }
                            .onFailure {
                                busy = false
                                error = it.message ?: g("登录失败", "Sign-in failed")
                            }
                    }
                },
                enabled = !busy && account.isNotBlank() && password.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().height(48.dp),
            ) {
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.height(18.dp), strokeWidth = 2.dp)
                } else {
                    Text(tr("登录", "Sign in"))
                }
            }
        } else {
            OutlinedTextField(
                value = phone,
                onValueChange = { phone = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(tr("手机号", "Phone number")) },
                singleLine = true,
                enabled = !busy && !sendingSms,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = smsCode,
                    onValueChange = { smsCode = it },
                    modifier = Modifier.weight(1f),
                    label = { Text(tr("验证码", "Verification code")) },
                    singleLine = true,
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Spacer(Modifier.height(1.dp))
                OutlinedButton(
                    onClick = {
                        sendingSms = true
                        error = null
                        scope.launch {
                            runCatching { GuangYaSession.sendSms(phone) }
                                .onSuccess {
                                    sendingSms = false
                                    smsSent = true
                                    Toast.makeText(context, g("验证码已发送", "Verification code sent"), Toast.LENGTH_SHORT).show()
                                }
                                .onFailure {
                                    sendingSms = false
                                    error = it.message ?: g("发送验证码失败", "Failed to send code")
                                }
                        }
                    },
                    enabled = !sendingSms && !busy && phone.isNotBlank(),
                    modifier = Modifier.padding(start = 8.dp),
                ) { Text(if (sendingSms) tr("发送中…", "Sending…") else if (smsSent) tr("重新发送", "Resend") else tr("发送验证码", "Send code")) }
            }
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        runCatching { GuangYaSession.loginWithSms(phone, smsCode) }
                            .onSuccess { creds ->
                                busy = false
                                finish(creds.nickname)
                            }
                            .onFailure {
                                busy = false
                                error = it.message ?: g("登录失败", "Sign-in failed")
                            }
                    }
                },
                enabled = !busy && smsSent && smsCode.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(48.dp),
            ) {
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.height(18.dp), strokeWidth = 2.dp)
                } else {
                    Text(tr("登录 / 自动注册", "Sign in / Auto register"))
                }
            }
        }

        error?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        Spacer(Modifier.height(12.dp))
        TextButton(
            onClick = { onClose() },
            enabled = !busy,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        ) { Text(tr("暂不登录", "Not now")) }
        Spacer(Modifier.height(24.dp))
    }
}