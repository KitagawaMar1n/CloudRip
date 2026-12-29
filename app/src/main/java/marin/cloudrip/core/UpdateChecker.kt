package marin.cloudrip.core

import marin.cloudrip.ui.g

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 基于 GitHub Releases 的检查更新。
 *
 * 请求 `https://api.github.com/repos/<owner>/<repo>/releases/latest`，
 * 用 tag_name 与当前 versionName 做数字段比较；仓库可在设置里修改（默认指向本项目 KitagawaMar1n/CloudRip）。
 */
object UpdateChecker {

    const val DEFAULT_REPO = "KitagawaMar1n/CloudRip"
    private const val PREFS = "cloudrip_settings"

    data class Release(
        val tag: String,
        val name: String,
        val notes: String,
        val pageUrl: String,
        val apkUrl: String?,
        val publishedAt: String,
    )

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 当前安装包的 versionName */
    fun currentVersion(ctx: Context): String = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0.0.0"
    }.getOrDefault("0.0.0")

    /** 更新检查用的 GitHub 仓库（owner/repo） */
    fun repo(ctx: Context): String =
        prefs(ctx).getString("update_repo", DEFAULT_REPO)?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_REPO

    fun setRepo(ctx: Context, value: String) {
        val clean = normalizeRepo(value)
        prefs(ctx).edit().putString("update_repo", clean.ifEmpty { DEFAULT_REPO }).apply()
    }

    fun normalizeRepo(input: String): String {
        var s = input.trim()
        s = s.removePrefix("https://").removePrefix("http://")
        s = s.removePrefix("github.com/").removePrefix("www.github.com/")
        s = s.trim('/').removeSuffix(".git")
        // 允许粘贴 release 页地址：只取前两段 owner/repo
        val seg = s.split('/').filter { it.isNotBlank() }
        return if (seg.size >= 2) "${seg[0]}/${seg[1]}" else s
    }

    fun autoCheck(ctx: Context): Boolean = prefs(ctx).getBoolean("auto_update_check", true)

    fun setAutoCheck(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("auto_update_check", on).apply()
    }

    /** 用户点了「稍后」的版本，下次启动不再重复弹 */
    fun skippedTag(ctx: Context): String = prefs(ctx).getString("skipped_update_tag", "") ?: ""

    fun setSkippedTag(ctx: Context, tag: String) {
        prefs(ctx).edit().putString("skipped_update_tag", tag).apply()
    }

    suspend fun fetchLatest(repo: String = DEFAULT_REPO): Result<Release> = withContext(Dispatchers.IO) {
        runCatching {
            val r = normalizeRepo(repo)
            if (!r.contains('/')) throw IOException(g("仓库格式应为 owner/repo", "Repository should be in owner/repo format"))
            val req = Request.Builder()
                .url("https://api.github.com/repos/$r/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "CloudRip-Android")
                .build()
            client.newCall(req).execute().use { resp ->
                when (resp.code) {
                    404 -> throw IOException(g("仓库 $r 不存在或还没有 Release（404）", "Repository $r does not exist or has no release yet (404)"))
                    403 -> throw IOException(g("GitHub API 限流（403），请稍后再试", "GitHub API rate limited (403), please try again later"))
                }
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val body = resp.body?.string() ?: throw IOException(g("响应为空", "Empty response"))
                val o = JSONObject(body)
                val tag = o.optString("tag_name", "").trim()
                if (tag.isEmpty()) throw IOException(g("Release 缺少版本号", "Release is missing a version tag"))
                var apk: String? = null
                val assets = o.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        val n = a.optString("name", "")
                        if (n.endsWith(".apk", ignoreCase = true)) {
                            apk = a.optString("browser_download_url", "").takeIf { it.isNotEmpty() }
                            if (apk != null) break
                        }
                    }
                }
                Release(
                    tag = tag,
                    name = o.optString("name", tag).takeIf { it.isNotBlank() } ?: tag,
                    notes = o.optString("body", ""),
                    pageUrl = o.optString("html_url", "https://github.com/$r/releases"),
                    apkUrl = apk,
                    publishedAt = o.optString("published_at", ""),
                )
            }
        }
    }

    /** 数字段逐段比较：remote 比 local 新返回 true */
    fun isNewer(remote: String, local: String): Boolean {
        fun parts(s: String): List<Int> =
            Regex("\\d+").findAll(s).map { it.value.toIntOrNull() ?: 0 }.toList()
        val a = parts(remote)
        val b = parts(local)
        if (a.isEmpty()) return false
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}