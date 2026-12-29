package marin.cloudrip.core

import marin.cloudrip.ui.g

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/** 蓝奏云分享页解析结果（进程内缓存，供后续列目录/取链复用） */
data class LanzouSharePage(
    val shareUrl: String,
    val baseUrl: String,
    val title: String,
    val isFolder: Boolean,
    val needsPwd: Boolean,
    val fileId: String?,
    val folderLx: String?,
    val folderFid: String?,
    val folderT: String?,
    val folderK: String?,
    val html: String,
    val singleFile: PanFile?,
)

data class LanzouLink(val url: String, val size: Long)

/**
 * 蓝奏云分享解析（移植自 YunX LanzouApi，只保留匿名分享：列目录 + 取直链）。
 *
 * 链路：分享页 HTML → 同源 iframe → 文件夹走 filemoreajax 分页 / 单文件走 ajaxm·ajaxfile 取参数
 * → 拼 `dom/file/<url>` 跳转 → HEAD 探测（acw_sc__v2 人机校验 / 「验证并下载」自动过）→ 直链。
 * 全程匿名，不需要登录。页面可能返回 acw_sc__v2 的 JS 校验页，本地计算 Cookie 后重放。
 */
object LanzouApi {

    const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val DOWN_IP_COOKIE = "down_ip=1"
    private const val MAX_FOLDER_PAGES = 500
    private const val MYDISK_URL = "https://pc.woozooo.com/mydisk.php"
    private const val MYDISK_FILES_URL = "https://pc.woozooo.com/mydisk.php?item=files&action=index"
    private const val DOUPLOAD_URL = "https://pc.woozooo.com/doupload.php"
    private const val ACCOUNTS_URL = "https://accounts.woozooo.com/accounts.php"
    private const val ACCOUNTS_ORIGIN = "https://accounts.woozooo.com"
    private const val LOGIN_REF = "pc.woozooo.com"
    private const val ORIGIN = "https://pc.woozooo.com"
    private const val ROOT_FOLDER_ID = "-1"

    private val HOST_REGEX = Regex(
        """^(?:[a-z0-9-]+\.)*(?:lanzou[a-z0-9-]*|lan[zs]o[ux]|lanzn)\.(?:com|net|org|cn)$""",
        RegexOption.IGNORE_CASE,
    )

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
        .build()
    private val noRedirect: OkHttpClient = client.newBuilder().followRedirects(false).build()

    /** 按 host 记录的 Cookie（acw_sc__v2 / down_ip 等） */
    private val cookieJar = ConcurrentHashMap<String, MutableMap<String, String>>()

