package marin.cloudrip.core

import marin.cloudrip.ui.g
import marin.cloudrip.ui.platformNamePlain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class PanException(message: String) : IOException(message)

/**
 * 夸克 / UC 网盘分享接口（两家同一套接口，只是域名、参数和 UA 不同）。
 *
 * - 列目录（token / detail）：游客即可，不需要登录。
 * - 取下载直链（file/download）：登录态带上账号 Cookie 即可，不用转存；
 *   未登录时游客链路也能取链，但服务端限制约 50MB 以内的小文件（超出返回 23018）。
 *   游客取链成功后响应会下发 `__pugs` 令牌，下载直链时必须带着它，否则 CDN 拒绝。
 */
object PanApi {

    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    // ---- User-Agent / 登录页常量 ----
    /** 夸克 PC 客户端 UA（接口请求用） */
    const val QUARK_CLIENT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.12-a038f7b798 Safari/537.36 Channel/pckk_other_ch"

    /** 夸克网页登录用的 PC 浏览器 UA */
    const val QUARK_LOGIN_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/130.0.0.0 Safari/537.36 QuarkPC/6.0.8.649"

    /** 夸克网页登录地址 */
    const val QUARK_LOGIN_URL = "https://pan.quark.cn/?fr=pc&platform=pc"

    /** UC 登录态接口 UA */
    const val UC_CLIENT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Safari/537.36"

    /** UC 游客链路 UA（游客取链风控更严，需要客户端 UA） */
    const val UC_GUEST_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "uc-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.4-b478491100 Safari/537.36 Channel/pckk_other_ch"

    private const val UC_GUEST_SEC_CH_UA = "\"Not=A?Brand\";v=\"99\", \"Chromium\";v=\"100\", \"Google Chrome\";v=\"100\""

    /** UC 网页登录地址 */
    const val UC_LOGIN_URL = "https://drive.uc.cn/"

    /** 夸克 / UC 的账号 Cookie 都靠这两个字段判断是否已登录 */
    fun isValidCookie(cookie: String?): Boolean =
        cookie != null && cookie.contains("__pus=") && cookie.contains("__puus=")

    /** 游客态令牌（进程内复用） */
    @Volatile
    private var guestPugs: String = ""

    data class ShareData(
        val stoken: String,
        val title: String,
        val files: List<PanFile>,
        val total: Int,
    )

    /** 取链结果：直链 + 下载该直链时必须带的请求头（Cookie / Referer / User-Agent） */
    data class DownloadLink(
        val url: String,
        val headers: Map<String, String>,
        /** 非空 = 光鸭受限分享转存产生的临时目录 id，下载完成后由下载引擎自动删除 */
        val cleanupFid: String = "",
    )

    private fun host(platform: Platform): String = when (platform) {
        Platform.UC -> "https://pc-api.uc.cn"
        else -> "https://drive-h.quark.cn"
    }

