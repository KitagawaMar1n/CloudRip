package marin.cloudrip.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 百度网盘分享解析 + 下载。
 * - 列目录：有提取码时先 POST /share/verify 换 randsk（sekey）；GET xpan/share?method=list。
 * - 取直链：登录 Cookie（BDUSS + Pan 域 STOKEN）→ 转存到「CloudRip临时转存」→ filemetas dlink → 删除临时转存。
 */
object BaiduApi {

    const val UA_WEB =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    const val UA_NETDISK = "netdisk;12.24.6;piano;android-android;16;JSbridge4.4.0;jointBridge;1.1.0"
    private const val APP_ID = "250528"
    private const val TEMP_DIR = "/CloudRip临时转存"

    private val FORM = "application/x-www-form-urlencoded".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** surl → (share_id, uk)，列表接口返回，转存需要 */
    private val shareMeta = ConcurrentHashMap<String, Pair<String, String>>()
    /** cookie → bdstoken */
    private val bdstokenCache = ConcurrentHashMap<String, String>()

    // ---- Cookie ----

    fun sanitizeCookie(cookie: String?): String {
        if (cookie.isNullOrBlank()) return ""
        val body = cookie.trim().let {
            if (it.startsWith("Cookie:", true)) it.substring("Cookie:".length).trimStart() else it
        }
        val out = linkedMapOf<String, String>()
        for (part in body.split(';', '\r', '\n')) {
            val t = part.trim()
            val eq = t.indexOf('=')
            if (eq <= 0) continue
            val k = t.substring(0, eq).trim()
            val v = t.substring(eq + 1).trim()
            if (k.isEmpty() || v.isEmpty()) continue
            if (v.equals("undefined", true) || v.equals("null", true)) continue
            if (k.any { it.code < 0x20 || it == ' ' } || v.any { it.code < 0x20 || it.code == 0x7f }) continue
            out.putIfAbsent(k, v)
        }
        return out.entries.sortedBy { it.key }.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun cookieValue(cookie: String?, name: String): String? {
        if (cookie.isNullOrBlank()) return null
        return cookie.split(';').asSequence().map { it.trim() }
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')?.takeIf { it.isNotBlank() }
    }

    fun isValidCookie(cookie: String?): Boolean {
        val c = sanitizeCookie(cookie)
        return cookieValue(c, "BDUSS") != null && cookieValue(c, "STOKEN") != null
    }

    private fun errText(errno: Int, msg: String): String = when (errno) {
        -6 -> "百度网盘登录态无效或已被风控（errno -6），请重新登录百度账号后再试"
        105, -9 -> "提取码不正确，请检查后重试"
        62 -> "访问过于频繁，请稍后再试"
        140 -> "分享链接无效或已失效"
        else -> if (msg.isNotBlank()) "$msg（$errno）" else "接口返回错误（$errno）"
    }

    private fun executeJson(req: Request): JSONObject {
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            return runCatching { JSONObject(text) }.getOrElse {
                throw PanException("服务器返回异常（HTTP ${resp.code}）")
            }
        }
    }

    // ---- 账号 ----

    private suspend fun templateVariable(cookie: String, fields: String): JSONObject? = withContext(Dispatchers.IO) {
        val url = "https://pan.baidu.com/api/gettemplatevariable?clienttype=0&app_id=$APP_ID&web=1&fields=" +
            URLEncoder.encode(fields, "UTF-8")
        val req = Request.Builder().url(url).header("Cookie", cookie).header("User-Agent", UA_WEB).get().build()
        runCatching {
            val json = executeJson(req)
            if (json.optInt("errno") != 0) null else json.optJSONObject("result")
        }.getOrNull()
    }

    /** 登录态校验 + 昵称；null = 登录态无效 */
    suspend fun fetchNickname(cookie: String): String? {
        val result = templateVariable(cookie, """["username"]""") ?: return null
        return result.optString("username").trim().takeUnless { it == "null" }.orEmpty()
    }

    private suspend fun bdstokenOf(cookie: String): String {
        bdstokenCache[cookie]?.let { return it }
        val result = templateVariable(cookie, """["bdstoken"]""")
        val token = result?.optString("bdstoken").orEmpty()
        if (token.isNotBlank()) bdstokenCache[cookie] = token
        return token
    }

    // ---- 分享解析 ----

