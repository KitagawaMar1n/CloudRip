package marin.cloudrip.core

import marin.cloudrip.ui.g

import android.content.Context

/**
 * 迅雷账号会话（原生账号密码 / 短信验证码登录）：
 * 登录成功后 access/refresh token 以 `access_token=...; refresh_token=...;` 写入 SessionStore(XUNLEI)，
 * 与网页登录的凭证格式完全兼容（XunleiApi.tokenOf 按该格式解析）；昵称另存 prefs 供提示使用。
 */
object XunleiSession {

    private const val PREFS = "xunlei_login"
    private var ctx: Context? = null

    fun init(context: Context) {
        if (ctx == null) ctx = context.applicationContext
    }

    fun nickname(): String =
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getString("nickname", "") ?: ""

    private fun save(accessToken: String, refreshToken: String, nickname: String) {
        SessionStore.setCookie(Platform.XUNLEI, "access_token=$accessToken; refresh_token=$refreshToken;")
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putString("nickname", nickname)?.apply()
    }

    /** 账号密码登录：返回步骤（sessionId 非空=直接成功；needSms=true=需再补短信验证） */
    suspend fun loginWithPassword(username: String, password: String): XunleiLoginStep =
        XunleiApi.loginWithPassword(username.trim(), password)

    /** 发送短信验证码：返回 creditkey / token（后续 smsLogin 需要） */
    suspend fun sendSms(mobile: String): XunleiLoginStep = XunleiApi.sendLoginSms(mobile.trim())

    /** 用登录步骤里的 sessionId 换 token → 校验 → 写入会话，返回昵称 */
    suspend fun finishLogin(step: XunleiLoginStep, account: String): String {
        val sid = step.sessionId
        if (sid.isBlank()) throw PanException(step.message.ifBlank { g("登录未完成：没有拿到会话", "Login incomplete: no session returned") })
        val tokens = XunleiApi.exchangeLoginToken(sid, account, step.userID)
            ?: throw PanException(g("换取登录令牌失败，请稍后重试", "Failed to exchange login token, please try again later"))
        if (!XunleiApi.verifyLoginToken(tokens.first)) {
            throw PanException(g("登录令牌校验失败，请稍后重试", "Login token verification failed, please try again later"))
        }
        val nick = step.nickname.ifBlank { account }
        save(tokens.first, tokens.second, nick)
        return nick
    }

    /** 短信验证码登录（直接短信入口或密码登录触发风控后的补验） */
    suspend fun loginWithSms(mobile: String, code: String, creditKey: String, smsToken: String): String {
        val step = XunleiApi.smsLogin(mobile.trim(), code.trim(), creditKey, smsToken)
        return finishLogin(step, mobile.trim())
    }
}