    /** 分享页缓存：key = 规范化后的分享 URL（最多保留 8 个，浏览目录与取链共用） */
    private val pageCache = object : LinkedHashMap<String, LanzouSharePage>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LanzouSharePage>?): Boolean = size > 8
    }

    private fun hostOf(url: String): String = runCatching { URI(url).host }.getOrNull().orEmpty()

    private fun setCookie(host: String, name: String, value: String) {
        if (host.isBlank()) return
        cookieJar.getOrPut(host) { ConcurrentHashMap() }[name] = value
    }

    private fun cookieHeader(host: String): String =
        cookieJar[host]?.entries?.joinToString("; ") { "${it.key}=${it.value}" } ?: ""

    private fun mergedCookie(host: String, extra: String?): String = listOfNotNull(
        cookieHeader(host).takeIf { it.isNotEmpty() },
        extra?.takeIf { it.isNotBlank() },
    ).joinToString("; ")

    fun normalizeShareUrl(url: String): String {
        var u = url.trim()
        u = u.replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://")
        u = u.substringBefore('#')
        return u
    }

    private fun isLanzouHost(host: String): Boolean = HOST_REGEX.matches(host)

    private fun cached(url: String): LanzouSharePage? = synchronized(pageCache) { pageCache[url] }

    private fun cache(page: LanzouSharePage) {
        synchronized(pageCache) { pageCache[page.shareUrl] = page }
    }

    // ---------- 对外 ----------

    /** 解析分享页：单文件分享 / 文件夹分享都能识别；需要提取码但没给会直接报错 */
    suspend fun resolveShare(shareUrl: String, pwd: String?): LanzouSharePage = withContext(Dispatchers.IO) {
        val normalized = normalizeShareUrl(shareUrl)
        val html = fetchPageFollowingLanzou(normalized)
        val uri = URI(normalized)
        val origin = "${uri.scheme}://${uri.host}"
        val title = extractTitle(html)
        val needsPwd = html.contains("请输入密码") || html.contains("id=\"pwbox\"") ||
            html.contains("input_password") || html.contains("密码不正确") ||
            html.contains("function down_p(")
        if (needsPwd && pwd.isNullOrBlank()) {
            throw IllegalStateException(g("这个蓝奏分享需要提取码，请把提取码一起粘贴（如：密码：abcd）", "This Lanzou share needs a passcode; paste it together with the link (e.g. 密码：abcd)"))
        }
        val isFolder = html.contains("filemoreajax") || html.contains("class=\"filemore\"") ||
            html.contains("file_more")
        val fileId = Regex("""(?:ajaxm|ajaxfile)\.php\?file=(\d+)""").find(html)?.groupValues?.get(1)
            ?: Regex("""name=["']file["']\s+value=["'](\d+)["']""").find(html)?.groupValues?.get(1)
            ?: Regex("""file=(\d+)""").find(html)?.groupValues?.get(1)
        val shareId = uri.path.trim('/').substringAfterLast('/').ifBlank { uri.path.trim('/') }
        val displaySize = Regex("""(?:文件大小|大小)\s*[:：]\s*([\d.]+)\s*([KMGT]?)(?:i?B)?""", RegexOption.IGNORE_CASE)
            .find(html)?.let { parseDisplaySize("${it.groupValues[1]} ${it.groupValues[2]}") } ?: 0L
        val singleFile = if (!isFolder) {
            PanFile(fid = shareId, name = title.ifBlank { g("蓝奏分享", "Lanzou share") }, size = displaySize, isDir = false, fidToken = "")
        } else null
        val page = LanzouSharePage(
            shareUrl = normalized,
            baseUrl = origin,
            title = title.ifBlank { g("蓝奏分享", "Lanzou share") },
            isFolder = isFolder,
            needsPwd = needsPwd,
            fileId = fileId,
            folderLx = if (isFolder) jsVar(html, "lx") else null,
            folderFid = if (isFolder) (jsVar(html, "fid") ?: uri.path.substringAfterLast('/')) else null,
            folderT = if (isFolder) jsVar(html, "t") else null,
            folderK = if (isFolder) jsVar(html, "k") else null,
            html = html,
            singleFile = singleFile,
        )
        if (isFolder && (page.folderLx == null || page.folderT == null || page.folderK == null)) {
            throw IllegalStateException(g("蓝奏分享页缺少分页参数，可能模板已变", "Lanzou share page missing paging parameters; template may have changed"))
        }
        cache(page)
        page
    }

    /** 列分享目录（蓝奏没有真正的子目录：文件夹分享就是分页文件列表） */
    suspend fun listAll(shareUrl: String, pwd: String?, dirFid: String): Pair<List<PanFile>, Int> =
        withContext(Dispatchers.IO) {
            val page = cached(normalizeShareUrl(shareUrl)) ?: resolveShare(shareUrl, pwd)
            val files = if (page.isFolder) listShareFolder(page, pwd) else listOfNotNull(page.singleFile)
            files to files.size
        }

    /** 取分享文件直链（匿名） */
    suspend fun downloadUrl(shareUrl: String, pwd: String?, file: PanFile): LanzouLink =
        withContext(Dispatchers.IO) {
            val page = cached(normalizeShareUrl(shareUrl)) ?: resolveShare(shareUrl, pwd)
            val target = if (page.isFolder) file else (page.singleFile ?: file)
            getShareDownloadLink(page, target, pwd)
        }

    /** 分享入口（Parser / PanHub）：根目录文件列表 + 标题 */
    suspend fun resolve(shareUrl: String, pwd: String?): PanApi.ShareData {
        val page = resolveShare(shareUrl, pwd)
        val files = if (page.isFolder) listShareFolder(page, pwd) else listOfNotNull(page.singleFile)
        return PanApi.ShareData(stoken = pwd.orEmpty(), title = page.title, files = files, total = files.size)
    }

    // ---------- 文件夹分页 ----------

    /** 文件夹分页（filemoreajax）；zt=4「太频繁」自动退避重试 2 次 */
    // ---------- 个人盘（账号登录 + 云盘页） ----------

    data class LoginParams(val uid: String, val vei: String)

    /** 原生账号密码登录（官网 accounts.woozooo.com），返回可用的登录 Cookie 串 */
    suspend fun login(account: String, password: String): String = withContext(Dispatchers.IO) {
        val name = account.trim()
        if (name.isEmpty() || password.isEmpty()) throw IllegalStateException(g("请输入蓝奏云账号和密码", "Enter your Lanzou Cloud account and password"))
        val jar = ConcurrentHashMap<String, MutableMap<String, String>>()
        val loginClient = client.newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .cookieJar(object : okhttp3.CookieJar {
                override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {
                    cookies.forEach { c ->
                        jar.getOrPut(url.host) { ConcurrentHashMap() }[c.name] = c.value
                    }
                }

                override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> =
                    jar[url.host]?.map { (k, v) ->
                        okhttp3.Cookie.Builder().domain(url.host).path("/").name(k).value(v).build()
                    } ?: emptyList()
            })
            .build()
        val headers = okhttp3.Headers.Builder()
            .add("User-Agent", WEB_UA)
            .add("Origin", ACCOUNTS_ORIGIN)
            .add("Referer", "$ACCOUNTS_ORIGIN/accounts.php?action=login&ref=$LOGIN_REF")
            .add("X-Requested-With", "XMLHttpRequest")
            .add("Accept", "application/json, text/javascript, */*; q=0.01")
            .build()
        fun postLogin(): String {
            val form = FormBody.Builder()
                .add("task", "uselogin")
                .add("username", name)
                .add("password", password)
                .add("ref", LOGIN_REF)
                .build()
            loginClient.newCall(
                Request.Builder().url(ACCOUNTS_URL).headers(headers).post(form).build()
            ).execute().use { return it.body?.string().orEmpty() }
        }
        var body = postLogin()
        var attempt = 0
        while (attempt < 4 && body.contains("arg1=") && !body.contains("\"zt\"")) {
            val arg1 = Regex("""arg1\s*=\s*'([0-9A-Fa-f]{40})'""").find(body)?.groupValues?.getOrNull(1) ?: break
            jar.getOrPut("accounts.woozooo.com") { ConcurrentHashMap() }["acw_sc__v2"] = acwScV2(arg1)
            body = postLogin()
            attempt++
        }
        val json = runCatching { JSONObject(body) }.getOrElse {
            throw IllegalStateException(g("蓝奏云登录失败，请稍后重试", "Lanzou sign-in failed, please try again later"))
        }
        if (json.optString("zt") != "1") {
            throw IllegalStateException(json.optString("msgs").ifBlank { g("账号或密码不正确", "Incorrect account or password") })
        }
        val msgs = json.optString("msgs")
        if (msgs.isNotBlank()) {
            runCatching {
                loginClient.newCall(
                    Request.Builder().url(msgs).headers(
                        okhttp3.Headers.Builder()
                            .add("User-Agent", WEB_UA)
                            .add("Referer", "$ACCOUNTS_ORIGIN/")
                            .build()
                    ).get().build()
                ).execute().use { it.body?.string() }
            }
            runCatching {
                loginClient.newCall(
                    Request.Builder().url(MYDISK_FILES_URL).headers(
                        okhttp3.Headers.Builder()
                            .add("User-Agent", WEB_UA)
                            .add("Referer", MYDISK_URL)
                            .build()
                    ).get().build()
                ).execute().use { it.body?.string() }
            }
        }
        val pc = jar["pc.woozooo.com"].orEmpty()
        val cookie = pc.entries.joinToString("; ") { "${it.key}=${it.value}" }
        if (!cookie.contains("ylogin") || !cookie.contains("phpdisk_info")) {
            throw IllegalStateException(g("蓝奏云登录未拿到有效凭证", "Lanzou sign-in returned no valid credentials"))
        }
        cookie
    }

    /** 从 mydisk.php 提取 uid / vei（后续 doupload 请求必需） */
    suspend fun fetchLoginParams(cookie: String): LoginParams = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(MYDISK_FILES_URL)
            .header("Cookie", cookie)
            .header("User-Agent", WEB_UA)
            .header("Referer", MYDISK_URL)
            .header("Origin", ORIGIN)
            .get()
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException(g("蓝奏云登录态已失效，请重新登录", "Lanzou session expired, please sign in again"))
            val html = resp.body?.string().orEmpty()
            val uid = Regex("""uid['"]?\s*[=:]\s*['"]?(\d{1,20})""").find(html)?.groupValues?.get(1)
            val vei = Regex("""vei['"]?\s*[=:]\s*['"]?([A-Za-z0-9_\-+/=]{1,256})""").find(html)?.groupValues?.get(1)
            if (uid.isNullOrBlank() || vei.isNullOrBlank()) {
                throw IllegalStateException(g("蓝奏云登录态已失效，请重新登录", "Lanzou session expired, please sign in again"))
            }
            LoginParams(uid, vei)
        }
    }

    private fun doupload(
        cookie: String,
        uid: String,
        vei: String,
        fields: List<Pair<String, String>>,
        allowEnd: Boolean = false,
    ): JSONObject {
        val request = Request.Builder()
            .url("$DOUPLOAD_URL?uid=$uid&vei=$vei")
            .header("Cookie", cookie)
            .header("User-Agent", WEB_UA)
            .header("Referer", MYDISK_URL)
            .header("Origin", ORIGIN)
            .header("X-Requested-With", "XMLHttpRequest")
            .post(formBody(fields))
            .build()
        client.newCall(request).execute().use { resp ->
            if (resp.code == 401 || resp.code == 403) throw IllegalStateException(g("蓝奏云登录已失效，请重新登录", "Lanzou login expired, please sign in again"))
            val body = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(body) }.getOrElse {
                throw IllegalStateException(g("蓝奏云操作失败", "Lanzou operation failed"))
            }
            val zt = json.optInt("zt", -1)
            when {
                zt == 1 -> return json
                zt == 2 && allowEnd -> return json
                zt == 4 -> throw IllegalStateException(g("操作过于频繁，请稍后再试", "Too many requests, please try again later"))
                zt == 9 -> throw IllegalStateException(g("蓝奏云登录已失效，请重新登录", "Lanzou login expired, please sign in again"))
                else -> throw IllegalStateException(g("蓝奏云操作失败（zt=$zt）", "Lanzou operation failed (zt=$zt)"))
            }
        }
    }

    /** 列个人盘目录：文件夹 task=47 + 文件 task=5 分页（folderId 根为 "-1"） */
    suspend fun listCloudFiles(cookie: String, uid: String, vei: String, folderId: String): List<PanFile> =
        withContext(Dispatchers.IO) {
            val result = ArrayList<PanFile>()
            val folderJson = doupload(cookie, uid, vei, listOf("task" to "47", "folder_id" to folderId), allowEnd = true)
            folderJson.optJSONArray("text")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val id = firstNonBlank(item.optString("fol_id"), item.optString("id"))
                    if (id.isBlank()) continue
                    result.add(
                        PanFile(
                            fid = "d:$id",
                            name = firstNonBlank(item.optString("name"), item.optString("name_all"), g("未命名文件夹", "Untitled folder")),
                            size = 0L,
                            isDir = true,
                            fidToken = "",
                        )
                    )
                }
            }
            val seen = HashSet<String>()
            var pg = 1
            while (pg <= 500) {
                val json = doupload(
                    cookie, uid, vei,
                    listOf("task" to "5", "folder_id" to folderId, "pg" to pg.toString()),
                    allowEnd = true,
                )
                val arr = json.optJSONArray("text")
                if (arr == null || arr.length() == 0) break
                var added = 0
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    if (id.isBlank() || !seen.add(id)) continue
                    result.add(
                        PanFile(
                            fid = "f:$id",
                            name = firstNonBlank(item.optString("name_all"), item.optString("name"), g("未命名", "Unnamed")),
                            size = parseDisplaySize(item.optString("size")),
                            isDir = false,
                            fidToken = "",
                        )
                    )
                    added++
                }
                if (added == 0) break
                pg++
            }
            result
        }

    suspend fun cloudCreateFolder(cookie: String, uid: String, vei: String, parentId: String, name: String): String =
        withContext(Dispatchers.IO) {
            val json = doupload(
                cookie, uid, vei,
                listOf("task" to "2", "parent_id" to parentId, "folder_name" to name, "folder_description" to ""),
            )
            val text = json.optString("text")
            if (!Regex("""^\d+$""").matches(text)) throw IllegalStateException(g("蓝奏云没有返回新文件夹 ID", "Lanzou returned no new folder ID"))
            text
        }

    suspend fun cloudRename(cookie: String, uid: String, vei: String, fid: String, newName: String) =
        withContext(Dispatchers.IO) {
            if (fid.startsWith("d:")) {
                doupload(
                    cookie, uid, vei,
                    listOf("task" to "4", "folder_id" to fid.removePrefix("d:"), "folder_name" to newName, "folder_description" to ""),
                )
            } else {
                doupload(
                    cookie, uid, vei,
                    listOf("task" to "46", "file_id" to fid.removePrefix("f:"), "file_name" to newName, "type" to "2"),
                )
            }
            Unit
        }

    suspend fun cloudDelete(cookie: String, uid: String, vei: String, fid: String) = withContext(Dispatchers.IO) {
        if (fid.startsWith("d:")) {
            doupload(cookie, uid, vei, listOf("task" to "3", "folder_id" to fid.removePrefix("d:")))
        } else {
            doupload(cookie, uid, vei, listOf("task" to "6", "file_id" to fid.removePrefix("f:")))
        }
        Unit
    }

    /** 个人盘取直链：task=22 生成分享链接 → 走匿名分享链路取直链（YunX 同款组合方案） */
    suspend fun cloudDownload(cookie: String, uid: String, vei: String, fileId: String, fileName: String): String =
        withContext(Dispatchers.IO) {
            val json = doupload(cookie, uid, vei, listOf("task" to "22", "file_id" to fileId))
            val info = json.optJSONObject("info") ?: throw IllegalStateException(g("蓝奏云没有返回分享链接", "Lanzou returned no share link"))
            val raw = firstNonBlank(info.optString("f_id"), info.optString("new_url"))
            val pwd = info.optString("pwd")
            val domain = info.optString("is_newd").trim()
            val base = when {
                domain.isBlank() -> "https://pan.lanzoui.com"
                domain.contains("://") -> domain
                else -> "https://$domain"
            }
            val shareUrl = if (raw.contains("://")) raw else {
                val origin = runCatching { URI(base) }.getOrNull()?.let { "${it.scheme}://${it.host}" } ?: base
                "$origin/${raw.trimStart('/')}"
            }
            val page = resolveShare(shareUrl, pwd)
            val file = page.singleFile ?: PanFile(fid = shareUrl, name = fileName, size = 0L, isDir = false, fidToken = "")
            getShareDownloadLink(page, file, pwd).url
        }

    /** 个人盘上传：html5up.php 单次 multipart POST（无分片/秒传），返回 "f:<id>" */
    suspend fun cloudUpload(
        cookie: String,
        uid: String,
        vei: String,
        folderId: String,
        file: java.io.File,
        name: String,
    ): String = withContext(Dispatchers.IO) {
        val body = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart("task", "1")
            .addFormDataPart("vie", "2")
            .addFormDataPart("ve", "2")
            .addFormDataPart("id", "WU_FILE_0")
            .addFormDataPart("name", name)
            .addFormDataPart("folder_id_bb_n", folderId.ifBlank { ROOT_FOLDER_ID })
            .addFormDataPart(
                "upload_file", name,
                okhttp3.RequestBody.create(
                    "application/octet-stream".toMediaTypeOrNull()!!,
                    file,
                ),
            )
            .build()
        val req = Request.Builder()
            .url("https://pc.woozooo.com/html5up.php?uid=$uid&vei=$vei")
            .header("Cookie", cookie)
            .header("User-Agent", WEB_UA)
            .header("Referer", MYDISK_URL)
            .header("Origin", ORIGIN)
            .post(body)
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code == 401 || resp.code == 403) throw IllegalStateException(g("蓝奏云登录已失效，请重新登录", "Lanzou login expired, please sign in again"))
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException(g("蓝奏云上传失败（HTTP ${resp.code}）", "Lanzou upload failed (HTTP ${resp.code})"))
            val json = runCatching { JSONObject(text) }.getOrElse {
                if (text.trimStart().startsWith("<")) throw IllegalStateException(g("蓝奏云上传前触发人机校验，请稍后重试", "Lanzou upload triggered captcha, please try again later"))
                throw IllegalStateException(g("蓝奏云上传响应异常", "Unexpected Lanzou upload response"))
            }
            val zt = json.optInt("zt", -1)
            if (zt != 1) {
                val info = json.optString("info").replace(Regex("<[^>]*>"), "").trim()
                when (zt) {
                    4 -> throw IllegalStateException(g("操作过于频繁，请稍后再试", "Too many requests, please try again later"))
                    9 -> throw IllegalStateException(g("蓝奏云登录已失效，请重新登录", "Lanzou login expired, please sign in again"))
                    else -> throw IllegalStateException(g("蓝奏云上传失败（zt=$zt）${if (info.isNotBlank()) "：$info" else ""}", "Lanzou upload failed (zt=$zt)${if (info.isNotBlank()) ": $info" else ""}"))
                }
            }
            val id = json.optJSONArray("text")?.optJSONObject(0)?.optString("id").orEmpty()
            if (id.isBlank()) throw IllegalStateException(g("蓝奏云上传成功但未返回文件 ID", "Lanzou upload succeeded but returned no file ID"))
            "f:$id"
        }
    }

    private suspend fun listShareFolder(page: LanzouSharePage, pwd: String?): List<PanFile> {
        val lx = page.folderLx ?: throw IllegalStateException(g("蓝奏分享页缺少分页参数", "Lanzou share page missing paging parameters"))
        val fid = page.folderFid ?: throw IllegalStateException(g("蓝奏分享页缺少分页参数", "Lanzou share page missing paging parameters"))
        val t = page.folderT ?: throw IllegalStateException(g("蓝奏分享页缺少分页参数", "Lanzou share page missing paging parameters"))
        val k = page.folderK ?: throw IllegalStateException(g("蓝奏分享页缺少分页参数", "Lanzou share page missing paging parameters"))
        val all = mutableListOf<PanFile>()
        val seen = mutableSetOf<String>()
        var pg = 1
        var retries = 0
        while (pg <= MAX_FOLDER_PAGES) {
            if (pg > 1 || retries > 0) delay(if (retries > 0) 600L * (retries + 1) else 250L)
            var body: JSONObject? = null
            try {
                body = formPost(
                    url = "${page.baseUrl}/filemoreajax.php",
                    fields = listOf(
                        "lx" to lx, "fid" to fid, "t" to t, "k" to k,
                        "pwd" to pwd.orEmpty(), "pg" to pg.toString(),
                    ),
                    referer = page.shareUrl,
                    origin = page.baseUrl,
                    cookie = null,
                )
            } catch (e: Exception) {
                retries++
                if (retries > 2) throw IllegalStateException(g("蓝奏请求太频繁，请稍后再试", "Too many Lanzou requests, please try again later"))
            }
            val pageBody = body ?: continue
            val zt = pageBody.optInt("zt", 0)
            if (zt == 4) {
                retries++
                if (retries > 2) throw IllegalStateException(g("蓝奏请求太频繁，请稍后再试", "Too many Lanzou requests, please try again later"))
                continue
            }
            retries = 0
            if (zt == 2) return all
            if (zt == 3) throw IllegalStateException(g("蓝奏提取码不正确", "Incorrect Lanzou passcode"))
            if (zt != 1) throw IllegalStateException(g("蓝奏解析失败", "Lanzou resolve failed"))
            val arr = pageBody.optJSONArray("text")
            if (arr == null || arr.length() == 0) break
            var added = 0
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                // 文件夹成员的 id 可能是 `iXXXX?...`（带签名参数）：裸 id 用于去重，
                // 完整地址存进 fidToken（取链时要二次落地成员自己的页面拿 sign）
                val reference = item.optString("id")
                if (reference.isBlank()) continue
                val id = reference.substringBefore('?')
                if (id.isBlank() || !seen.add(id)) continue
                all.add(
                    PanFile(
                        fid = id,
                        name = firstNonBlank(item.optString("name_all"), item.optString("name")),
                        size = parseDisplaySize(item.optString("size")),
                        isDir = false,
                        fidToken = if (reference.contains('?')) "${page.baseUrl}/$reference" else "",
                    )
                )
                added++
            }
            if (added == 0) throw IllegalStateException(g("蓝奏分页返回了重复数据，请稍后重试", "Lanzou paging returned duplicate data, please try again later"))
            pg++
        }
        return all
    }

    // ---------- 取下载直链 ----------

    private suspend fun getShareDownloadLink(page: LanzouSharePage, file: PanFile, pwd: String?): LanzouLink {
        val origin = page.baseUrl
        // 文件夹成员：必须先用成员自己的地址二次落地，再从这个成员页取参数
        val memberUrl = file.fidToken.takeIf { it.isNotBlank() }
        var referer = memberUrl ?: page.shareUrl
        var html = if (memberUrl != null) fetchPageFollowingLanzou(memberUrl) else page.html
        // 同源 iframe 下载页
        val iframeSrc = Regex("""<iframe[^>]+src=["']([^"']+)["']""").find(html)?.groupValues?.get(1)
            ?.let { absolutize(origin, it) }
        if (iframeSrc != null) {
            val iframeUri = runCatching { URI(iframeSrc) }.getOrNull()
            if (iframeUri != null && iframeUri.host.equals(URI(referer).host, ignoreCase = true)) {
                html = fetchPage(iframeSrc, referer, null)
                referer = iframeSrc
            } else if (iframeUri?.host != null) {
                throw IllegalStateException(g("蓝奏下载页地址异常（非蓝奏域名）", "Unexpected Lanzou download page (non-Lanzou domain)"))
            }
        }
        val fileId = page.fileId
            ?: Regex("""(?:ajaxm|ajaxfile)\.php\?file=(\d+)""").find(html)?.groupValues?.get(1)
            ?: Regex("""file=(\d+)""").find(html)?.groupValues?.get(1)
            ?: throw IllegalStateException(g("蓝奏解析失败：页面里没有文件 ID", "Lanzou resolve failed: no file ID in page"))
        val passwordRequired = page.needsPwd || html.contains("function down_p(")
        if (passwordRequired && pwd.isNullOrBlank()) {
            throw IllegalStateException(g("这个蓝奏分享需要提取码，请把提取码一起粘贴", "This Lanzou share needs a passcode; paste it together with the link"))
        }
        val withPwd = passwordRequired && !pwd.isNullOrBlank()
        val ajaxUrl = resolveAjaxUrl(html, origin, fileId, withPwd)
        val downData = dataObjects(html).lastOrNull { it["action"] == "downprocess" && !it["sign"].isNullOrBlank() }
        val sign = downData?.get("sign")
            ?: jsVar(html, "wp_sign")
            ?: jsVar(html, "sign")
            ?: inputValue(html, "sign")
            ?: throw IllegalStateException(g("蓝奏页面缺少下载参数", "Lanzou page missing download parameters"))
        val fields = mutableListOf<Pair<String, String>>()
        fields += "action" to "downprocess"
        fields += "sign" to sign
        if (withPwd) {
            fields += "p" to pwd!!
            fields += "kd" to "1"
        } else {
            val ajaxData = jsVar(html, "ajaxdata") ?: downData?.get("signs") ?: ""
            val key = downData?.get("websignkey")?.takeIf { it.isNotBlank() }
                ?: ajaxData.ifBlank { jsVar(html, "websignkey") ?: inputValue(html, "websignkey") ?: "" }
            if (key.isBlank()) throw IllegalStateException(g("蓝奏页面缺少下载参数", "Lanzou page missing download parameters"))
            if (ajaxData.isNotBlank()) fields += "signs" to ajaxData
            fields += "websignkey" to key
            fields += "websign" to (downData?.get("websign") ?: jsVar(html, "websign") ?: "")
            fields += "kd" to "1"
            fields += "ves" to "1"
        }
        val ajaxJson = formPost(ajaxUrl, fields, referer, origin, null)
        validateAjax(ajaxJson)
        val dom = ajaxJson.optString("dom")
        val rel = ajaxJson.optString("url")
        if (dom.isBlank() || rel.isBlank() || rel.startsWith("/") || rel.contains("://")) {
            throw IllegalStateException(g("蓝奏解析失败：下载节点信息异常", "Lanzou resolve failed: abnormal download node info"))
        }
        val domOrigin = runCatching { URI(dom) }.getOrNull() ?: throw IllegalStateException(g("蓝奏解析失败", "Lanzou resolve failed"))
        val jump = "${domOrigin.scheme}://${domOrigin.host}/file/$rel"
        val (finalUrl, size) = probeAndVerify(jump, origin)
        return LanzouLink(finalUrl, if (size > 0L) size else file.size)
    }

    private suspend fun probeAndVerify(jump: String, shareOrigin: String): Pair<String, Long> =
        withContext(Dispatchers.IO) {
            var url = jump
            setCookie(hostOf(jump), "down_ip", "1")
            val confirmedHosts = mutableSetOf<String>()
            val challenges = mutableSetOf<String>()
            val visited = mutableSetOf<String>()
            repeat(8) {
                val uri = runCatching { URI(url) }.getOrNull() ?: throw IllegalStateException(g("蓝奏下载地址不可用", "Lanzou download URL unavailable"))
                val host = uri.host ?: throw IllegalStateException(g("蓝奏下载地址不可用", "Lanzou download URL unavailable"))
                if (!visited.add(url)) throw IllegalStateException(g("蓝奏下载地址循环跳转", "Lanzou download URL redirect loop"))
                val response = headRequest(url, shareOrigin)
                when {
                    response.code in 300..399 -> {
                        val loc = response.location ?: throw IllegalStateException(g("蓝奏下载地址不可用", "Lanzou download URL unavailable"))
                        url = absolutize("${uri.scheme}://${uri.host}", loc)
                        response.close()
                    }
                    response.code == 200 || response.code == 206 -> {
                        val size = response.size
                        val contentType = response.contentType.orEmpty()
                        val isHtml = contentType.contains("text/html")
                        response.close()
                        if (isHtml) {
                            val body = httpGetText(url, shareOrigin)
                            val challenge = lanzouChallengeCookie(body)
                            if (challenge != null) {
                                if (!challenges.add(host)) throw IllegalStateException(g("蓝奏下载需要人机验证，请稍后再试", "Lanzou download requires captcha, please try again later"))
                                setCookie(host, "acw_sc__v2", challenge)
                                visited.remove(url)
                                return@repeat
                            }
                            if (body.contains("验证并下载")) {
                                if (confirmedHosts.add(host)) {
                                    val verified = submitVerify(url, body, shareOrigin)
                                    if (verified != null) {
                                        url = verified
                                        return@repeat
                                    }
                                }
                                throw IllegalStateException(g("蓝奏下载需要验证并下载，请稍后重试", "Lanzou download requires verification, please try again later"))
                            }
                            throw IllegalStateException(g("蓝奏返回了验证页但没有可提交的任务", "Lanzou returned a verification page but no submit task"))
                        }
                        if (size <= 0) {
                            val fallback = rangeProbe(url, shareOrigin)
                            if (fallback.second > 0) return@withContext url to fallback.second
                        }
                        return@withContext url to size
                    }
                    response.code == 403 || response.code == 404 || response.code == 410 -> {
                        response.close()
                        throw IllegalStateException(g("蓝奏下载链接已失效，请重新解析", "Lanzou download link expired, please resolve again"))
                    }
                    response.code == 429 -> {
                        response.close()
                        throw IllegalStateException(g("蓝奏下载太频繁，请稍后再试", "Too many Lanzou downloads, please try again later"))
                    }
                    else -> {
                        response.close()
                        val fallback = rangeProbe(url, shareOrigin)
                        if (fallback.second > 0) return@withContext url to fallback.second
                        throw IllegalStateException(g("蓝奏下载地址不可用（HTTP ${response.code}）", "Lanzou download URL unavailable (HTTP ${response.code})"))
                    }
                }
            }
            throw IllegalStateException(g("蓝奏下载地址不可用", "Lanzou download URL unavailable"))
        }

    /** 提交「验证并下载」，返回新的直链 URL 或 null */
    private fun submitVerify(nodeUrl: String, html: String, shareOrigin: String): String? {
        val uri = runCatching { URI(nodeUrl) }.getOrNull() ?: return null
        val dataMatch = Regex("""data\s*:\s*\{([^{}]*(?:\{[^{}]*\}[^{}]*)*)\}""", RegexOption.DOT_MATCHES_ALL)
            .findAll(html).map { it.groupValues[1] }
            .firstOrNull { it.contains("'file'") || it.contains("\"file\"") }
        val file = dataMatch?.let { Regex("""['"]?file['"]?\s*:\s*['"]([^'"]+)['"]""").find(it)?.groupValues?.get(1) }
            ?: Regex("""name=["']file["'][^>]*value=["']([^"']+)["']""").find(html)?.groupValues?.get(1)
            ?: return null
        val sign = dataMatch?.let { Regex("""['"]?sign['"]?\s*:\s*['"]([^'"]+)['"]""").find(it)?.groupValues?.get(1) }
            ?: jsVar(html, "sign") ?: inputValue(html, "sign")
            ?: return null
        Thread.sleep(2000)
        val ajaxUrl = runCatching { uri.resolve("ajax.php").toString() }
            .getOrDefault("${uri.scheme}://${uri.host}/ajax.php")
        val json = runCatching {
            formPost(ajaxUrl, listOf("file" to file, "el" to "2", "sign" to sign), nodeUrl, "${uri.scheme}://${uri.host}", null)
        }.getOrNull() ?: throw IllegalStateException(g("蓝奏验证服务不可用，请稍后再试", "Lanzou verification service unavailable, please try again later"))
        val zt = json.optInt("zt", 0)
        val url = json.optString("url")
        if (zt != 1 || url.isBlank()) throw IllegalStateException(url.ifBlank { g("蓝奏下载需要验证并下载", "Lanzou download requires verification") })
        if (url == "?SignError") throw IllegalStateException(g("蓝奏验证已过期，请稍后重试", "Lanzou verification expired, please try again later"))
        return url
    }

    private class HeadResult(
        val code: Int,
        val location: String?,
        val size: Long,
        val contentType: String?,
        private val closeAction: () -> Unit,
    ) {
        fun close() = closeAction.invoke()
    }

    private fun headRequest(url: String, shareOrigin: String): HeadResult {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_UA)
            .header("Referer", "$shareOrigin/")
            .apply {
                val c = mergedCookie(hostOf(url), DOWN_IP_COOKIE)
                if (c.isNotEmpty()) header("Cookie", c)
            }
            .head()
            .build()
        val response = runCatching { noRedirect.newCall(request).execute() }
            .getOrElse { throw IllegalStateException(g("连接蓝奏下载节点失败：${it.message}", "Failed to connect to Lanzou download node: ${it.message}")) }
        val cr = response.header("Content-Range")
        val size = when {
            cr != null -> cr.substringAfterLast('/').toLongOrNull() ?: 0L
            response.code == 200 -> response.header("Content-Length")?.toLongOrNull() ?: 0L
            else -> 0L
        }
        return HeadResult(
            code = response.code,
            location = response.header("Location"),
            size = size,
            contentType = response.header("Content-Type"),
            closeAction = { response.close() },
        )
    }

    private fun rangeProbe(url: String, shareOrigin: String): Pair<String, Long> {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_UA)
            .header("Referer", "$shareOrigin/")
            .apply {
                val c = mergedCookie(hostOf(url), DOWN_IP_COOKIE)
                if (c.isNotEmpty()) header("Cookie", c)
            }
            .header("Range", "bytes=0-8191")
            .get()
            .build()
        noRedirect.newCall(request).execute().use { resp ->
            val cr = resp.header("Content-Range")
            val size = if (cr != null) cr.substringAfterLast('/').toLongOrNull() ?: 0L else 0L
            resp.body?.close()
            return url to size
        }
    }

    private fun httpGetText(url: String, referer: String?): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_UA)
            .apply { if (referer != null) header("Referer", referer) }
            .apply {
                val c = mergedCookie(hostOf(url), DOWN_IP_COOKIE)
                if (c.isNotEmpty()) header("Cookie", c)
            }
            .get()
            .build()
        client.newCall(request).execute().use { resp -> return resp.body?.string().orEmpty() }
    }

    private fun fetchPageFollowingLanzou(url: String): String {
        var current = url
        val challenged = mutableSetOf<String>()
        repeat(8) {
            val host = hostOf(current)
            val request = Request.Builder()
                .url(current)
                .header("User-Agent", WEB_UA)
                .header("Referer", current)
                .apply { val c = cookieHeader(host); if (c.isNotEmpty()) header("Cookie", c) }
                .get()
                .build()
            noRedirect.newCall(request).execute().use { resp ->
                val code = resp.code
                if (code in 300..399) {
                    val loc = resp.header("Location") ?: throw IllegalStateException(g("蓝奏分享页跳转过多", "Too many redirects on Lanzou share page"))
                    val next = absolutize(current, loc)
                    val nextHost = runCatching { URI(next).host }.getOrNull()
                    if (nextHost == null || !isLanzouHost(nextHost)) {
                        throw IllegalStateException(g("蓝奏分享链接无效（跳转到非蓝奏域名）", "Invalid Lanzou share link (redirected to non-Lanzou domain)"))
                    }
                    current = next
                    return@use
                }
                val body = resp.body?.string().orEmpty()
                if (body.length > 2_000_000) throw IllegalStateException(g("蓝奏分享页体积异常", "Abnormal Lanzou share page size"))
                val challenge = lanzouChallengeCookie(body)
                if (challenge != null) {
                    if (!challenged.add(host)) throw IllegalStateException(g("蓝奏分享页需要人机验证，请稍后再试", "Lanzou share page requires captcha, please try again later"))
                    setCookie(host, "acw_sc__v2", challenge)
                    return@use
                }
                if (body.contains("文件已取消") || body.contains("不存在")) {
                    throw IllegalStateException(g("蓝奏分享不存在或已取消", "Lanzou share does not exist or was cancelled"))
                }
                if (body.contains("请求过于频繁") || body.contains("稍后再试")) {
                    throw IllegalStateException(g("蓝奏请求过于频繁，请稍后再试", "Lanzou requests too frequent, please try again later"))
                }
                return body
            }
        }
        throw IllegalStateException(g("蓝奏分享页跳转过多", "Too many redirects on Lanzou share page"))
    }

    private fun fetchPage(url: String, referer: String?, cookie: String?): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_UA)
            .header("Referer", referer ?: url)
            .apply {
                val c = mergedCookie(hostOf(url), cookie)
                if (c.isNotEmpty()) header("Cookie", c)
            }
            .get()
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException(g("蓝奏分享不存在或已取消", "Lanzou share does not exist or was cancelled"))
            return resp.body?.string().orEmpty()
        }
    }

    private fun validateAjax(json: JSONObject) {
        if (json.optInt("zt", 0) == 1) return
        val inf = json.optString("inf")
        when {
            inf.contains("密码") || inf.contains("提取码") -> throw IllegalStateException(g("蓝奏提取码不正确", "Incorrect Lanzou passcode"))
            inf.contains("不存在") || inf.contains("取消") || inf.contains("过期") || inf.contains("删除") ->
                throw IllegalStateException(g("蓝奏分享不存在或已取消", "Lanzou share does not exist or was cancelled"))
            inf.contains("频繁") || inf.contains("次数") || inf.contains("稍后") ->
                throw IllegalStateException(g("蓝奏请求太频繁，请稍后再试", "Too many Lanzou requests, please try again later"))
            else -> throw IllegalStateException(g("蓝奏解析失败", "Lanzou resolve failed") + if (inf.isNotBlank()) "：$inf" else "")
        }
    }

    private fun formPost(
        url: String, fields: List<Pair<String, String>>, referer: String, origin: String, cookie: String?,
    ): JSONObject = formPostRaw(url, fields, referer, origin, cookie).let { body ->
        runCatching { JSONObject(body) }.getOrElse {
            if (body.trimStart().startsWith("<")) throw IllegalStateException(g("蓝奏返回了验证页，请稍后重试", "Lanzou returned a verification page, please try again later"))
            throw IllegalStateException(g("蓝奏解析服务返回异常", "Lanzou resolve service returned an error"))
        }
    }

    private fun formPostRaw(
        url: String, fields: List<Pair<String, String>>, referer: String, origin: String, cookie: String?,
    ): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_UA)
            .header("Referer", referer)
            .header("Origin", origin)
            .header("X-Requested-With", "XMLHttpRequest")
            .apply {
                val c = mergedCookie(hostOf(url), cookie)
                if (c.isNotEmpty()) header("Cookie", c)
            }
            .post(formBody(fields))
            .build()
        noRedirect.newCall(request).execute().use { resp ->
            if (resp.code == 429) throw IllegalStateException(g("蓝奏请求太频繁，请稍后再试", "Too many Lanzou requests, please try again later"))
            val body = resp.body?.string().orEmpty()
            if (body.length > 4_000_000) throw IllegalStateException(g("蓝奏解析服务返回内容过大", "Lanzou resolve service response too large"))
            if (!resp.isSuccessful && body.isBlank()) throw IllegalStateException(g("蓝奏解析服务异常（HTTP ${resp.code}）", "Lanzou resolve service error (HTTP ${resp.code})"))
            return body
        }
    }

    private fun formBody(fields: List<Pair<String, String>>): FormBody {
        val builder = FormBody.Builder()
        fields.forEach { (k, v) -> builder.add(k, v) }
        return builder.build()
    }

    private fun extractTitle(html: String): String {
        Regex("""<title>([^<]*)</title>""").find(html)?.groupValues?.get(1)?.let { t ->
            val clean = t.replace(" - 蓝奏云", "").replace("蓝奏云", "").trim()
            if (clean.isNotBlank() && !clean.contains("密码")) return clean
        }
        Regex("""class=["']n["']>([^<]+)<""").find(html)?.groupValues?.get(1)?.let { return it.trim() }
        Regex("""var\s+filename\s*=\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.get(1)?.let { return it }
        return ""
    }

    /** 读取 JS 字符串变量的最后一个非空赋值（新版页面会先声明空占位再赋真值） */
    internal fun jsVar(html: String, name: String): String? =
        Regex("""(?:(?:var|let|const)\s+)?(?<![A-Za-z0-9_$])$name\s*=\s*['"]([^'"]*)['"]""")
            .findAll(html).map { it.groupValues[1] }.lastOrNull { it.isNotEmpty() }

    /** 页面若是 acw_sc__v2 校验页则返回应设置的 Cookie 值 */
    private fun lanzouChallengeCookie(source: String): String? {
        val arg1 = Regex("""\barg1\s*=\s*'([0-9A-Fa-f]{40})'""").find(source)?.groupValues?.getOrNull(1) ?: return null
        return acwScV2(arg1)
    }

    /** 计算 JS 人机校验 Cookie acw_sc__v2（固定公开变换：按位置重排后与掩码逐字节异或） */
    private fun acwScV2(arg1: String): String {
        val pos = intArrayOf(
            15, 35, 29, 24, 33, 16, 1, 38, 10, 9, 19, 31, 40, 27, 22, 23, 25, 13, 6, 11,
            39, 18, 20, 8, 14, 21, 32, 26, 2, 30, 7, 4, 17, 5, 3, 28, 34, 37, 12, 36,
        )
        val mask = "3000176000856006061501533003690027800375"
        val q = CharArray(pos.size)
        for (x in arg1.indices) {
            for (z in pos.indices) {
                if (pos[z] == x + 1) q[z] = arg1[x]
            }
        }
        val u = String(q)
        return buildString {
            var i = 0
            while (i + 2 <= u.length && i + 2 <= mask.length) {
                val a = u.substring(i, i + 2).toInt(16)
                val b = mask.substring(i, i + 2).toInt(16)
                append("%02x".format(a xor b))
                i += 2
            }
        }
    }

    private fun resolveAjaxUrl(html: String, origin: String, fileId: String, withPwd: Boolean): String {
        val fromScript = Regex(
            """['"]?url['"]?\s*:\s*['"]((?:\./)?[^'"]*ajax(?:m|file)\.php\?file=\d+[^'"]*)['"]"""
        ).find(html)?.groupValues?.get(1)
        val candidate = fromScript?.takeIf { it.isNotBlank() }?.let { absolutize(origin, it) }
            ?: jsVar(html, "domain1")?.takeIf { it.contains("/ajax") }
            ?: jsVar(html, "domain2")?.takeIf { it.contains("/ajax") }
            ?: Regex("""https?://[^'"\s]+/(?:ajaxm|ajaxfile)\.php\?file=\d+""").find(html)?.value
        if (!candidate.isNullOrBlank()) return candidate
        return if (withPwd) "$origin/ajaxfile.php?file=$fileId" else "$origin/ajaxm.php?file=$fileId"
    }

    private fun dataObjects(html: String): List<Map<String, String>> =
        Regex("""\bdata\s*:\s*\{([^{}]*)\}""", RegexOption.DOT_MATCHES_ALL)
            .findAll(html).map { jsProperties(it.groupValues[1], html) }.toList()

    private fun jsProperties(source: String, page: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        Regex(
            """(?:['"]([A-Za-z_][\w]*)['"]|([A-Za-z_][\w]*))\s*:\s*('(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"|[A-Za-z_][\w]*|\d+)"""
        ).findAll(source).forEach { match ->
            val key = match.groupValues[1].ifBlank { match.groupValues[2] }
            val raw = match.groupValues[3]
            val value = when {
                raw.startsWith("'") || raw.startsWith("\"") -> raw.substring(1, raw.length - 1)
                raw.all { it.isDigit() } -> raw
                else -> jsVar(page, raw) ?: return@forEach
            }
            result[key] = value
        }
        return result
    }

    private fun inputValue(html: String, name: String): String? =
        Regex("""<input[^>]*name=["']$name["'][^>]*value=["']([^"']*)["']""").find(html)?.groupValues?.get(1)
            ?: Regex("""<input[^>]*value=["']([^"']*)["'][^>]*name=["']$name["']""").find(html)?.groupValues?.get(1)

    private fun absolutize(base: String, target: String): String {
        if (target.startsWith("http://") || target.startsWith("https://")) return target
        val uri = runCatching { URI(base) }.getOrNull() ?: return target
        val root = "${uri.scheme}://${uri.host}"
        return when {
            target.startsWith("//") -> "${uri.scheme}:$target"
            target.startsWith("/") -> root + target
            target.startsWith("?") -> root + uri.path.orEmpty() + target
            else -> runCatching { URI("$root/").resolve(target).toString() }.getOrDefault("$root/$target")
        }
    }

    private fun parseDisplaySize(text: String): Long {
        val t = text.trim()
        if (t.isEmpty()) return 0L
        val m = Regex("""([\d.]+)\s*([KMGT]?)""", RegexOption.IGNORE_CASE).find(t) ?: return 0L
        val value = m.groupValues[1].toDoubleOrNull() ?: return 0L
        val factor = when (m.groupValues[2].uppercase()) {
            "K" -> 1024L
            "M" -> 1024L * 1024
            "G" -> 1024L * 1024 * 1024
            "T" -> 1024L * 1024 * 1024 * 1024
            else -> 1L
        }
        return (value * factor).toLong()
    }

    private fun firstNonBlank(vararg values: String): String =
        values.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
}