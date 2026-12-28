package marin.cloudrip.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 迅雷网盘分享解析。
 * - 分享接口允许匿名访问，但必须带 X-Captcha-Token：用网页版 captcha 签名（本地 md5 9 层盐）换 token，
 *   并用网页 client_id（X-Client-Id 头）标识身份，否则服务端报 client_id not match。
 * - 列目录（根目录 share / 子目录 share/detail）匿名即可；取下载直链需要登录后转存，当前版本暂不支持。
 */
object XunleiApi {

    private const val CLIENT_ID = "Xqp0kJBXWhwaTpB6"
    private const val WEB_CLIENT_VERSION = "1.93.10"
    private const val PACKAGE_NAME = "pan.xunlei.com"
    private const val SIGN_HOST = "pan.xunlei.com"
    private const val DEVICE_ID = "78a70629a2b17d0b4302317ffa94807a"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
    private const val CAPTCHA_URL = "https://xluser-ssl.xunlei.com/v1/shield/captcha/init"
    private const val SHARE_URL = "https://api-pan.xunlei.com/drive/v1/share"
    private const val DETAIL_URL = "https://api-pan.xunlei.com/drive/v1/share/detail"

    private val SALTS = listOf(
        "DVM8BRQfJWDsIE0JbH5GCUM0z0jU1yGymBTj4Eyloazv1F+w0G7ig",
        "T",
        "a1fUxfjOO1/dW++DpGupRgw9P93L",
        "aktKbp+/lQc3MvlMHIupt65LjAgJOL6ttMFvTKK+7+WKubSf9rT",
        "SB/ne9FQUnQmWz4Wuv9KqKfGOBOCUubpHpECxOHfD4hNoMclYA2Yq",
        "sOZFBQ8IMFy3OFjAIf/eA65iqFvS9TIKzLyrhiT6",
        "ZhJdLgL7MGh2GanboB0yk",
        "Osf",
        "v",
    )

    private val JSON = "application/json".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** action → (token, expiresAtMs) */
    private val captchaCache = ConcurrentHashMap<String, Pair<String, Long>>()

    private fun md5Hex(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    private fun captchaSign(tsMs: Long): String {
        var h = CLIENT_ID + WEB_CLIENT_VERSION + SIGN_HOST + DEVICE_ID + tsMs
        for (salt in SALTS) h = md5Hex(h + salt)
        return "1.$h"
    }

    private fun fetchCaptcha(action: String): String {
        val ts = System.currentTimeMillis()
        val body = JSONObject()
            .put("client_id", CLIENT_ID)
            .put("action", action)
            .put("device_id", DEVICE_ID)
            .put(
                "meta",
                JSONObject()
                    .put("username", "")
                    .put("phone_number", "")
                    .put("email", "")
                    .put("package_name", PACKAGE_NAME)
                    .put("client_version", WEB_CLIENT_VERSION)
                    .put("captcha_sign", captchaSign(ts))
                    .put("timestamp", ts.toString())
                    .put("user_id", "0"),
            )
            .toString()
        val req = Request.Builder()
            .url(CAPTCHA_URL)
            .header("Accept", "*/*")
            .header("Content-Type", "text/plain;charset=UTF-8")
            .header("Origin", "https://pan.xunlei.com")
            .header("Referer", "https://pan.xunlei.com/")
            .header("User-Agent", UA)
            .post(body.toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()
            val token = json?.optString("captcha_token").orEmpty()
            if (token.isBlank()) {
                val desc = json?.optString("error_description").orEmpty()
                throw PanException("迅雷验证码初始化失败${if (desc.isNotBlank()) "：$desc" else ""}")
            }
            val ttl = json?.optLong("expires_in", 300L) ?: 300L
            val expiresAt = System.currentTimeMillis() + (ttl - 60L).coerceAtLeast(30L) * 1000L
            captchaCache[action] = token to expiresAt
            return token
        }
    }

    private fun tokenFor(action: String, force: Boolean = false): String {
        val now = System.currentTimeMillis()
        val cached = captchaCache[action]
        if (!force && cached != null && cached.second > now && cached.first.isNotBlank()) return cached.first
        return fetchCaptcha(action)
    }

    /** GET 迅雷 pan 接口（匿名）；captcha_invalid 时换一个 token 重试一次 */
    private fun panGet(url: String, action: String): JSONObject {
        var lastText = ""
        var lastCode = 0
        for (attempt in 0 until 2) {
            val token = tokenFor(action, force = attempt > 0)
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("X-Device-Id", DEVICE_ID)
                .header("X-Client-Id", CLIENT_ID)
                .header("X-Client-Version", "8.31.0.9726")
                .header("Origin", "https://pan.xunlei.com")
                .header("Referer", "https://pan.xunlei.com/")
                .header("X-Captcha-Token", token)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                lastCode = resp.code
                lastText = resp.body?.string().orEmpty()
            }
            val json = runCatching { JSONObject(lastText) }.getOrNull()
                ?: throw PanException("服务器返回异常（HTTP $lastCode）")
            val error = json.optString("error")
            if (error == "captcha_invalid" && attempt == 0) continue
            if (error.isNotBlank()) {
                val desc = json.optString("error_description")
                throw PanException(
                    when {
                        error == "captcha_invalid" -> "迅雷风控校验失败，请稍后再试"
                        desc.isNotBlank() -> desc
                        else -> "迅雷接口返回错误（$error）"
                    }
                )
            }
            return json
        }
        throw PanException("迅雷风控校验失败，请稍后再试")
    }