    private fun verify(surl: String, passcode: String, cookie: String): String {
        val req = Request.Builder()
            .url("https://pan.baidu.com/share/verify?surl=$surl")
            .header("User-Agent", UA_WEB)
            .header("Referer", "https://pan.baidu.com/s/$surl")
            .header("Cookie", if (cookie.isNotBlank()) cookie else "PANWEB=1")
            .post("pwd=${URLEncoder.encode(passcode, "UTF-8")}&vcode_str=&vcode=".toRequestBody(FORM))
            .build()
        val json = executeJson(req)
        val errno = json.optInt("errno", -1)
        if (errno != 0) throw PanException(errText(errno, json.optString("err_msg")))
        return json.optString("randsk").takeIf { it.isNotBlank() }
            ?: throw PanException("没有拿到分享提取凭证，请检查提取码")
    }

    private fun listSync(surl: String, sekey: String, dir: String, cookie: String, page: Int): JSONObject {
        val isRoot = dir.isBlank() || dir == "/"
        val root = if (isRoot) "1" else "0"
        val sekeyPart = if (sekey.isNotBlank()) "&sekey=$sekey" else ""
        val url = "https://pan.baidu.com/rest/2.0/xpan/share?method=list" +
            "&shorturl=$surl&page=$page&num=100&root=$root&dir=" +
            URLEncoder.encode(if (isRoot) "/" else dir, "UTF-8") + sekeyPart
        val parts = ArrayList<String>()
        if (cookie.isNotBlank()) parts.add(cookie)
        parts.add("PANWEB=1")
        if (sekey.isNotBlank() && !cookie.contains("BDCLND=")) parts.add("BDCLND=$sekey")
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA_WEB)
            .header("Referer", "https://pan.baidu.com/s/$surl")
            .header("Cookie", parts.joinToString("; "))
            .get()
            .build()
        val json = executeJson(req)
        val errno = json.optInt("errno", -1)
        if (errno != 0) {
            val msg = json.optString("errmsg").ifBlank { json.optString("show_msg") }
            throw PanException(
                when {
                    sekey.isBlank() && errno != -6 ->
                        "该分享可能需要提取码，请把提取码一起粘贴进来；${errText(errno, msg)}"
                    else -> errText(errno, msg)
                }
            )
        }
        val sid = json.optString("share_id")
        val uk = json.optString("uk")
        if (sid.isNotBlank() && uk.isNotBlank()) shareMeta[surl] = sid to uk
        return json
    }

    private fun parseFiles(json: JSONObject): List<PanFile> {
        val arr = json.optJSONArray("list") ?: return emptyList()
        val out = ArrayList<PanFile>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val isDir = o.optString("isdir") == "1"
            val path = o.optString("path")
            out.add(
                PanFile(
                    fid = if (isDir) path else o.optString("fs_id"),
                    name = o.optString("server_filename").ifBlank { "未命名" },
                    size = o.optLong("size", 0L),
                    isDir = isDir,
                    fidToken = "",
                )
            )
        }
        return out
    }

    suspend fun resolve(surl: String, passcode: String, cookie: String): PanApi.ShareData = withContext(Dispatchers.IO) {
        val c = sanitizeCookie(cookie)
        val sekey = if (passcode.isNotBlank()) verify(surl, passcode, c) else ""
        val json = listSync(surl, sekey, "/", c, 1)
        val files = parseFiles(json)
        PanApi.ShareData(
            stoken = sekey,
            title = json.optString("title").ifBlank { "百度网盘分享" },
            files = files,
            total = files.size,
        )
    }

    suspend fun listDir(surl: String, sekey: String, dir: String, cookie: String): Pair<List<PanFile>, Int> =
        withContext(Dispatchers.IO) {
            val c = sanitizeCookie(cookie)
            val out = ArrayList<PanFile>()
            for (page in 1..20) {
                val json = listSync(surl, sekey, dir, c, page)
                val files = parseFiles(json)
                out.addAll(files)
                if (files.size < 100) break
            }
            out to out.size
        }

    // ---- 取直链：转存 → filemetas dlink → 清理 ----

    private fun createDir(path: String, cookie: String, bdstoken: String): Boolean {
        val body = "path=${URLEncoder.encode(path, "UTF-8")}&isdir=1&size&block_list=%5B%5D&method=post&dataType=json"
        val req = Request.Builder()
            .url("https://pan.baidu.com/api/create?a=commit&channel=chunlei&web=1&app_id=$APP_ID&clienttype=0&bdstoken=$bdstoken")
            .header("Cookie", cookie)
            .header("User-Agent", UA_NETDISK)
            .header("Referer", "https://yun.baidu.com/disk/main")
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .post(body.toRequestBody(FORM))
            .build()
        return runCatching { executeJson(req).optInt("errno") == 0 }.getOrDefault(false)
    }

    private fun transfer(
        surl: String,
        shareId: String,
        uk: String,
        sekey: String,
        fsId: String,
        toDir: String,
        cookie: String,
        bdstoken: String,
    ): Pair<String, String> {
        val url = "https://pan.baidu.com/share/transfer?shareid=$shareId&from=$uk" +
            "&channel=chunlei&sekey=$sekey&ondup=newcopy&web=1&app_id=$APP_ID&bdstoken=$bdstoken&clienttype=0"
        val body = "fsidlist=%5B%22$fsId%22%5D&path=${URLEncoder.encode(toDir, "UTF-8")}"
        val authCookie = if (cookie.contains("BDCLND=")) cookie else "$cookie; BDCLND=$sekey"
        val req = Request.Builder()
            .url(url)
            .header("Cookie", authCookie)
            .header("User-Agent", UA_WEB)
            .header("Origin", "https://pan.baidu.com")
            .header("Referer", "https://pan.baidu.com/s/$surl")
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .post(body.toRequestBody(FORM))
            .build()
        val json = executeJson(req)
        val errno = json.optInt("errno", -1)
        if (errno != 0) {
            throw PanException(
                when {
                    errno == 12 || errno == 200252 || json.optString("show_msg").contains("空间") ->
                        "百度网盘空间不足，无法转存取链"
                    else -> "转存失败：${json.optString("show_msg").ifBlank { errText(errno, json.optString("errmsg")) }}"
                }
            )
        }
        val first = json.optJSONObject("extra")?.optJSONArray("list")?.optJSONObject(0)
        val newFsId = first?.optString("to_fs_id").orEmpty()
        val newPath = first?.optString("to").orEmpty()
        if (newFsId.isBlank()) throw PanException("转存成功但没有拿到文件信息")
        return newFsId to newPath.ifBlank { "$toDir/" }
    }

    private fun fileMetasDlink(fsId: String, cookie: String, bdstoken: String): String {
        val fsids = URLEncoder.encode("""["$fsId"]""", "UTF-8")
        val url = "https://pan.baidu.com/api/filemetas?dlink=1&fsids=$fsids&bdstoken=$bdstoken&clienttype=0&app_id=$APP_ID&web=1"
        val req = Request.Builder().url(url).header("Cookie", cookie).header("User-Agent", UA_WEB).get().build()
        val json = executeJson(req)
        val errno = json.optInt("errno", -1)
        if (errno != 0) throw PanException("取下载地址失败：${errText(errno, json.optString("errmsg"))}")
        return json.optJSONArray("info")?.optJSONObject(0)?.optString("dlink").orEmpty()
            .takeIf { it.isNotBlank() } ?: throw PanException("没有拿到下载地址")
    }

    private fun deleteFile(path: String, cookie: String, bdstoken: String) {
        val body = "filelist=${URLEncoder.encode("""["$path"]""", "UTF-8")}"
        val req = Request.Builder()
            .url("https://pan.baidu.com/api/filemanager?async=2&onnest=fail&opera=delete&bdstoken=$bdstoken&newVerify=1&clienttype=0&app_id=$APP_ID&web=1")
            .header("Cookie", cookie)
            .header("User-Agent", UA_NETDISK)
            .header("Referer", "https://yun.baidu.com/disk/main")
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .post(body.toRequestBody(FORM))
            .build()
        runCatching { executeJson(req) }
    }

    suspend fun downloadUrl(surl: String, sekey: String, file: PanFile, cookie: String): PanApi.DownloadLink =
        withContext(Dispatchers.IO) {
            val c = sanitizeCookie(cookie)
            if (!isValidCookie(c)) throw PanException("需要登录百度网盘账号后才能取下载直链（到「账号」页登录）")
            val token = bdstokenOf(c)
            if (token.isBlank()) throw PanException("百度登录态已失效，请重新登录百度账号")
            var meta = shareMeta[surl]
            if (meta == null) {
                listSync(surl, sekey, "/", c, 1)
                meta = shareMeta[surl]
            }
            val (shareId, uk) = meta ?: throw PanException("没有拿到分享信息，请重新解析分享链接")
            // 临时目录：已存在时创建会失败，不影响后面的转存
            createDir(TEMP_DIR, c, token)
            val (newFsId, newPath) = transfer(surl, shareId, uk, sekey, file.fid, TEMP_DIR, c, token)
            try {
                val dlink = fileMetasDlink(newFsId, c, token)
                PanApi.DownloadLink(
                    url = dlink,
                    headers = mapOf(
                        "Cookie" to c,
                        "User-Agent" to UA_NETDISK,
                        "Referer" to "https://pan.baidu.com/",
                    ),
                )
            } finally {
                deleteFile(newPath, c, token)
                deleteFile(TEMP_DIR, c, token)
            }
        }
}