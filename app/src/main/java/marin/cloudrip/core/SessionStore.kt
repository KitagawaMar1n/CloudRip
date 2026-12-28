package marin.cloudrip.core

import android.content.Context

/** 网盘账号 Cookie 的本地存储（夸克 / UC 共用一套字段） */
object SessionStore {

    private const val PREFS = "cloudrip_sessions"
    private var ctx: Context? = null

    fun init(context: Context) {
        if (ctx == null) ctx = context.applicationContext
    }

    fun cookie(platform: Platform): String? {
        val c = ctx ?: return null
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("cookie_${platform.name}", null)
            ?.takeIf { it.isNotBlank() }
    }

    fun setCookie(platform: Platform, cookie: String) {
        val c = ctx ?: return
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("cookie_${platform.name}", cookie)
            .apply()
    }

    fun clear(platform: Platform) {
        val c = ctx ?: return
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("cookie_${platform.name}")
            .apply()
    }

    fun isLoggedIn(platform: Platform): Boolean = cookie(platform) != null
}