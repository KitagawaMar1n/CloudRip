package marin.cloudrip.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * 公告：从更新仓库的 `main` 分支读取 `ANNOUNCEMENT.md`。
 * 四个源（raw.githubusercontent.com / jsDelivr / Fastly jsDelivr / GitHub Contents API）**并行竞速**，
 * 谁先成功用谁，其余请求立即取消（总耗时上限约 5 秒，不再逐个超时等待）；
 * 成功内容缓存到本地，断网时回退缓存；同一份内容只弹一次（按内容 SHA-1 记录）。
 */
object Announcement {
    private const val PREFS = "cloudrip_announce"
    private const val KEY_SEEN = "seen_hash"
    private const val KEY_CACHE = "cached_text"
    private const val FILE = "ANNOUNCEMENT.md"

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun hash(text: String): String = runCatching {
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }.getOrDefault(text.length.toString())

    /** 异步拉取单个源；被取消（已有其它源抢先成功）时立刻取消 OkHttp 请求 */
    private suspend fun fetchOne(url: String, accept: String? = null): String? = suspendCancellableCoroutine { cont ->
        val b = Request.Builder().url(url).header("User-Agent", "CloudRip")
        if (accept != null) b.header("Accept", accept)
        val call = client.newCall(b.build())
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resume(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val body = runCatching {
                    response.use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val text = resp.body?.string()?.trim().orEmpty()
                        if (text.isEmpty() || text.startsWith("404")) null else text
                    }
                }.getOrNull()
                if (cont.isActive) cont.resume(body)
            }
        })
    }

    /** 并行拉取公告正文（首个成功即返回）；没有公告 / 全部失败返回 null */
    suspend fun fetch(repo: String): String? {
        val urls = listOf(
            "https://raw.githubusercontent.com/$repo/main/$FILE" to null,
            "https://cdn.jsdelivr.net/gh/$repo@main/$FILE" to null,
            "https://fastly.jsdelivr.net/gh/$repo@main/$FILE" to null,
            "https://api.github.com/repos/$repo/contents/$FILE?ref=main" to "application/vnd.github.raw",
        )
        return channelFlow {
            for ((url, accept) in urls) {
                launch(Dispatchers.IO) {
                    val body = fetchOne(url, accept)
                    if (!body.isNullOrBlank()) send(body)
                }
            }
        }.firstOrNull()
    }

    /** 上次成功拉取的公告缓存（无缓存返回 null） */
    fun cached(ctx: Context): String? =
        prefs(ctx).getString(KEY_CACHE, null)?.trim()?.takeIf { it.isNotEmpty() }

    /** 自动拉取入口：先走网络（总超时兜底），失败回退缓存；成功后更新缓存 */
    suspend fun fetchOrCached(ctx: Context, repo: String): String? {
        val fresh = withTimeoutOrNull(5500) { fetch(repo) }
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
