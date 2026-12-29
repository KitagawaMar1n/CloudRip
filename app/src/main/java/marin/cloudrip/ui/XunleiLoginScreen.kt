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
import marin.cloudrip.core.XunleiSession

/**
 * 迅雷云盘原生登录页（账号密码 / 短信验证码）：
 * - 密码登录：账号 + 密码；首次登录/新设备常被风控（review_panel），此时自动切到短信验证补验；
 * - 短信验证码：手机号 → 发送验证码 → 验证码登录（未设密码/忘记密码也可用）；
 * - 登录成功后 token 写入 SessionStore(XUNLEI)，与网页登录凭证格式一致，云盘页/分享取链通用。
 */
@Composable
fun XunleiLoginScreen(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var smsMode by remember { mutableStateOf(false) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var phone by remember { mutableStateOf("") }
    var smsCode by remember { mutableStateOf("") }
    var creditKey by remember { mutableStateOf("") }
    var smsToken by remember { mutableStateOf("") }
    var smsSent by remember { mutableStateOf(false) }
    var sendingSms by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var hint by remember { mutableStateOf<String?>(null) }

    fun finish(nickname: String) {
        Toast.makeText(context, if (nickname.isNotBlank()) g("迅雷云盘已登录：$nickname", "Signed in to Xunlei Drive: $nickname") else g("迅雷云盘已登录", "Signed in to Xunlei Drive"), Toast.LENGTH_SHORT).show()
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
            Text(tr("登录迅雷云盘", "Sign in to Xunlei Drive"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        }

        Spacer(Modifier.height(8.dp))
        Text(
            tr("登录后可以浏览迅雷个人云盘、上传文件，以及下载分享者需要登录转存的资源。" +
                "登录信息只保存在本机。", "After signing in you can browse your Xunlei cloud drive, upload files, and download shares that require login. " +
                "Login info is stored only on this device."),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = !smsMode,
                onClick = { if (!busy) { smsMode = false; error = null; hint = null } },
                label = { Text(tr("账号密码", "Password")) },
            )
            FilterChip(
                selected = smsMode,
                onClick = { if (!busy) { smsMode = true; error = null; hint = null } },
                label = { Text(tr("短信验证码", "SMS code")) },
            )
        }

        Spacer(Modifier.height(12.dp))
        if (!smsMode) {
            OutlinedTextField(
                value = username,
                onValueChange = { username = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(tr("迅雷账号 / 手机号", "Xunlei account / phone")) },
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
                    hint = null
                    scope.launch {
                        runCatching {
                            val step = XunleiSession.loginWithPassword(username, password)
                            if (step.sessionId.isNotBlank()) {
                                XunleiSession.finishLogin(step, username)
                            } else {
                                step
                            }
                        }.onSuccess { result ->
                            busy = false
                            if (result is String) {
                                finish(result)
                            } else if (result is marin.cloudrip.core.XunleiLoginStep && result.needSms) {
                                smsMode = true
                                if (phone.isBlank()) phone = username
                                hint = g("迅雷安全校验需要短信验证：请获取验证码并完成登录", "Xunlei security check needs SMS verification: get the code and complete sign-in")
                            } else {
                                error = (result as? marin.cloudrip.core.XunleiLoginStep)?.message?.ifBlank { null } ?: g("登录失败", "Sign-in failed")
                            }
                        }.onFailure {
                            busy = false
                            error = it.message ?: g("登录失败", "Sign-in failed")
                        }
                    }
                },
                enabled = !busy && username.isNotBlank() && password.isNotEmpty(),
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
                        hint = null
                        scope.launch {
                            runCatching { XunleiSession.sendSms(phone) }
                                .onSuccess { step ->
                                    sendingSms = false
                                    if (step.smsCreditKey.isNotBlank() && step.smsToken.isNotBlank()) {
                                        creditKey = step.smsCreditKey
                                        smsToken = step.smsToken
                                        smsSent = true
                                        Toast.makeText(context, g("验证码已发送", "Verification code sent"), Toast.LENGTH_SHORT).show()
                                    } else {
                                        error = step.message.ifBlank { g("发送验证码失败", "Failed to send code") }
                                    }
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
                        runCatching {
                            XunleiSession.loginWithSms(phone, smsCode, creditKey, smsToken)
                        }.onSuccess { nick ->
                            busy = false
                            finish(nick)
                        }.onFailure {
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
                    Text(tr("验证并登录", "Verify & sign in"))
                }
            }
        }

        hint?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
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