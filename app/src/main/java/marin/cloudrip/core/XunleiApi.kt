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
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** 迅雷账号登录中间/结果：sessionId 非空=登录成功；needSms=true 表示需补短信验证 */
data class XunleiLoginStep(
    val needSms: Boolean = false,
    val smsCreditKey: String = "",
    val smsToken: String = "",
    val sessionId: String = "",
    val nickname: String = "",
    val userID: String = "",
    val reviewUrl: String = "",
    val message: String = "",
)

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
    private const val REFRESH_URL = "https://xluser-ssl.xunlei.com/v1/auth/token"
    private const val REFRESH_DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val REFRESH_CH_UA = "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\""
    private const val REFRESH_CH_PLATFORM = "\"Windows\""
    private val refreshLock = Any()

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
                throw PanException(g("迅雷验证码初始化失败${if (desc.isNotBlank()) "：$desc" else ""}", "Xunlei captcha init failed${if (desc.isNotBlank()) ": $desc" else ""}"))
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
                ?: throw PanException(g("服务器返回异常（HTTP $lastCode）", "Server returned an error (HTTP $lastCode)"))
            val error = json.optString("error")
            if (error == "captcha_invalid" && attempt == 0) continue
            if (error.isNotBlank()) {
                val desc = json.optString("error_description")
                throw PanException(
                    when {
                        error == "captcha_invalid" -> g("迅雷风控校验失败，请稍后再试", "Xunlei security check failed, please try again later")
                        desc.isNotBlank() -> desc
                        else -> g("迅雷接口返回错误（$error）", "Xunlei API returned error ($error)")
                    }
                )
            }
            return json
        }
        throw PanException(g("迅雷风控校验失败，请稍后再试", "Xunlei security check failed, please try again later"))
    }

    private fun parseFiles(data: JSONObject): List<PanFile> {
        val arr = data.optJSONArray("files") ?: return emptyList()
        val out = ArrayList<PanFile>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                PanFile(
                    fid = o.optString("id"),
                    name = o.optString("name").ifBlank { g("未命名", "Unnamed") },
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
            "PASS_CODE_EMPTY" -> throw PanException(g("该分享需要提取码，请把提取码一起粘贴进来", "This share needs a passcode; paste it together with the link"))
            "PASS_CODE_NEED" -> throw PanException(g("该分享需要提取码，请把提取码一起粘贴进来", "This share needs a passcode; paste it together with the link"))
            "PASS_CODE_ERROR" -> throw PanException(g("提取码不正确，请检查后重试", "Incorrect passcode, please check and try again"))
            "NOT_FOUND" -> throw PanException(g("分享不存在或已失效", "Share does not exist or has expired"))
        }
        val files = parseFiles(json)
        PanApi.ShareData(
            stoken = json.optString("pass_code_token"),
            title = json.optString("title").ifBlank { g("迅雷云盘分享", "Xunlei Drive share") },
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
                throw PanException(g("迅雷验证码初始化失败${if (desc.isNotBlank()) "：$desc" else ""}", "Xunlei captcha init failed${if (desc.isNotBlank()) ": $desc" else ""}"))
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
                ?: throw PanException(g("服务器返回异常（HTTP $lastCode）", "Server returned an error (HTTP $lastCode)"))
            val error = json.optString("error")
            if ((lastCode == 401 || error == "unauthenticated")) {
                throw PanException(g("迅雷登录已过期，请到「账号」页重新登录迅雷云盘", "Xunlei login expired, please sign in to Xunlei Drive again on the Account tab"))
            }
            if (error == "captcha_invalid" && attempt == 0) continue
            if (error.isNotBlank()) {
                val desc = json.optString("error_description")
                throw PanException(if (desc.isNotBlank()) desc else g("迅雷接口返回错误（$error）", "Xunlei API returned error ($error)"))
            }
            return json
        }
        throw PanException(g("迅雷风控校验失败，请稍后再试", "Xunlei security check failed, please try again later"))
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
        return json.optString("id").takeIf { it.isNotBlank() } ?: throw PanException(g("创建临时转存目录失败", "Failed to create temp save folder"))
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
        if (link.isBlank()) throw PanException(g("没有拿到迅雷下载地址", "No Xunlei download URL returned"))
        return PanApi.DownloadLink(
            url = link,
            headers = mapOf("User-Agent" to UA, "Referer" to "https://pan.xunlei.com/"),
        )
    }

    // ---------- 云盘页（个人盘浏览/配额/下载/新建/重命名/删除） ----------

    // ---------- access_token 过期自动续期（refresh_token） ----------

    private fun isTokenExpired(e: Throwable): Boolean {
        val msg = e.message.orEmpty()
        return e is PanException && (msg.contains("登录已过期") || msg.contains("unauthenticated"))
    }

    /** App 通道刷新（form 表单 + client_secret，原生登录拿到的 token 用这套） */
    private fun refreshViaApp(refreshToken: String): Pair<String, String>? = runCatching {
        val form = "application/x-www-form-urlencoded".toMediaType()
        val body = "grant_type=refresh_token" +
            "&client_id=$APP_CLIENT_ID" +
            "&client_secret=$APP_CLIENT_SECRET" +
            "&refresh_token=${URLEncoder.encode(refreshToken, "UTF-8")}"
        val req = Request.Builder()
            .url(REFRESH_URL)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("X-Device-Id", DEVICE_ID)
            .post(body.toRequestBody(form))
            .build()
        client.newCall(req).execute().use { resp ->
            val json = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
            val at = json.optString("access_token").ifBlank { json.optString("accessToken") }
            val rt = json.optString("refresh_token").ifBlank { json.optString("refreshToken") }
            if (at.isBlank()) null else at to rt
        }
    }.getOrNull()

    /** 网页通道刷新（JSON + 网页 client_id + 桌面 UA/client hints，必须不带 client_secret） */
    private fun refreshViaWeb(refreshToken: String): Pair<String, String>? = runCatching {
        val body = JSONObject()
            .put("grant_type", "refresh_token")
            .put("client_id", CLIENT_ID)
            .put("refresh_token", refreshToken)
            .toString()
        val req = Request.Builder()
            .url(REFRESH_URL)
            .header("Content-Type", "application/json")
            .header("X-Device-Id", DEVICE_ID)
            .header("X-Client-Id", CLIENT_ID)
            .header("Origin", "https://pan.xunlei.com")
            .header("Referer", "https://pan.xunlei.com/")
            .header("User-Agent", REFRESH_DESKTOP_UA)
            .header("Sec-Ch-Ua", REFRESH_CH_UA)
            .header("Sec-Ch-Ua-Mobile", "?0")
            .header("Sec-Ch-Ua-Platform", REFRESH_CH_PLATFORM)
            .post(body.toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { resp ->
            val json = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
            val at = json.optString("access_token").ifBlank { json.optString("accessToken") }
            val rt = json.optString("refresh_token").ifBlank { json.optString("refreshToken") }
            if (at.isBlank()) null else at to rt
        }
    }.getOrNull()

    /** 用旧凭证里的 refresh_token 换新 token → 写回 SessionStore（原账号槽）→ 返回新凭证串 */
    private fun refreshXunleiCookie(oldCookie: String): String? = synchronized(refreshLock) {
        val stored = SessionStore.cookie(Platform.XUNLEI)
        // 并发请求里已有别的调用刷新过：直接用新凭证（且与旧的不一样）
        if (!stored.isNullOrBlank() && stored != oldCookie && isValidTokenString(stored)) return stored
        val rt = oldCookie.substringAfter("refresh_token=", "").substringBefore(";").trim()
        if (rt.isBlank()) return null
        val pair = refreshViaApp(rt) ?: refreshViaWeb(rt) ?: return null
        val fresh = "access_token=${pair.first}; refresh_token=${pair.second.ifBlank { rt }};"
        SessionStore.replaceMatchingCookie(Platform.XUNLEI, oldCookie, fresh)
        fresh
    }

    /** 云盘接口统一入口：遇到 token 过期（401/unauthenticated）先 refresh_token 续期，再重试一次 */
    private suspend fun <T> withTokenRefresh(cookie: String, block: suspend (String) -> T): T =
        try {
            block(cookie)
        } catch (e: PanException) {
            if (!isTokenExpired(e)) throw e
            val fresh = refreshXunleiCookie(cookie) ?: throw e
            try {
                block(fresh)
            } catch (e2: PanException) {
                if (isTokenExpired(e2)) throw PanException(g("迅雷登录已过期，请到「账号」页重新登录迅雷云盘", "Xunlei login expired, please sign in to Xunlei Drive again on the Account tab"))
                throw e2
            }
        }

    private fun cloudAuth(cookie: String): Pair<String, String> {
        val token = tokenOf(cookie)
        if (token.isBlank()) throw PanException(g("迅雷登录已过期，请到「账号」页重新登录迅雷云盘", "Xunlei login expired, please sign in to Xunlei Drive again on the Account tab"))
        return token to jwtSub(token)
    }

    /** 云盘页列目录：自动翻页返回该目录全部条目 */
    suspend fun cloudList(cookie: String, parentId: String): List<CloudFile> =
        withTokenRefresh(cookie) { fresh -> cloudListInner(fresh, parentId) }

    private suspend fun cloudListInner(cookie: String, parentId: String): List<CloudFile> = withContext(Dispatchers.IO) {
        val (token, userId) = cloudAuth(cookie)
        val all = ArrayList<CloudFile>()
        var pageToken = ""
        repeat(100) {
            val filters = URLEncoder.encode("""{"trashed":{"eq":false}}""", "UTF-8")
            val url = "$FILES_URL?parent_id=${URLEncoder.encode(parentId, "UTF-8")}" +
                "&page_token=${URLEncoder.encode(pageToken, "UTF-8")}" +
                "&limit=100&with_audit=true&filters=$filters&thumbnail_size=SIZE_SMALL"
            val json = panCallLogged(url, "GET:/drive/v1/files", token, userId)
            val arr = json.optJSONArray("files")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    if (id.isBlank()) continue
                    val isDir = o.optString("kind") == "drive#folder"
                    val size = o.optLong("size", 0L).takeIf { it > 0L }
                        ?: o.optString("size").toLongOrNull() ?: 0L
                    all.add(
                        CloudFile(
                            fid = id,
                            name = o.optString("name").ifBlank { g("未命名", "Unnamed") },
                            size = if (isDir) 0L else size,
                            isDir = isDir,
                        )
                    )
                }
            }
            val next = json.optString("next_page_token")
            if (next.isBlank()) return@withContext all
            pageToken = next
        }
        all
    }

    /** 云盘页空间配额：GET /drive/v1/about 的 quota.usage / quota.limit */
    suspend fun cloudQuota(cookie: String): CloudQuota? = withContext(Dispatchers.IO) {
        runCatching {
            val (token, userId) = cloudAuth(cookie)
            val json = panCallLogged("https://api-pan.xunlei.com/drive/v1/about", "GET:/drive/v1/about", token, userId)
            val quota = json.optJSONObject("quota") ?: return@runCatching null
            val total = quota.optLong("limit", 0L)
            val used = quota.optLong("usage", 0L)
            if (total <= 0L) null else CloudQuota(used, total)
        }.getOrNull()
    }

    /** 云盘页取下载直链 */
    suspend fun cloudDownload(cookie: String, file: CloudFile): CloudLink =
        withTokenRefresh(cookie) { fresh -> cloudDownloadInner(fresh, file) }

    private suspend fun cloudDownloadInner(cookie: String, file: CloudFile): CloudLink = withContext(Dispatchers.IO) {
        val (token, userId) = cloudAuth(cookie)
        val link = getFileLink(file.fid, token, userId)
        CloudLink(
            url = link.url,
            fileName = file.name,
            size = if (file.size > 0L) file.size else -1L,
            extraHeaders = link.headers,
        )
    }

    /** 云盘页新建文件夹 */
    suspend fun cloudCreateFolder(cookie: String, parentId: String, name: String): String =
        withTokenRefresh(cookie) { fresh -> cloudCreateFolderInner(fresh, parentId, name) }

    private suspend fun cloudCreateFolderInner(cookie: String, parentId: String, name: String): String = withContext(Dispatchers.IO) {
        val (token, userId) = cloudAuth(cookie)
        createFolder(name, parentId, token, userId)
    }

    /** 云盘页重命名：PATCH /drive/v1/files/{id}，body {"name"} */
    suspend fun cloudRename(cookie: String, file: CloudFile, newName: String): Unit =
        withTokenRefresh(cookie) { fresh -> cloudRenameInner(fresh, file, newName) }

    private suspend fun cloudRenameInner(cookie: String, file: CloudFile, newName: String): Unit = withContext(Dispatchers.IO) {
        val (token, userId) = cloudAuth(cookie)
        panCallLogged(
            "$FILES_URL/${file.fid}", "PATCH:/drive/v1/files/${file.fid}", token, userId,
            JSONObject().put("name", newName).toString(),
        )
        Unit
    }

    /** 云盘页删除：POST /drive/v1/files:batchTrash（进回收站） */
    suspend fun cloudDelete(cookie: String, file: CloudFile): Unit =
        withTokenRefresh(cookie) { fresh -> cloudDeleteInner(fresh, file) }

    private suspend fun cloudDeleteInner(cookie: String, file: CloudFile): Unit = withContext(Dispatchers.IO) {
        val (token, userId) = cloudAuth(cookie)
        panCallLogged(
            "$FILES_URL:batchTrash", "POST:/drive/v1/files:batchTrash", token, userId,
            JSONObject().put("ids", JSONArray().put(file.fid)).put("space", "").toString(),
        )
        Unit
    }

    /** 取分享文件直链：建临时目录 → 转存 → 取直链 → 删除临时转存 */
    suspend fun downloadUrl(shareId: String, passCodeToken: String, file: PanFile, tokenStr: String): PanApi.DownloadLink =
        withContext(Dispatchers.IO) {
            val token = tokenOf(tokenStr)
            if (token.isBlank()) throw PanException(g("需要登录迅雷云盘账号后才能取下载直链（到「账号」页登录）", "Sign in to your Xunlei Drive account to get a direct download link (on the Account tab)"))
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
            if (newId.isBlank()) throw PanException(g("转存失败，没有拿到文件", "Save failed: no file returned"))
            val link = getFileLink(newId, token, userId)
            runCatching {
                panCallLogged(
                    "$FILES_URL:batchDelete", "POST:/drive/v1/files:batchDelete", token, userId,
                    JSONObject().put("ids", org.json.JSONArray().put(newId)).put("space", "").toString(),
                )
            }
            link
        }

    // ---------- 云盘页上传（gcid 秒传判定 + S3 V4 分片直传） ----------

    private const val S3_REGION = "xunlei"

    private val uploadClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private class S3Resp(val code: Int, val etag: String, val body: String) {
        val ok: Boolean get() = code in 200..299
    }

    private class XlFileBody(
        private val file: java.io.File,
        private val start: Long,
        private val len: Long,
        private val type: okhttp3.MediaType,
    ) : okhttp3.RequestBody() {
        override fun contentType(): okhttp3.MediaType = type
        override fun contentLength(): Long = len
        override fun writeTo(sink: okio.BufferedSink) {
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                var left = len
                val buf = ByteArray(64 * 1024)
                while (left > 0) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw java.io.IOException(g("读取上传文件失败", "Failed to read upload file"))
                    sink.write(buf, 0, n)
                    left -= n
                }
            }
        }
    }

    private class XlBytesBody(private val bytes: ByteArray, private val type: okhttp3.MediaType) : okhttp3.RequestBody() {
        override fun contentType(): okhttp3.MediaType = type
        override fun contentLength(): Long = bytes.size.toLong()
        override fun writeTo(sink: okio.BufferedSink) { sink.write(bytes) }
    }

    private fun hexLower(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = digits[v ushr 4]
            out[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(out)
    }

    private fun sha256HexOf(bytes: ByteArray): String =
        hexLower(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun sha256Range(file: java.io.File, start: Long, end: Long): String {
        val md = MessageDigest.getInstance("SHA-256")
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            var left = end - start
            val buf = ByteArray(64 * 1024)
            while (left > 0) {
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) throw java.io.IOException(g("读取上传文件失败", "Failed to read upload file"))
                md.update(buf, 0, n)
                left -= n
            }
        }
        return hexLower(md.digest())
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun isoStamp(): String {
        val fmt = java.text.SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
        return fmt.format(java.util.Date())
    }

    private fun s3Escape(raw: String): String {
        val digits = "0123456789ABCDEF"
        val builder = StringBuilder()
        for (byte in raw.toByteArray(Charsets.UTF_8)) {
            val v = byte.toInt() and 0xFF
            val safe = v in 'A'.code..'Z'.code || v in 'a'.code..'z'.code || v in '0'.code..'9'.code ||
                v == '-'.code || v == '.'.code || v == '_'.code || v == '~'.code
            if (safe) builder.append(v.toChar())
            else builder.append('%').append(digits[v ushr 4]).append(digits[v and 0x0F])
        }
        return builder.toString()
    }

    private fun s3XmlError(body: String): Boolean =
        Regex("<(?:[\\w-]+:)?Error(?:\\s|>)").containsMatchIn(body)

    private fun s3XmlValue(body: String, tag: String): String {
        val match = Regex("<$tag>([\\s\\S]*?)</$tag>").find(body)?.groupValues?.get(1) ?: ""
        return match.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&amp;", "&")
    }

    private fun s3CompleteXml(etags: List<String>): String = buildString {
        append("<CompleteMultipartUpload>")
        etags.forEachIndexed { index, etag ->
            append("<Part><PartNumber>").append(index + 1).append("</PartNumber><ETag>")
            append(etag.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")).append("</ETag></Part>")
        }
        append("</CompleteMultipartUpload>")
    }

    /**
     * 迅雷 gcid：按「256KiB 起、随文件大小指数放大（上限 2MiB）」分块，每块算 SHA1，
     * 把这些 SHA1 的原始字节拼起来整体再算一次 SHA1，转大写十六进制。
     */
    private fun gcidOf(file: java.io.File): String {
        val size = file.length()
        var blockSize = 0x40000L
        while (size / blockSize > 0x200 && blockSize < 0x200000L) blockSize *= 2
        val count = maxOf(1L, (size + blockSize - 1) / blockSize)
        val concat = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        java.io.RandomAccessFile(file, "r").use { raf ->
            for (i in 0 until count) {
                val start = i * blockSize
                val len = minOf(size - start, blockSize)
                raf.seek(start)
                val md = MessageDigest.getInstance("SHA-1")
                var left = len
                while (left > 0) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw java.io.IOException(g("读取上传文件失败", "Failed to read upload file"))
                    md.update(buf, 0, n)
                    left -= n
                }
                concat.write(md.digest())
            }
        }
        val g = MessageDigest.getInstance("SHA-1").digest(concat.toByteArray())
        return hexLower(g).uppercase()
    }

    /**
     * 云盘页上传：`POST /drive/v1/files`（hash=gcid，upload_type=UPLOAD_TYPE_RESUMABLE；命中秒传返回 file.id）
     * → 若返回 `resumable.params` 则以 S3 V4 签名直传到对象存储（单分片一次 PUT，大文件 `?uploads` → 分片 PUT → 合并）。
     */
    suspend fun cloudUpload(cookie: String, parentId: String, file: java.io.File, name: String): String =
        withTokenRefresh(cookie) { fresh -> cloudUploadInner(fresh, parentId, file, name) }

    private suspend fun cloudUploadInner(cookie: String, parentId: String, file: java.io.File, name: String): String =
        withContext(Dispatchers.IO) {
            val (token, userId) = cloudAuth(cookie)
            val size = file.length()
            if (size <= 0L) throw PanException(g("迅雷不支持上传空文件", "Xunlei does not support uploading empty files"))
            val gcid = gcidOf(file)
            val body = JSONObject()
                .put("kind", "drive#file")
                .put("parent_id", parentId)
                .put("name", name)
                .put("size", size)
                .put("hash", gcid)
                .put("upload_type", "UPLOAD_TYPE_RESUMABLE")
                .put("space", "")
                .toString()
            val raw = panCallLogged(FILES_URL, "POST:/drive/v1/files", token, userId, body)
            val data = raw.optJSONObject("data") ?: raw
            val params = data.optJSONObject("resumable")?.optJSONObject("params")
            var fileId = data.optJSONObject("file")?.optString("id").orEmpty()
                .ifBlank { data.optString("id") }
            if (params != null && params.length() > 0) {
                s3UploadFile(
                    endpoint = params.optString("endpoint"),
                    bucket = params.optString("bucket"),
                    objectKey = params.optString("key"),
                    accessKey = params.optString("access_key_id"),
                    secretKey = params.optString("access_key_secret"),
                    securityToken = params.optString("security_token"),
                    file = file,
                )
            }
            fileId
        }

    private fun s3UploadFile(
        endpoint: String,
        bucket: String,
        objectKey: String,
        accessKey: String,
        secretKey: String,
        securityToken: String,
        file: java.io.File,
    ) {
        if (endpoint.isBlank() || bucket.isBlank() || objectKey.isBlank() || accessKey.isBlank() || secretKey.isBlank()) {
            throw PanException(g("迅雷上传凭证不完整", "Incomplete Xunlei upload credentials"))
        }
        var base = endpoint.trim()
        if (!base.startsWith("http://") && !base.startsWith("https://")) base = "https://$base"
        val schemeEnd = base.indexOf("://") + 3
        val originRest = base.substring(schemeEnd).trimEnd('/')
        val host = originRest.substringBefore('/')
        val finalHost = if (host.startsWith("$bucket.")) host else "$bucket.$host"
        val origin = base.substring(0, schemeEnd) + finalHost
        val path = "/" + objectKey.split('/').joinToString("/") { s3Escape(it) }
        val size = file.length()

        fun request(
            method: String,
            parameters: Map<String, String> = emptyMap(),
            body: String? = null,
            start: Long? = null,
            end: Long? = null,
        ): S3Resp {
            val stamp = isoStamp()
            val date = stamp.substring(0, 8)
            val contentHash = if (start == null) {
                sha256HexOf((body ?: "").toByteArray(Charsets.UTF_8))
            } else {
                sha256Range(file, start, end ?: size)
            }
            val signed = sortedMapOf(
                "host" to finalHost,
                "x-amz-content-sha256" to contentHash,
                "x-amz-date" to stamp,
            )
            if (securityToken.isNotBlank()) signed["x-amz-security-token"] = securityToken
            val names = signed.keys.joinToString(";")
            val canonicalQuery = parameters.keys.sorted()
                .joinToString("&") { "${s3Escape(it)}=${s3Escape(parameters.getValue(it))}" }
            val canonicalHeaders = signed.entries.joinToString("") { "${it.key}:${it.value}\n" }
            val canonical = "$method\n$path\n$canonicalQuery\n$canonicalHeaders\n$names\n$contentHash"
            val scope = "$date/$S3_REGION/s3/aws4_request"
            val toSign = "AWS4-HMAC-SHA256\n$stamp\n$scope\n${sha256HexOf(canonical.toByteArray(Charsets.UTF_8))}"
            var key = hmacSha256(("AWS4$secretKey").toByteArray(Charsets.UTF_8), date.toByteArray(Charsets.UTF_8))
            key = hmacSha256(key, S3_REGION.toByteArray(Charsets.UTF_8))
            key = hmacSha256(key, "s3".toByteArray(Charsets.UTF_8))
            key = hmacSha256(key, "aws4_request".toByteArray(Charsets.UTF_8))
            val signature = hexLower(hmacSha256(key, toSign.toByteArray(Charsets.UTF_8)))
            val url = origin + path + (if (canonicalQuery.isEmpty()) "" else "?$canonicalQuery")
            val builder = Request.Builder().url(url)
                .header("Host", finalHost)
                .header("x-amz-content-sha256", contentHash)
                .header("x-amz-date", stamp)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=$accessKey/$scope, SignedHeaders=$names, Signature=$signature")
            if (securityToken.isNotBlank()) builder.header("x-amz-security-token", securityToken)
            val type = (if (start == null) "application/xml" else "application/octet-stream").toMediaType()
            val bodyObj: okhttp3.RequestBody = if (start == null) {
                XlBytesBody((body ?: "").toByteArray(Charsets.UTF_8), type)
            } else {
                XlFileBody(file, start, (end ?: size) - start, type)
            }
            uploadClient.newCall(builder.method(method, bodyObj).build()).execute().use { resp ->
                return S3Resp(resp.code, resp.header("ETag").orEmpty(), resp.body?.string().orEmpty())
            }
        }

        val partSize = maxOf(8L * 1024 * 1024, (size + 8999) / 9000)
        if (size <= partSize) {
            val r = request("PUT", start = 0L, end = size)
            if (!r.ok || s3XmlError(r.body)) throw PanException(g("迅雷上传失败（HTTP ${r.code}）", "Xunlei upload failed (HTTP ${r.code})"))
            return
        }
        val init = request("POST", parameters = mapOf("uploads" to ""))
        if (!init.ok || s3XmlError(init.body)) throw PanException(g("迅雷创建分片任务失败（HTTP ${init.code}）", "Failed to create Xunlei multipart task (HTTP ${init.code})"))
        val uploadId = s3XmlValue(init.body, "UploadId")
        if (uploadId.isBlank()) throw PanException(g("迅雷未返回分片任务 ID", "Xunlei returned no multipart task ID"))
        var completed = false
        try {
            val etags = ArrayList<String>()
            var offset = 0L
            while (offset < size) {
                val stop = minOf(size, offset + partSize)
                val r = request(
                    "PUT",
                    parameters = mapOf("partNumber" to (etags.size + 1).toString(), "uploadId" to uploadId),
                    start = offset,
                    end = stop,
                )
                if (!r.ok) throw PanException(g("迅雷分片上传失败（HTTP ${r.code}）", "Xunlei multipart upload failed (HTTP ${r.code})"))
                if (r.etag.isBlank()) throw PanException(g("迅雷分片上传未返回 ETag", "Xunlei multipart upload returned no ETag"))
                etags.add(r.etag)
                offset = stop
            }
            val merged = request("POST", parameters = mapOf("uploadId" to uploadId), body = s3CompleteXml(etags))
            if (!merged.ok || s3XmlError(merged.body)) throw PanException(g("迅雷合并分片失败（HTTP ${merged.code}）", "Failed to merge Xunlei parts (HTTP ${merged.code})"))
            completed = true
        } finally {
            if (!completed) runCatching { request("DELETE", parameters = mapOf("uploadId" to uploadId)) }
        }
    }

    // ---------- 账号登录（账号密码 / 短信验证码，原生表单用） ----------

    private const val AUTH_BASE = "https://xluser-ssl.xunlei.com"
    private const val LOGIN_URL = "$AUTH_BASE/xluser.core.login/v3/login"
    private const val SEND_SMS_URL = "$AUTH_BASE/xluser.core.login/v3/sendsms"
    private const val SMS_LOGIN_URL = "$AUTH_BASE/xluser.core.login/v3/smslogin"
    private const val TOKEN_URL = "$AUTH_BASE/v1/auth/signin/token"
    private const val APP_CLIENT_SECRET = "Xp6vsy4tN9toTVdMSpomVdXpRmES"

    private fun baseLoginBody(
        deviceId: String,
        clientVersion: String,
        sdkVersion: String,
        creditKey: String = "",
    ): JSONObject = JSONObject()
        .put("protocolVersion", "301")
        .put("sequenceNo", (10000000 + java.util.concurrent.ThreadLocalRandom.current().nextInt(90000000)).toString())
        .put("platformVersion", "10")
        .put("isCompressed", "0")
        .put("appid", "40")
        .put("clientVersion", clientVersion)
        .put("peerID", XunleiDevice.peerId())
        .put("appName", "ANDROID-com.xunlei.downloadprovider")
        .put("sdkVersion", sdkVersion)
        .put("devicesign", XunleiDevice.deviceSign())
        .put("netWorkType", "WIFI")
        .put("providerName", "NONE")
        .put("deviceModel", "M2004J7AC")
        .put("deviceName", "Xiaomi_M2004j7ac")
        .put("OSVersion", "12")
        .put("creditkey", creditKey)
        .put("hl", "zh-CN")

    private fun parseLoginResponse(json: JSONObject): XunleiLoginStep {
        val errorCode = json.optString("errorCode")
        if (errorCode == "0" || json.optString("error") == "success") {
            return XunleiLoginStep(
                needSms = false,
                sessionId = json.optString("sessionID"),
                nickname = json.optString("nickName"),
                userID = json.optString("userID"),
                message = g("登录成功", "Signed in"),
            )
        }
        val error = json.optString("error")
        val verifyType = json.optString("verifyType")
        val needSms = error == "review_panel" || errorCode == "1007" || verifyType.isNotBlank()
        return XunleiLoginStep(
            needSms = needSms,
            reviewUrl = json.optString("reviewurl"),
            message = json.optString("errorDesc")
                .ifBlank { json.optString("error_description") }
                .ifBlank { json.optString("errorDescription") }
                .ifBlank { if (needSms) g("迅雷安全校验需要短信验证", "Xunlei security check needs SMS verification") else g("登录失败（$errorCode）", "Sign-in failed ($errorCode)") },
        )
    }

    /** 账号密码登录（新设备首次登录常返回 review_panel → needSms=true，需要再发短信并补验） */
    suspend fun loginWithPassword(username: String, password: String): XunleiLoginStep = withContext(Dispatchers.IO) {
        if (username.isBlank() || password.isEmpty()) throw PanException(g("请输入迅雷账号和密码", "Enter your Xunlei account and password"))
        val deviceId = XunleiDevice.deviceId()
        val body = baseLoginBody(deviceId, "25.0.5.25", "513006")
            .put("userName", username)
            .put("passWord", password)
            .put("verifyKey", "")
            .put("verifyCode", "")
            .put("isMd5Pwd", "0")
            .toString()
        val req = Request.Builder()
            .url(LOGIN_URL)
            .header("User-Agent", "android-ok-http-client/xl-acc-sdk/version-5.1.3.513006")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw PanException(g("迅雷登录接口返回异常（HTTP ${resp.code}）", "Xunlei login API returned an error (HTTP ${resp.code})"))
            }
            parseLoginResponse(json)
        }
    }

    /** 发送短信验证码：返回 creditkey / token（smsLogin 需要） */
    suspend fun sendLoginSms(mobile: String): XunleiLoginStep = withContext(Dispatchers.IO) {
        if (mobile.isBlank()) throw PanException(g("请输入手机号", "Enter your phone number"))
        val deviceId = XunleiDevice.deviceId()
        val body = baseLoginBody(deviceId, "8.31.0.9726", "231500")
            .put("mobile", mobile)
            .put("register", "0")
            .toString()
        val req = Request.Builder()
            .url(SEND_SMS_URL)
            .header("User-Agent", "android-ok-http-client/xl-acc-sdk/version-5.0.12.512000")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw PanException(g("发送验证码接口返回异常（HTTP ${resp.code}）", "Send-code API returned an error (HTTP ${resp.code})"))
            }
            val err = json.optString("error")
            val errCode = json.optString("errorCode")
            val failed = json.optString("creditkey").isBlank() && json.optString("token").isBlank()
            XunleiLoginStep(
                needSms = true,
                smsCreditKey = json.optString("creditkey"),
                smsToken = json.optString("token"),
                message = json.optString("errorDesc")
                    .ifBlank { json.optString("error_description") }
                    .ifBlank { if (failed) g("发送验证码失败（${err.ifBlank { errCode }}）", "Failed to send code (${err.ifBlank { errCode }})") else g("验证码已发送", "Verification code sent") },
            )
        }
    }

    /** 短信验证码登录（返回 sessionId 后还要换 token） */
    suspend fun smsLogin(mobile: String, smsCode: String, creditKey: String, smsToken: String): XunleiLoginStep =
        withContext(Dispatchers.IO) {
            val deviceId = XunleiDevice.deviceId()
            val body = baseLoginBody(deviceId, "8.31.0.9726", "231500", creditKey)
                .put("mobile", mobile)
                .put("smsCode", smsCode)
                .put("token", smsToken)
                .put("register", "0")
                .toString()
            val req = Request.Builder()
                .url(SMS_LOGIN_URL)
                .header("User-Agent", "android-ok-http-client/xl-acc-sdk/version-5.0.12.512000")
                .header("Content-Type", "application/json")
                .post(body.toRequestBody(JSON))
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(text) }.getOrElse {
                    throw PanException(g("短信登录接口返回异常（HTTP ${resp.code}）", "SMS login API returned an error (HTTP ${resp.code})"))
                }
                parseLoginResponse(json)
            }
        }

    /** 换 token 前的 captcha/init（meta 带 captcha_sign + 真实 user_id，否则拿降级 token） */
    private fun loginCaptchaToken(deviceId: String, username: String, userId: String): String {
        val ts = System.currentTimeMillis().toString()
        val body = JSONObject()
            .put("action", "POST:/auth/signin/token")
            .put("captcha_token", "")
            .put("client_id", APP_CLIENT_ID)
            .put("device_id", deviceId)
            .put(
                "meta",
                JSONObject()
                    .put("username", username)
                    .put("client_version", APP_CLIENT_VERSION)
                    .put("package_name", APP_PACKAGE_NAME)
                    .put("timestamp", ts)
                    .put("captcha_sign", appCaptchaSign(deviceId, ts))
                    .put("user_id", userId.ifBlank { "0" }),
            )
            .put("redirect_uri", "xlaccsdk01://xunlei.com/callback?state=harbor")
            .toString()
        val req = Request.Builder()
            .url(CAPTCHA_URL)
            .header("User-Agent", APP_UA)
            .header("Accept", "application/json;charset=UTF-8")
            .header("Content-Type", "application/json")
            .header("X-Client-Id", APP_CLIENT_ID)
            .header("X-Device-Id", deviceId)
            .header("X-Client-Version", "8.31.0.9726")
            .post(body.toRequestBody(JSON))
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                JSONObject(resp.body?.string() ?: "{}").optString("captcha_token")
            }
        }.getOrDefault("")
    }

    /** 用 sessionID 换 access_token / refresh_token（官方时序：smslogin/login → captcha/init → signin/token） */
    suspend fun exchangeLoginToken(sessionId: String, username: String, userId: String): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            val deviceId = XunleiDevice.deviceId()
            val captcha = loginCaptchaToken(deviceId, username, userId)
            val body = JSONObject()
                .put("client_id", APP_CLIENT_ID)
                .put("client_secret", APP_CLIENT_SECRET)
                .put("provider", "access_end_point_token")
                .put("signin_token", sessionId)
                .toString()
            val builder = Request.Builder()
                .url(TOKEN_URL)
                .header("User-Agent", APP_UA)
                .header("Accept", "application/json;charset=UTF-8")
                .header("Content-Type", "application/json")
                .header("X-Client-Id", APP_CLIENT_ID)
                .header("X-Device-Id", deviceId)
                .header("X-Client-Version", "8.31.0.9726")
            if (captcha.isNotBlank()) builder.header("X-Captcha-Token", captcha)
            runCatching {
                client.newCall(builder.post(body.toRequestBody(JSON)).build()).execute().use { resp ->
                    val json = JSONObject(resp.body?.string() ?: "{}")
                    val at = json.optString("access_token").ifBlank { json.optString("accessToken") }
                    val rt = json.optString("refresh_token").ifBlank { json.optString("refreshToken") }
                    if (at.isBlank()) null else at to rt
                }
            }.getOrNull()
        }

    /** 校验新拿到的 access_token 是否真的能用（GET /drive/v1/about；App 通道包 data，网页通道顶层 kind） */
    suspend fun verifyLoginToken(accessToken: String): Boolean = withContext(Dispatchers.IO) {
        if (accessToken.isBlank()) return@withContext false
        runCatching {
            val captcha = fetchAppCaptcha("GET:/drive/v1/about", jwtSub(accessToken))
            val req = Request.Builder()
                .url("https://api-pan.xunlei.com/drive/v1/about")
                .header("User-Agent", UA)
                .header("X-Device-Id", DEVICE_ID)
                .header("X-Client-Id", APP_CLIENT_ID)
                .header("X-Client-Version", "8.31.0.9726")
                .header("Authorization", "Bearer $accessToken")
                .header("X-Captcha-Token", captcha)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val json = JSONObject(resp.body?.string() ?: "{}")
                json.optJSONObject("data") != null || json.optString("kind") == "drive#about"
            }
        }.getOrDefault(false)
    }
}