    private fun parseFiles(data: JSONObject): List<PanFile> {
        val arr = data.optJSONArray("files") ?: return emptyList()
        val out = ArrayList<PanFile>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                PanFile(
                    fid = o.optString("id"),
                    name = o.optString("name").ifBlank { "未命名" },
                    size = o.optLong("size", 0L),
                    isDir = o.optString("kind") == "drive#folder",
                    fidToken = "",
                )
            )
        }
        return out
    }

    /** 分享根目录：返回标题、根文件列表、pass_code_token（作为后续子目录浏览的 stoken） */
    suspend fun resolve(shareId: String, passcode: String): PanApi.ShareData = withContext(Dispatchers.IO) {
        val url = buildString {
            append(SHARE_URL)
            append("?share_id=").append(URLEncoder.encode(shareId, "UTF-8"))
            append("&pass_code=").append(URLEncoder.encode(passcode, "UTF-8"))
            append("&limit=100&page_token=&thumbnail_size=SIZE_SMALL")
        }
        val json = panGet(url, "GET:/drive/v1/share")
        when (json.optString("share_status")) {
            "PASS_CODE_EMPTY" -> throw PanException("该分享需要提取码，请把提取码一起粘贴进来")
            "PASS_CODE_NEED" -> throw PanException("该分享需要提取码，请把提取码一起粘贴进来")
            "PASS_CODE_ERROR" -> throw PanException("提取码不正确，请检查后重试")
            "NOT_FOUND" -> throw PanException("分享不存在或已失效")
        }
        val files = parseFiles(json)
        PanApi.ShareData(
            stoken = json.optString("pass_code_token"),
            title = json.optString("title").ifBlank { "迅雷云盘分享" },
            files = files,
            total = files.size,
        )
    }

    /** 浏览子目录（parentId 为文件夹 id） */
    suspend fun listDir(shareId: String, passCodeToken: String, parentId: String): List<PanFile> =
        withContext(Dispatchers.IO) {
            val out = ArrayList<PanFile>()
            var pageToken = ""
            var page = 1
            while (page <= 20) {
                val url = buildString {
                    append(DETAIL_URL)
                    append("?share_id=").append(URLEncoder.encode(shareId, "UTF-8"))
                    append("&parent_id=").append(URLEncoder.encode(parentId, "UTF-8"))
                    append("&pass_code_token=").append(URLEncoder.encode(passCodeToken, "UTF-8"))
                    append("&limit=100&page_token=").append(URLEncoder.encode(pageToken, "UTF-8"))
                    append("&thumbnail_size=SIZE_SMALL")
                }
                val json = panGet(url, "GET:/drive/v1/share/detail")
                val files = parseFiles(json)
                out.addAll(files)
                val next = json.optString("next_page_token")
                if (files.isEmpty() || next.isBlank() || next == pageToken) break
                pageToken = next
                page++
            }
            out
        }

    // ====================== 登录后的取链流程 ======================

    /** 网页登录后从 localStorage 读凭证的 JS（返回 URL 编码的 JSON；空串 = 还没登录） */
    const val READ_CREDENTIAL_JS =
        "(function(){try{var k='credentials_Xqp0kJBXWhwaTpB6';" +
            "var sub=localStorage.getItem('current_sub');" +
            "var raw=sub?localStorage.getItem(k+'@'+sub):localStorage.getItem(k);" +
            "if(!raw)return '';var d=JSON.parse(raw);" +
            "if(!d||!d.access_token)return '';" +
            "return encodeURIComponent(JSON.stringify({access_token:d.access_token,refresh_token:d.refresh_token||''}));" +
            "}catch(e){return ''}})()"

    fun isValidTokenString(s: String?): Boolean {
        if (s.isNullOrBlank()) return false
        return s.substringAfter("access_token=", "").substringBefore(";").trim().isNotBlank()
    }

    private fun tokenOf(s: String): String =
        s.substringAfter("access_token=", "").substringBefore(";").trim()

    private fun jwtSub(token: String): String = runCatching {
        val payload = token.split(".").getOrNull(1) ?: return@runCatching ""
        val json = String(
            android.util.Base64.decode(payload, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP),
            Charsets.UTF_8,
        )
        JSONObject(json).optString("sub")
    }.getOrDefault("")

    private const val APP_CLIENT_ID = "Xp6vsxz_7IYVw2BB"
    private const val APP_CLIENT_VERSION = "8.31.0.9726"
    private const val APP_PACKAGE_NAME = "com.xunlei.downloadprovider"
    private const val APP_UA =
        "ANDROID-com.xunlei.downloadprovider/8.31.0.9726 netWorkType/5G appid/40 " +
            "deviceName/Xiaomi_M2004j7ac deviceModel/M2004J7AC OSVersion/12 protocolVersion/301 " +
            "platformVersion/10 sdkVersion/512000 Oauth2Client/0.9 (Linux 4_14_186-perf-gddfs8vbb238b) (JAVA 0)"
    private val APP_SALTS = listOf(
        "9uJNVj/wLmdwKrJaVj/omlQ",
        "Oz64Lp0GigmChHMf/6TNfxx7O9PyopcczMsnf",
        "Eb+L7Ce+Ej48u",
        "jKY0",
        "ASr0zCl6v8W4aidjPK5KHd1Lq3t+vBFf41dqv5+fnOd",
        "wQlozdg6r1qxh0eRmt3QgNXOvSZO6q/GXK",
        "gmirk+ciAvIgA/cxUUCema47jr/YToixTT+Q6O",
        "5IiCoM9B1/788ntB",
        "P07JH0h6qoM6TSUAK2aL9T5s2QBVeY9JWvalf",
        "+oK0AN",
    )
    private const val FILES_URL = "https://api-pan.xunlei.com/drive/v1/files"
    private const val RESTORE_URL = "https://api-pan.xunlei.com/drive/v1/share/restore"
    private const val TEMP_DIR = "CloudRip临时转存"

    private fun appCaptchaSign(deviceId: String, tsMs: String): String {
        var h = APP_CLIENT_ID + APP_CLIENT_VERSION + APP_PACKAGE_NAME + deviceId + tsMs
        for (salt in APP_SALTS) h = md5Hex(h + salt)
        return "1.$h"
    }

    private fun fetchAppCaptcha(action: String, userId: String): String {
        val ts = System.currentTimeMillis().toString()
        val body = JSONObject()
            .put("client_id", APP_CLIENT_ID)
            .put("action", action)
            .put("device_id", DEVICE_ID)
            .put("redirect_uri", "xlaccsdk01://xunlei.com/callback?state=harbor")
            .put(
                "meta",
                JSONObject()
                    .put("client_version", APP_CLIENT_VERSION)
                    .put("package_name", APP_PACKAGE_NAME)
                    .put("timestamp", ts)
                    .put("captcha_sign", appCaptchaSign(DEVICE_ID, ts))
                    .put("user_id", userId.ifBlank { "0" }),
            )
            .toString()
        val req = Request.Builder()
            .url(CAPTCHA_URL)
            .header("User-Agent", APP_UA)
            .header("Accept", "application/json;charset=UTF-8")
            .header("Content-Type", "application/json")
            .header("X-Client-Id", APP_CLIENT_ID)
            .header("X-Device-Id", DEVICE_ID)
            .header("X-Client-Version", "8.31.0.9726")
            .post(body.toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()
            val token = json?.optString("captcha_token").orEmpty()
            if (token.isBlank()) {
                val desc = json?.optString("error_description").orEmpty()
                throw PanException("迅雷验证码初始化失败${if (desc.isNotBlank()) "：$desc" else ""}")
            }
            return token
        }
    }

    /** 登录态 pan 接口调用（App 通道验证码；captcha_invalid 自动换新 token 重试一次） */
    private fun panCallLogged(url: String, action: String, token: String, userId: String, body: String? = null): JSONObject {
        var lastText = ""
        var lastCode = 0
        for (attempt in 0 until 2) {
            val captcha = fetchAppCaptcha(action, userId)
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("X-Device-Id", DEVICE_ID)
                .header("X-Client-Id", APP_CLIENT_ID)
                .header("X-Client-Version", "8.31.0.9726")
                .header("Content-Type", "application/json")
                .header("Origin", "https://pan.xunlei.com")
                .header("Referer", "https://pan.xunlei.com/")
                .header("Authorization", "Bearer $token")
                .header("X-Captcha-Token", captcha)
            if (body != null) builder.post(body.toRequestBody(JSON)) else builder.get()
            client.newCall(builder.build()).execute().use { resp ->
                lastCode = resp.code
                lastText = resp.body?.string().orEmpty()
            }
            val json = runCatching { JSONObject(lastText) }.getOrNull()
                ?: throw PanException("服务器返回异常（HTTP $lastCode）")
            val error = json.optString("error")
            if ((lastCode == 401 || error == "unauthenticated")) {
                throw PanException("迅雷登录已过期，请到「账号」页重新登录迅雷云盘")
            }
            if (error == "captcha_invalid" && attempt == 0) continue
            if (error.isNotBlank()) {
                val desc = json.optString("error_description")
                throw PanException(if (desc.isNotBlank()) desc else "迅雷接口返回错误（$error）")
            }
            return json
        }
        throw PanException("迅雷风控校验失败，请稍后再试")
    }

    private fun listRootFolders(token: String, userId: String): List<Pair<String, String>> {
        val filters = URLEncoder.encode("""{"trashed":{"eq":false}}""", "UTF-8")
        val url = "$FILES_URL?parent_id=&page_token=&limit=100&with_audit=true&filters=$filters&thumbnail_size=SIZE_SMALL"
        val json = panCallLogged(url, "GET:/drive/v1/files", token, userId)
        val arr = json.optJSONArray("files") ?: return emptyList()
        val out = ArrayList<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("kind") == "drive#folder") out.add(o.optString("id") to o.optString("name"))
        }
        return out
    }

    private fun createFolder(name: String, parentId: String, token: String, userId: String): String {
        val body = JSONObject()
            .put("kind", "drive#folder")
            .put("name", name)
            .put("parent_id", parentId)
            .put("space", "")
            .toString()
        val json = panCallLogged(FILES_URL, "POST:/drive/v1/files", token, userId, body)
        return json.optString("id").takeIf { it.isNotBlank() } ?: throw PanException("创建临时转存目录失败")
    }

    private fun ensureTempDir(token: String, userId: String): String {
        listRootFolders(token, userId).firstOrNull { it.second == TEMP_DIR }?.let { return it.first }
        return createFolder(TEMP_DIR, "", token, userId)
    }

    private fun getFileLink(fid: String, token: String, userId: String): PanApi.DownloadLink {
        val url = "$FILES_URL/$fid?_magic=2021&usage=PLAY&thumbnail_size=SIZE_LARGE&with=hdr10&with=subtitle_files"
        val json = panCallLogged(url, "GET:/drive/v1/files/$fid", token, userId)
        val link = json.optJSONObject("links")?.optJSONObject("application/octet-stream")?.optString("url").orEmpty()
            .ifBlank { json.optString("web_content_link") }
        if (link.isBlank()) throw PanException("没有拿到迅雷下载地址")
        return PanApi.DownloadLink(
            url = link,
            headers = mapOf("User-Agent" to UA, "Referer" to "https://pan.xunlei.com/"),
        )
    }

    /** 取分享文件直链：建临时目录 → 转存 → 取直链 → 删除临时转存 */
    suspend fun downloadUrl(shareId: String, passCodeToken: String, file: PanFile, tokenStr: String): PanApi.DownloadLink =
        withContext(Dispatchers.IO) {
            val token = tokenOf(tokenStr)
            if (token.isBlank()) throw PanException("需要登录迅雷云盘账号后才能取下载直链（到「账号」页登录）")
            val userId = jwtSub(token)
            val dirId = ensureTempDir(token, userId)
            val body = JSONObject()
                .put("share_id", shareId)
                .put("pass_code_token", passCodeToken)
                .put("parent_id", dirId)
                .put("ancestor_ids", org.json.JSONArray())
                .put("file_ids", org.json.JSONArray().put(file.fid))
                .put("specify_parent_id", true)
                .toString()
            val json = panCallLogged(RESTORE_URL, "POST:/drive/v1/share/restore", token, userId, body)
            val trace = json.optJSONObject("params")?.optString("trace_file_ids").orEmpty()
            val newId = runCatching {
                val m = JSONObject(trace)
                if (m.has(file.fid)) m.optString(file.fid) else m.keys().asSequence().firstOrNull()?.let { m.optString(it) }
            }.getOrNull().orEmpty().ifBlank { json.optString("file_id") }
            if (newId.isBlank()) throw PanException("转存失败，没有拿到文件")
            val link = getFileLink(newId, token, userId)
            runCatching {
                panCallLogged(
                    "$FILES_URL:batchDelete", "POST:/drive/v1/files:batchDelete", token, userId,
                    JSONObject().put("ids", org.json.JSONArray().put(newId)).put("space", "").toString(),
                )
            }
            link
        }
}