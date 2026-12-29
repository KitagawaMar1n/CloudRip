package marin.cloudrip.core

import marin.cloudrip.ui.g

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * 光鸭账号会话：账号是 access/refresh token + 设备标识（不是网页 Cookie）。
 * 这些字段打包成 JSON 存进 SessionStore 的 GUANGYA 槽位（Keystore 加密落盘），
 * 这样「账号」页登录态、退出、备份导出/恢复都能沿用现有会话体系。
 */
object GuangYaSession {

    private val mutex = Mutex()

    data class Creds(
        val accessToken: String,
        val refreshToken: String,
        val deviceId: String,
        val deviceSign: String,
        val expiresAt: Long,
        val account: String,
        val nickname: String,
    ) {
        fun toDevice() = GuangYaDevice(deviceId, deviceSign)
        fun toJson(): String = JSONObject()
            .put("accessToken", accessToken)
            .put("refreshToken", refreshToken)
            .put("deviceId", deviceId)
            .put("deviceSign", deviceSign)
            .put("expiresAt", expiresAt)
            .put("account", account)
            .put("nickname", nickname)
            .toString()
    }

    private fun parse(raw: String?): Creds? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val o = JSONObject(raw)
            val access = o.optString("accessToken")
            if (access.isBlank()) return null
            Creds(
                accessToken = access,
                refreshToken = o.optString("refreshToken"),
                deviceId = o.optString("deviceId"),
                deviceSign = o.optString("deviceSign"),
                expiresAt = o.optLong("expiresAt", 0L),
                account = o.optString("account"),
                nickname = o.optString("nickname"),
            )
        }.getOrNull()
    }

    fun current(): Creds? = parse(SessionStore.cookie(Platform.GUANGYA))

    fun clear() = SessionStore.clear(Platform.GUANGYA)

    private fun save(c: Creds) = SessionStore.setCookie(Platform.GUANGYA, c.toJson())

    private fun deviceOf(existing: Creds?): GuangYaDevice {
        val id = existing?.deviceId.orEmpty().ifBlank { GuangYaApi.newDeviceId() }
        val sign = existing?.deviceSign.orEmpty().ifBlank { GuangYaApi.newDeviceSign(id) }
        return GuangYaDevice(deviceId = id, deviceSign = sign)
    }

    private fun expiryOf(tokens: GuangYaTokens): Long =
        if (tokens.expiresIn > 0) System.currentTimeMillis() + tokens.expiresIn * 1000L else 0L

    /** 账号密码登录并保存会话（设备标识沿用已有会话，没有就新生成） */
    suspend fun loginWithPassword(account: String, password: String): Creds {
        val existing = current()
        val device = deviceOf(existing)
        val tokens = GuangYaApi.signIn(account, password, device)
        val info = runCatching { GuangYaApi.fetchAccountInfo(tokens.accessToken, device) }.getOrNull()
        val creds = Creds(
            accessToken = tokens.accessToken,
            refreshToken = tokens.refreshToken.ifBlank { existing?.refreshToken.orEmpty() },
            deviceId = device.deviceId,
            deviceSign = device.deviceSign,
            expiresAt = expiryOf(tokens),
            account = account.trim(),
            nickname = info?.nickname.orEmpty().ifBlank { account.trim() },
        )
        save(creds)
        return creds
    }

    /** 发送短信验证码：记录发码设备，验码/登录必须沿用同一台设备 */
    private var pendingSmsDevice: GuangYaDevice? = null

    suspend fun sendSms(phone: String): GuangYaSmsChallenge {
        val device = deviceOf(current())
        pendingSmsDevice = device
        val challenge = GuangYaApi.sendSmsCode(GuangYaApi.normalizeAccount(phone), device)
        smsChallenge = challenge
        return challenge
    }

    private var smsChallenge: GuangYaSmsChallenge? = null

    /** 校验验证码并登录（老用户 signin，新用户自动注册 signup） */
    suspend fun loginWithSms(phone: String, code: String): Creds {
        val existing = current()
        val device = pendingSmsDevice ?: deviceOf(existing)
        val challenge = smsChallenge ?: throw IllegalStateException(g("请先获取短信验证码", "Please request an SMS verification code first"))
        val normalized = GuangYaApi.normalizeAccount(phone)
        val verificationToken = GuangYaApi.verifySmsCode(challenge.verificationId, code.trim(), device)
        val tokens = if (challenge.isUser) {
            GuangYaApi.smsSignIn(normalized, code.trim(), verificationToken, device)
        } else {
            val local = normalized.filter { it.isDigit() }.removePrefix("86")
            val name = if (local.length >= 11) local.take(3) + "****" + local.takeLast(4) else g("CloudRip用户", "CloudRip User")
            GuangYaApi.smsSignUp(normalized, name, code.trim(), verificationToken, device)
        }
        val info = runCatching { GuangYaApi.fetchAccountInfo(tokens.accessToken, device) }.getOrNull()
        val creds = Creds(
            accessToken = tokens.accessToken,
            refreshToken = tokens.refreshToken.ifBlank { existing?.refreshToken.orEmpty() },
            deviceId = device.deviceId,
            deviceSign = device.deviceSign,
            expiresAt = expiryOf(tokens),
            account = normalized,
            nickname = info?.nickname.orEmpty().ifBlank { normalized },
        )
        save(creds)
        pendingSmsDevice = null
        smsChallenge = null
        return creds
    }

    /** 取可用 access token：临近或已过期时用 refresh token 续期并写回会话；未登录返回 null */
    suspend fun accessToken(): String? = mutex.withLock {
        val c = current() ?: return@withLock null
        val now = System.currentTimeMillis()
        if (c.accessToken.isNotBlank() && c.expiresAt > now + 60_000L) return@withLock c.accessToken
        if (c.refreshToken.isBlank()) return@withLock c.accessToken.takeIf { it.isNotBlank() }
        val refreshed = runCatching { GuangYaApi.refreshToken(c.refreshToken, c.toDevice()) }.getOrNull()
            ?: return@withLock c.accessToken.takeIf { it.isNotBlank() }
        save(
            c.copy(
                accessToken = refreshed.accessToken,
                refreshToken = refreshed.refreshToken.ifBlank { c.refreshToken },
                expiresAt = expiryOf(refreshed),
            )
        )
        refreshed.accessToken
    }
}