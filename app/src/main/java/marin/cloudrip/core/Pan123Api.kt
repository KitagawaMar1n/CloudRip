package marin.cloudrip.core

import marin.cloudrip.ui.g

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Calendar
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

/**
 * 123 云盘分享解析。
 * - 列目录：匿名即可（GET /b/api/share/get，游标翻页）。
 * - 取直链：POST /b/api/share/download/info，需要账号登录后拿到的 authorToken（Bearer），
 *   未登录会返回 code 5112「您需要注册登录或付费后下载」。
 * - 登录：POST user.123pan.cn/api/user/sign_in（账号密码）。
 */
object Pan123Api {

    private const val UA = "Dart/3.12 (dart:io)"
    private const val SIGN_TABLE = "adefghlmyijnopkqrstubcvwsz"
    private const val SIGN_IN_URL = "https://user.123pan.cn/api/user/sign_in"
    private const val LIST_URL = "https://yun.123pan.cn/b/api/share/get"
    private const val DL_URL = "https://www.123865.com/b/api/share/download/info"
    private const val DOWNLOAD_REFERER = "https://yun.123pan.cn/"
    private const val SIGN_IN_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val JSON = "application/json;charset=UTF-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    data class Page(
        val files: List<PanFile>,
        /** 下一页游标；null = 已是最后一页 */
        val next: String?,
    )

    private fun crc32Hex(s: String): String {
        val crc = CRC32()
        crc.update(s.toByteArray(Charsets.UTF_8))
        return java.lang.Long.toHexString(crc.value and 0xFFFFFFFFL)
    }

    /** 签名头：auth-key = f(UTC 时间替换表)，auth-value = ts-rand-crc32(ts|rand|path|web|3|auth-key) */
    private fun sign(path: String): Pair<String, String> {
        val ts = System.currentTimeMillis() / 1000
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = (ts + 57600L) * 1000L
        }
        val minute = String.format(
            "%04d%02d%02d%02d%02d",
            cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH),
            cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE),
        )
        val substituted = minute.map { SIGN_TABLE[it - '0'] }.joinToString("")
        val authKey = crc32Hex(substituted)
        val random = ThreadLocalRandom.current().nextInt(0, 10_000_000)
        val data = "$ts|$random|$path|web|3|$authKey"
        return authKey to "$ts-$random-${crc32Hex(data)}"
    }

    /** 账号密码登录 → authorToken */
    suspend fun login(account: String, password: String): String = withContext(Dispatchers.IO) {
        val passport = account.trim()
        if (passport.isEmpty() || password.isEmpty()) throw PanException(g("请输入 123 云盘账号和密码", "Enter your 123 Pan account and password"))
        val body = JSONObject()
            .put("passport", passport)
            .put("password", password)
            .put("remember", false)
            .toString()
            .toRequestBody(JSON)
        val req = Request.Builder()
            .url(SIGN_IN_URL)
            .header("platform", "web")
            .header("app-version", "132")
            .header("loginuuid", UUID.randomUUID().toString())
            .header("Origin", "https://user.123pan.cn")
            .header("Referer", "https://user.123pan.cn/")
            .header("User-Agent", SIGN_IN_UA)
            .post(body)
            .build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw PanException(g("登录失败：服务器返回异常（HTTP ${resp.code}）", "Sign-in failed: server returned an error (HTTP ${resp.code})"))
            }
            val code = json.optInt("code", -1)
            val token = json.optJSONObject("data")?.optString("token").orEmpty()
            if (code == 200 && token.isNotBlank()) return@use token
            val msg = json.optString("message")
            throw PanException(
                when {
                    msg.contains("密码") || msg.contains("账号") -> msg
                    msg.isNotBlank() -> msg
                    else -> g("登录失败（$code）", "Sign-in failed ($code)")
                }
            )
        }
    }

    private fun listPageSync(shareKey: String, passcode: String, parentId: String, next: String, page: Int): Page {
        val url = buildString {
            append(LIST_URL)
            append("?limit=100&next=").append(URLEncoder.encode(next, "UTF-8"))
            append("&orderBy=file_name&orderDirection=asc")
            append("&shareKey=").append(URLEncoder.encode(shareKey, "UTF-8"))
            append("&ParentFileId=").append(URLEncoder.encode(parentId, "UTF-8"))
            append("&Page=").append(page)
            if (passcode.isNotBlank()) append("&SharePwd=").append(URLEncoder.encode(passcode, "UTF-8"))
        }
        val req = Request.Builder().url(url).header("User-Agent", UA).build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw PanException(g("服务器返回异常（HTTP ${resp.code}）", "Server returned an error (HTTP ${resp.code})"))
            }
            val code = json.optInt("code", -1)
            if (code != 0) {
                val msg = json.optString("message")
                throw PanException(
                    when {
                        msg.contains("提取码") || msg.contains("密码") -> g("提取码不正确，请检查后重试", "Incorrect passcode, please check and try again")
                        msg.contains("分享") && (msg.contains("不存在") || msg.contains("失效")) -> g("分享不存在或已失效", "Share does not exist or has expired")
                        msg.isNotBlank() -> msg
                        else -> g("接口返回错误（$code）", "API returned error ($code)")
                    }
                )
            }
            val data = json.optJSONObject("data") ?: throw PanException(g("返回数据为空", "Empty response data"))
            if (data.optBoolean("Expired", false)) throw PanException(g("分享已过期或已失效", "Share has expired or is invalid"))
            val arr = data.optJSONArray("InfoList") ?: JSONArray()
            val files = ArrayList<PanFile>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val fid = o.optString("FileId")
                files.add(
                    PanFile(
                        fid = fid,
                        name = o.optString("FileName").ifBlank { g("未命名", "Unnamed") },
                        size = o.optLong("Size", 0L),
                        isDir = o.optInt("Type", 0) == 1,
                        fidToken = "${o.optString("S3KeyFlag")}|${o.optString("Etag")}|${o.optString("StorageNode")}",
                    )
                )
            }
            val nextRaw = data.optString("Next", "-1")
            val cursor = if (nextRaw == "-1" || files.isEmpty()) null else nextRaw
            return Page(files, cursor)
        }
    }

    /** 根目录解析：返回分享第一层文件列表 */
    suspend fun resolve(shareKey: String, passcode: String): PanApi.ShareData = withContext(Dispatchers.IO) {
        val first = listPageSync(shareKey, passcode, "0", "0", 1)
        val all = ArrayList(first.files)
        var cursor = first.next
        var page = 2
        while (cursor != null && page <= 20) {
            val p = listPageSync(shareKey, passcode, "0", cursor, page)
            all.addAll(p.files)
            cursor = p.next
            page++
        }
        PanApi.ShareData(
            stoken = "",
            title = g("123 云盘分享", "123 Pan share"),
            files = all,
            total = all.size,
        )
    }

    suspend fun listAll(shareKey: String, passcode: String, parentId: String): Pair<List<PanFile>, Int> =
        withContext(Dispatchers.IO) {
            val out = ArrayList<PanFile>()
            var cursor: String? = "0"
            var page = 1
            while (cursor != null && page <= 20) {
                val p = listPageSync(shareKey, passcode, parentId, cursor, page)
                out.addAll(p.files)
                cursor = p.next
                page++
            }
            out to out.size
        }

    /** 取分享文件直链（需要 authorToken） */
    suspend fun downloadUrl(shareKey: String, file: PanFile, token: String): PanApi.DownloadLink =
        withContext(Dispatchers.IO) {
            if (token.isBlank()) throw PanException(g("需要登录 123 云盘账号后才能取下载直链（到「账号」页登录）", "Sign in to your 123 Pan account to get a direct download link (on the Account tab)"))
            val parts = file.fidToken.split("|")
            val s3KeyFlag = parts.getOrNull(0).orEmpty()
            val etag = parts.getOrNull(1).orEmpty()
            val body = JSONObject()
                .put("ShareKey", shareKey)
                .put("FileID", file.fid)
                .put("S3KeyFlag", s3KeyFlag)
                .put("Size", file.size)
                .put("Etag", etag)
                .toString()
                .toRequestBody(JSON)
            val (ak, av) = sign("/b/api/share/download/info")
            val req = Request.Builder()
                .url(DL_URL)
                .header("User-Agent", UA)
                .header("platform", "android")
                .header("app-version", "39")
                .header("auth-key", ak)
                .header("auth-value", av)
                .header("authorization", "Bearer $token")
                .header("Origin", "https://www.123865.com")
                .header("Referer", "https://www.123865.com/")
                .post(body)
                .build()
            val rawUrl = client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(text) }.getOrElse {
                    throw PanException(g("服务器返回异常（HTTP ${resp.code}）", "Server returned an error (HTTP ${resp.code})"))
                }
                val code = json.optInt("code", -1)
                if (code != 0) {
                    val msg = json.optString("message")
                    throw PanException(
                        when {
                            code == 5112 -> g("需要登录 123 云盘账号后才能取下载直链（到「账号」页登录）", "Sign in to your 123 Pan account to get a direct download link (on the Account tab)")
                            msg.contains("提取码") || msg.contains("密码") -> g("提取码不正确", "Incorrect passcode")
                            msg.isNotBlank() -> msg
                            else -> g("取下载链接失败（$code）", "Failed to get download URL ($code)")
                        }
                    )
                }
                json.optJSONObject("data")?.optString("DownloadURL").orEmpty()
            }
            if (rawUrl.isBlank()) throw PanException(g("没有拿到下载地址", "No download URL returned"))
            val decoded = decodeDownloadUrl(rawUrl) ?: rawUrl
            val finalUrl = followRedirect(decoded)
            PanApi.DownloadLink(
                url = finalUrl,
                headers = mapOf("Referer" to DOWNLOAD_REFERER, "User-Agent" to UA),
            )
        }

    private fun decodeDownloadUrl(downloadUrl: String): String? {
        val trimmed = downloadUrl.trim()
        if (!trimmed.contains("://")) {
            return runCatching {
                val norm = trimmed.replace('-', '+').replace('_', '/')
                String(android.util.Base64.decode(norm, android.util.Base64.DEFAULT), Charsets.UTF_8)
                    .takeIf { it.startsWith("http", ignoreCase = true) }
            }.getOrNull()
        }
        val idx = trimmed.indexOf("params=")
        if (idx < 0) return null
        val params = trimmed.substring(idx + "params=".length).substringBefore('&')
        return runCatching {
            val norm = params.replace('-', '+').replace('_', '/')
            String(android.util.Base64.decode(norm, android.util.Base64.DEFAULT), Charsets.UTF_8)
                .takeIf { it.startsWith("http", ignoreCase = true) }
        }.getOrNull()
    }

    /** 123 CDN 的 JSON 跳转页（auto_redirect=0）：小响应且为 JSON 时取 data.redirect_url，最多 5 跳 */
    private fun followRedirect(initialUrl: String): String {
        var url = initialUrl
        repeat(5) {
            val next = probeRedirect(url) ?: return url
            url = next
        }
        return url
    }

    private fun probeRedirect(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("Referer", DOWNLOAD_REFERER)
            .header("User-Agent", UA)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
            if (len in 0..8192) {
                val body = resp.body?.string().orEmpty()
                if (body.trimStart().startsWith("{")) {
                    JSONObject(body).optJSONObject("data")
                        ?.optString("redirect_url")
                        ?.takeIf { it.isNotBlank() }
                } else null
            } else null
        }
    }.getOrNull()
}