    private fun params(platform: Platform): String = when (platform) {
        Platform.UC -> "pr=UCBrowser&fr=pc"
        else -> "pr=ucpro&fr=pc"
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** 分享页 URL 里的分享 ID */
    fun pwdIdOf(platform: Platform, url: String): String? = when (platform) {
        Platform.QUARK -> Regex("pan\\.quark\\.cn/s/([A-Za-z0-9]+)").find(url)?.groupValues?.get(1)
        Platform.UC -> Regex("drive\\.uc\\.cn/s/([A-Za-z0-9]+)").find(url)?.groupValues?.get(1)
        else -> null
    }

    /** token + 根目录列表 */
    suspend fun resolveShare(platform: Platform, pwdId: String, passcode: String): ShareData =
        withContext(Dispatchers.IO) {
            val url = "${host(platform)}/1/clouddrive/share/sharepage/token?${params(platform)}"
            val body = JSONObject()
                .put("pwd_id", pwdId)
                .put("passcode", passcode)
                .toString()
                .toRequestBody(JSON)
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", Parser.UA)
                .post(body)
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(text) }.getOrElse {
                    throw PanException(g("服务器返回异常（HTTP ${resp.code}）", "Server returned an error (HTTP ${resp.code})"))
                }
                ensureOk(json)
                val data = json.optJSONObject("data") ?: throw PanException(g("返回数据为空", "Empty response data"))
                val stoken = data.optString("stoken")
                val title = data.optString("title").ifBlank { g("分享", "Share") }
                val page = detailPage(platform, pwdId, stoken, "0", 1)
                ShareData(stoken, title, page.first, page.second)
            }
        }

    /** 列目录（自动翻页取全） */
    suspend fun listAll(
        platform: Platform,
        pwdId: String,
        stoken: String,
        pdirFid: String,
    ): Pair<List<PanFile>, Int> = withContext(Dispatchers.IO) {
        val out = ArrayList<PanFile>()
        var total = 0
        var page = 1
        while (page <= 20) {
            val (files, t) = detailPage(platform, pwdId, stoken, pdirFid, page)
            total = t
            out.addAll(files)
            if (files.isEmpty() || out.size >= total) break
            page++
        }
        out to total
    }

    private fun detailPage(
        platform: Platform,
        pwdId: String,
        stoken: String,
        pdirFid: String,
        page: Int,
    ): Pair<List<PanFile>, Int> {
        val url = "${host(platform)}/1/clouddrive/share/sharepage/detail?${params(platform)}" +
            "&pwd_id=${enc(pwdId)}&stoken=${enc(stoken)}&pdir_fid=${enc(pdirFid)}&force=0" +
            "&_page=$page&_size=50&_fetch_banner=0&_fetch_share=1&_fetch_total=1" +
            "&sort=file_type:asc,file_name:asc"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", Parser.UA)
            .build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw PanException(g("服务器返回异常（HTTP ${resp.code}）", "Server returned an error (HTTP ${resp.code})"))
            }
            ensureOk(json)
            val data = json.optJSONObject("data") ?: return emptyList<PanFile>() to 0
            val arr = data.optJSONArray("list") ?: JSONArray()
            val files = ArrayList<PanFile>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                files.add(
                    PanFile(
                        fid = o.optString("fid"),
                        name = o.optString("file_name").ifBlank { g("未命名", "Unnamed") },
                        size = o.optLong("size", 0L),
                        isDir = o.optBoolean("dir", false),
                        fidToken = o.optString("share_fid_token"),
                    )
                )
            }
            val total = data.optJSONObject("metadata")?.optInt("_total", files.size) ?: files.size
            return files to total
        }
    }

    /**
     * 取单个文件的下载直链（file/download，免转存）。
     * - 已登录：带账号 Cookie，不限大小；
     * - 未登录：游客链路，响应下发 __pugs 令牌，随请求头一起交给下载引擎；超过 ~50MB 会被拒（23018）。
     * 返回的 download_url 有时效，拿到后应立刻开始下载。
     */
    suspend fun getDownloadUrl(
        platform: Platform,
        pwdId: String,
        stoken: String,
        file: PanFile,
    ): DownloadLink = withContext(Dispatchers.IO) {
        val accountCookie = SessionStore.cookie(platform)
        val loggedIn = accountCookie != null
        val referer = if (platform == Platform.UC) "https://drive.uc.cn/" else "https://pan.quark.cn/"
        val url = if (platform == Platform.UC) {
            "https://pc-api.uc.cn/1/clouddrive/file/download?entry=ft&fr=pc&pr=UCBrowser"
        } else {
            "https://drive-pc.quark.cn/1/clouddrive/file/download?pr=ucpro&fr=pc&sys=win32&ve=3.23.2"
        }
        val bodyObj = JSONObject()
            .put("fids", JSONArray().put(file.fid))
            .put("fids_token", JSONArray().put(file.fidToken))
            .put("pwd_id", pwdId)
            .put("stoken", stoken)
        if (platform == Platform.QUARK) {
            bodyObj.put("speedup_session", "").put("token", "")
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
        val ua = when {
            loggedIn && platform == Platform.UC -> UC_CLIENT_UA
            platform == Platform.UC -> {
                reqBuilder.header("Sec-Ch-Ua", UC_GUEST_SEC_CH_UA)
                UC_GUEST_UA
            }
            else -> QUARK_CLIENT_UA
        }
        reqBuilder.header("User-Agent", ua)
        if (loggedIn) {
            reqBuilder.header("Cookie", accountCookie)
        } else if (guestPugs.isNotBlank()) {
            reqBuilder.header("Cookie", guestPugs)
        }
        val req = reqBuilder.post(bodyObj.toString().toRequestBody(JSON)).build()

        client.newCall(req).execute().use { resp ->
            // 游客令牌与本次直链同响应绑定，必须先取再读 body
            val respPugs = resp.headers("Set-Cookie").asSequence()
                .map { it.substringBefore(';').trim() }
                .firstOrNull { it.startsWith("__pugs=") && it.length > "__pugs=".length }
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw PanException(g("服务器返回异常（HTTP ${resp.code}），可能触发了风控，请稍后再试", "Server returned an error (HTTP ${resp.code}); risk control may have triggered, please try again later"))
            }
            val code = json.optInt("code")
            val ok = json.optInt("status") == 200 || code == 0
            if (!ok) throw PanException(downloadErrorMessage(platform, code, json.optString("message")))
            val arr = json.optJSONArray("data") ?: throw PanException(g("没有拿到下载地址", "No download URL returned"))
            val first = arr.optJSONObject(0) ?: throw PanException(g("没有拿到下载地址", "No download URL returned"))
            val dl = first.optString("download_url")
            if (!dl.startsWith("http")) throw PanException(g("没有拿到下载地址", "No download URL returned"))

            val usedCookie: String
            if (loggedIn) {
                // 同步服务端下发的 __puus / __pus 续期，保持会话新鲜
                val merged = mergeSessionCookie(accountCookie!!, resp.headers("Set-Cookie"))
                if (merged != accountCookie) SessionStore.setCookie(platform, merged)
                usedCookie = merged
            } else {
                respPugs?.let { guestPugs = it }
                usedCookie = respPugs ?: guestPugs
            }
            DownloadLink(
                url = dl,
                headers = mapOf(
                    "Cookie" to usedCookie,
                    "Referer" to referer,
                    "User-Agent" to ua,
                ).filterValues { it.isNotBlank() },
            )
        }
    }

    /** 把响应 Set-Cookie 里的 __puus / __pus 合并回原 Cookie */
    private fun mergeSessionCookie(original: String, setCookies: List<String>): String {
        if (setCookies.isEmpty()) return original
        val parts = original.split(";").map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        for (sc in setCookies) {
            val kv = sc.substringBefore(';').trim()
            val name = kv.substringBefore('=')
            if (name != "__puus" && name != "__pus") continue
            val idx = parts.indexOfFirst { it.startsWith("$name=") }
            if (idx >= 0) parts[idx] = kv else parts.add(kv)
        }
        return parts.joinToString("; ")
    }

    /** 取链接口的错误码 → 人话 */
    private fun downloadErrorMessage(platform: Platform, code: Int, msg: String): String = when {
        code == 31001 || msg.contains("require login", true) ->
            g("需要登录${platformNamePlain(platform)}账号后才能下载（点上方「去登录」）", "Sign in to your ${platformNamePlain(platform)} account to download (tap Sign in above)")
        code == 23018 ->
            g("这个文件超过未登录下载的大小上限（约 50MB），登录${platformNamePlain(platform)}账号后再试", "This file exceeds the guest download size limit (about 50MB); sign in to ${platformNamePlain(platform)} and try again")
        code == 14001 || code == 41020 ->
            g("分享凭证已失效，请重新解析分享链接", "Share token has expired, please resolve the share link again")
        msg.contains("分享不存在", true) || msg.contains("not exist", true) ->
            g("分享不存在或已失效", "Share does not exist or has expired")
        msg.isNotBlank() -> g("$msg（$code）", "$msg ($code)")
        else -> g("取下载链接失败（$code）", "Failed to get download URL ($code)")
    }

    /** 统一错误文案：把网盘接口的错误码翻成人话 */
    private fun ensureOk(json: JSONObject) {
        val code = json.optInt("code", -1)
        if (code == 0) return
        val msg = json.optString("message")
        throw PanException(
            when {
                code == 31001 || msg.contains("require login", true) ->
                    g("需要登录网盘账号后才能取下载链接（设置 → 网盘账号）", "Sign in to your cloud drive account to get a download URL (Settings → Cloud accounts)")
                msg.contains("分享不存在", true) || msg.contains("not exist", true) ->
                    g("分享不存在或已失效", "Share does not exist or has expired")
                msg.contains("密码", true) || msg.contains("passcode", true) ->
                    g("提取码不正确", "Incorrect passcode")
                msg.isNotBlank() -> g("$msg（$code）", "$msg ($code)")
                else -> g("接口返回错误（$code）", "API returned error ($code)")
            }
        )
    }
}