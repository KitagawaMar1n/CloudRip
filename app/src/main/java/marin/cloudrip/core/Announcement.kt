package marin.cloudrip.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 公告：从更新仓库的 `main` 分支读取 `ANNOUNCEMENT.md`。
 * 主源 raw.githubusercontent.com，失败时依次回退 jsDelivr / Fastly jsDelivr / GitHub Contents API，
 * 并缓存最后一次成功拉取的内容（断网时仍可展示）。同一份内容只弹一次（按内容 SHA-1 记录）。
 */
object Announcement {
    private const val PREFS = "cloudrip_announce"
    private const val KEY_SEEN = "seen_hash"
    private const val KEY_CACHE = "cached_text"
    private const val FILE = "ANNOUNCEMENT.md"

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun hash(text: String): String = runCatching {
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }.getOrDefault(text.length.toString())

    private fun fetchOne(url: String, accept: String? = null): String? = runCatching {
        val b = Request.Builder().url(url).header("User-Agent", "CloudRip")
        if (accept != null) b.header("Accept", accept)
        client.newCall(b.build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string()?.trim().orEmpty()
            if (body.isEmpty() || body.startsWith("404")) null else body
        }
    }.getOrNull()

    /** 拉取公告正文（带多源回退 + 本地缓存）；没有公告 / 网络失败返回 null */
    suspend fun fetch(repo: String): String? = withContext(Dispatchers.IO) {
        val urls = listOf(
            "https://raw.githubusercontent.com/$repo/main/$FILE" to null,
            "https://cdn.jsdelivr.net/gh/$repo@main/$FILE" to null,
            "https://fastly.jsdelivr.net/gh/$repo@main/$FILE" to null,
            "https://api.github.com/repos/$repo/contents/$FILE?ref=main" to "application/vnd.github.raw",
        )
        for ((url, accept) in urls) {
            val body = fetchOne(url, accept)
            if (!body.isNullOrBlank()) return@withContext body
        }
        null
    }

    /** 上次成功拉取的公告缓存（无缓存返回 null） */
    fun cached(ctx: Context): String? =
        prefs(ctx).getString(KEY_CACHE, null)?.trim()?.takeIf { it.isNotEmpty() }

    /** 自动拉取入口：先走网络，失败回退缓存；成功后更新缓存 */
    suspend fun fetchOrCached(ctx: Context, repo: String): String? {
        val fresh = fetch(repo)
        if (!fresh.isNullOrBlank()) {
            prefs(ctx).edit().putString(KEY_CACHE, fresh).apply()
            return fresh
        }
        return cached(ctx)
    }

    fun isNew(ctx: Context, text: String): Boolean = prefs(ctx).getString(KEY_SEEN, "") != hash(text)

    fun markSeen(ctx: Context, text: String) {
        prefs(ctx).edit().putString(KEY_SEEN, hash(text)).apply()
    }
}
