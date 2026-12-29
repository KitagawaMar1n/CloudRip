package marin.cloudrip.core

import marin.cloudrip.ui.g

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** 115 分享列目录结果：文件列表 + 总数 + 分享者 UID（取直链必需）+ 标题 */
data class Pan115SharePage(
    val files: List<PanFile>,
    val total: Int,
    val userId: String,
    val title: String,
)

/** 115 取链结果：直链 + 文件名 + 大小 + 响应头下发的 900 秒 CDN Cookie */
data class Pan115Link(
    val url: String,
    val filename: String,
    val size: Long,
    val cdnCookie: String,
)

/**
 * 115 网盘分享解析（移植自 YunX Pan115Api，只保留「分享浏览 + 取直链」链路）。
 *
 * 关键点：
 * - 接口都在 webapi.115.com，请求头 = 桌面 UA + X-Requested-With + Referer + Cookie；
 * - 分享直链 `share/downurl` 必须带**分享者** user_id（不是自己的 UID），所以根目录探一次后
 *   把「提取码|分享者UID」编码进 stoken 带走；
 * - 网页端直链对大文件拒发（50029），已登录时退回「转存到临时目录 → 电脑端加密接口 downurl 取链 → 立即删掉临时子目录」；
 * - 直链 CDN 同时校验登录 Cookie 与取链响应下发的 900 秒 CDN Cookie，必须拼接后随下载请求发送
 *   （下载请求头由 [PanHub] 统一组装）。
 */
object Pan115Api {

    const val API_BASE = "https://webapi.115.com"
    const val SHARE_HOST = "https://115cdn.com"
    const val REFERER = "https://115.com/"
    const val DOWNLOAD_REFERER = "https://115.com/"
    const val WEB_LOGIN_URL = "https://115.com/"
    const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Safari/537.36"
    const val X_REQUESTED_WITH = "XMLHttpRequest"

    /** 115 客户端版本号兜底值（UA 版本过低会被判 50029，取链前会用版本接口刷新） */
    private const val CLIENT_UA_VERSION_FALLBACK = "36.0.1"
    private const val APP_VERSION_URL = "https://appversion.115.com/1/web/1.0/api/chrome"
    private const val APP_DOWNLOAD_URL = "https://proapi.115.com/app/chrome/downurl"
    private const val SHARE_SNAP_URL = "$API_BASE/share/snap"
    private const val SHARE_DOWNLOAD_URL = "$API_BASE/share/downurl"
    private const val SHARE_RECEIVE_URL = "$API_BASE/share/receive"
    private const val FILES_URL = "$API_BASE/files"
    private const val FILE_ADD_URL = "$API_BASE/files/add"
    private const val FILE_DELETE_URL = "$API_BASE/rb/delete"
    private const val ROOT_CID = "0"
    private const val PAGE_LIMIT = 100
    private const val SHARE_PAGE_LIMIT = 100
    private const val TEMP_DIR_NAME = "CloudRip临时转存"
    private const val TEMP_SUBDIR_PREFIX = "cr_"

    private const val ERRNO_LOGIN_TIMEOUT = 990001
    private const val ERRNO_NEED_CODE = 4100012
    private const val ERRNO_WRONG_CODE = 4100008
    private const val ERRNO_SHARE_GONE = 4100026
    private const val ERRNO_EMPTY_FOLDER = 4100016
    private const val ERRNO_BUSY = 990009
    private const val ERRNO_NEED_CONFIRM = 800007
    private const val ERRNO_WEB_SIZE_LIMIT = 50028
    private const val ERRNO_CLIENT_TOO_OLD = 50029

    /** 登录 Cookie 里需要保留的字段（alist 实测最小可用集 UID/CID/SEID/KID） */
    val COOKIE_KEEP_KEYS = linkedSetOf("UID", "CID", "SEID", "KID", "PHPSESSID", "GST", "USERSESSIONID")

    /** 下载专用客户端 UA（可变：取链前拿最新客户端版本号刷新） */
    @Volatile
    var CLIENT_UA: String = clientUa(CLIENT_UA_VERSION_FALLBACK)
        private set

    @Volatile
    private var clientVersionFetched = false

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    private val formMediaType = "application/x-www-form-urlencoded".toMediaType()
    private val pathAttrRegex = Regex("""[;\s]path=([^;]+)""", RegexOption.IGNORE_CASE)

    // ---------- Cookie / token 工具 ----------

    fun clientUa(version: String): String = "Mozilla/5.0 115Browser/$version"

    private fun applyClientVersion(version: String?) {
        val value = version?.trim().orEmpty()
        if (value.isEmpty() || !value.first().isDigit() || value.length > 16) return
        if (!value.all { it.isDigit() || it == '.' }) return
        if (CLIENT_UA.endsWith("/$value")) return
        CLIENT_UA = clientUa(value)
    }

    fun cookieValue(cookie: String, name: String): String? =
        cookie.split(';').asSequence().map { it.trim() }
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')?.takeIf { it.isNotBlank() }

    fun hasLoginCookie(cookie: String): Boolean = cookieValue(cookie, "UID") != null

    fun isValidCookie(cookie: String?): Boolean {
        if (cookie.isNullOrBlank()) return false
        fun has(name: String) = cookie.split(";").any {
            val pair = it.trim()
            pair.startsWith("$name=") && pair.length > name.length + 1
        }
        return has("UID") && has("SEID")
    }

    fun extractUserId(cookie: String): String? =
        cookieValue(cookie, "UID")?.substringBefore('_')?.takeIf { it.isNotBlank() }

    fun mergeCookies(vararg parts: String): String =
        parts.filter { it.isNotBlank() }.joinToString("; ")

    /** 分享会话 token：`<提取码>|<分享者UID>`（ShareResult.stoken 只有字符串字段，两者只能串一起带） */
    fun encodeToken(receiveCode: String, userId: String): String = "$receiveCode|$userId"

    fun decodeToken(token: String): Pair<String, String> {
        val i = token.indexOf('|')
        if (i < 0) return token to ""
        return token.substring(0, i) to token.substring(i + 1)
    }

    fun shareReferer(shareCode: String, receiveCode: String): String =
        if (receiveCode.isBlank()) "$SHARE_HOST/s/$shareCode"
        else "$SHARE_HOST/s/$shareCode?password=$receiveCode&"

    // ---------- 分享解析 ----------

    /** 分享列目录：`GET /share/snap`（cid=0 为分享根） */
    suspend fun getSharePage(
        shareCode: String,
        receiveCode: String,
        cid: String,
        cookie: String,
        offset: Int = 0,
        limit: Int = SHARE_PAGE_LIMIT,
    ): Pan115SharePage = withContext(Dispatchers.IO) {
        val url = buildString {
            append(SHARE_SNAP_URL)
            append("?share_code=").append(encode(shareCode))
            append("&receive_code=").append(encode(receiveCode))
            append("&offset=").append(offset)
            append("&limit=").append(limit)
            append("&asc=0&cid=").append(encode(cid.ifBlank { ROOT_CID }))
            append("&format=json")
        }
        val json = getJson(url, cookie, shareReferer(shareCode, receiveCode))
        checkState(json, g("获取分享文件列表失败", "Failed to get share file list"))
        val data = json.optJSONObject("data") ?: return@withContext Pan115SharePage(emptyList(), 0, "", "")
        val shareInfo = data.optJSONObject("shareinfo")
        Pan115SharePage(
            files = parseShareFiles(data),
            total = data.optInt("count", 0),
            userId = data.optJSONObject("userinfo")?.optString("user_id").orEmpty(),
            title = shareInfo?.optString("share_title").orEmpty(),
        )
    }

    /** 分享根目录解析（Parser / PanHub 入口） */
    suspend fun resolveShare(shareCode: String, receiveCode: String, cookie: String): PanApi.ShareData {
        val page = getSharePage(shareCode, receiveCode, ROOT_CID, cookie)
        // 目录是平铺的，根下面如果只有文件夹也照常返回；总量按 count
        return PanApi.ShareData(
            stoken = encodeToken(receiveCode, page.userId),
            title = page.title.ifBlank { shareCode },
            files = page.files,
            total = page.total,
        )
    }

    /** 分享某个目录的全部条目（offset 索引分页，自动翻页） */
    suspend fun listAll(shareCode: String, receiveCode: String, cid: String, cookie: String): Pair<List<PanFile>, Int> =
        withContext(Dispatchers.IO) {
            val all = ArrayList<PanFile>()
            var offset = 0
            var total = 0
            var guard = 0
            while (guard++ < 50) {
                val page = getSharePage(shareCode, receiveCode, cid, cookie, offset, SHARE_PAGE_LIMIT)
                total = page.total
                all.addAll(page.files)
                offset += page.files.size
                val done = page.files.isEmpty() ||
                    page.files.size < SHARE_PAGE_LIMIT ||
                    (page.total > 0 && all.size >= page.total)
                if (done) break
            }
            all to total
        }

    /**
     * 取分享文件直链：先走网页端 `share/downurl`（小文件够用）；失败且已登录时退回
     * 「转存到临时目录 → 电脑端加密接口取链 → 立即清理临时子目录」。
     */
    suspend fun downloadShareFile(
        shareCode: String,
        receiveCode: String,
        userId: String,
        file: PanFile,
        cookie: String,
    ): Pan115Link = withContext(Dispatchers.IO) {
        val webResult = runCatching { getShareDownloadLink(shareCode, receiveCode, userId, file, cookie) }
        val webLink = webResult.getOrNull()
        if (webLink != null) return@withContext webLink
        if (!hasLoginCookie(cookie)) {
            throw IllegalStateException(
                webResult.exceptionOrNull()?.message ?: g("取下载直链失败（登录 115 账号后可下载大文件）", "Failed to get direct download link (sign in to 115 to download large files)")
            )
        }
        downloadViaTempTransfer(shareCode, receiveCode, file, cookie)
    }

    /** 网页端分享直链：`GET /share/downurl`（必须用客户端 UA，否则被判 50029） */
    private suspend fun getShareDownloadLink(
        shareCode: String,
        receiveCode: String,
        userId: String,
        file: PanFile,
        cookie: String,
    ): Pan115Link {
        if (userId.isBlank()) throw IllegalStateException(g("115 分享缺少分享者 ID，请重新解析分享链接", "115 share is missing the sharer ID, please resolve the link again"))
        refreshClientVersion()
        val url = buildString {
            append(SHARE_DOWNLOAD_URL)
            append("?dl=1&user_id=").append(encode(userId))
            append("&share_code=").append(encode(shareCode))
            append("&file_id=").append(encode(file.fid))
            if (receiveCode.isNotBlank()) append("&receive_code=").append(encode(receiveCode))
        }
        val (json, cdnCookie) = executeJson(
            baseBuilder(url, cookie, shareReferer(shareCode, receiveCode), CLIENT_UA).get().build()
        )
        checkState(json, g("取下载直链失败", "Failed to get direct download link"))
        val data = json.optJSONObject("data") ?: throw IllegalStateException(g("115 没有返回下载地址", "115 returned no download URL"))
        val fileUrl = data.optString("file_url_302")
            .ifBlank { data.optString("file_url") }
            .ifBlank { data.optJSONObject("url")?.optString("url").orEmpty() }
        if (fileUrl.isBlank()) throw IllegalStateException(g("115 没有返回下载地址", "115 returned no download URL"))
        return Pan115Link(
            url = fileUrl,
            filename = data.optString("fn").ifBlank { file.name },
            size = data.optString("fs").toLongOrNull() ?: file.size,
            cdnCookie = cdnCookie.orEmpty(),
        )
    }

    /**
     * 大文件通道：转存到临时子目录 → 按文件名认领新文件（拿到 pickcode=pc）→
     * 电脑端加密接口取链 → 立即删掉本次临时子目录（避免垃圾留在用户网盘）。
     */
    private suspend fun downloadViaTempTransfer(
        shareCode: String,
        receiveCode: String,
        file: PanFile,
        cookie: String,
    ): Pan115Link {
        val tempRoot = ensureTempRoot(cookie)
        val subName = "$TEMP_SUBDIR_PREFIX${System.nanoTime()}"
        val subCid = createDir(tempRoot, subName, cookie)
            ?: throw IllegalStateException(g("115 创建临时转存目录失败", "Failed to create 115 temp save folder"))
        var keep = false
        try {
            receiveShare(shareCode, receiveCode, file.fid, subCid, cookie)
            val saved = waitNewFile(subCid, file.name, cookie)
                ?: throw IllegalStateException(g("转存成功但没在临时目录里找到文件：${file.name}", "Saved successfully but file not found in temp folder: ${file.name}"))
            val pickCode = saved.fidToken
            if (pickCode.isBlank()) throw IllegalStateException(g("转存的临时文件缺少下载凭证（pickcode）", "Saved temp file is missing its download token (pickcode)"))
            val link = getAppDownloadLink(pickCode, cookie)
                ?: throw IllegalStateException(g("115 电脑端接口没有返回下载地址（文件可能过大或账号受限）", "115 web API returned no download URL (file may be too large or the account is restricted)"))
            return link.copy(
                filename = file.name.ifBlank { link.filename },
                size = if (link.size > 0L) link.size else saved.size,
            )
        } catch (e: Exception) {
            throw e
        } finally {
            if (!keep) runCatching { deleteEntries(listOf(subCid), tempRoot, cookie) }
        }
    }

    /** 确认根目录下有「CloudRip临时转存」目录，返回它的 cid */
    private suspend fun ensureTempRoot(cookie: String): String {
        val page = listFiles(ROOT_CID, cookie, 0, PAGE_LIMIT)
        return page.firstOrNull { it.isDir && it.name == TEMP_DIR_NAME }?.fid
            ?: createDir(ROOT_CID, TEMP_DIR_NAME, cookie)
            ?: throw IllegalStateException(g("115 创建临时转存目录失败（账号未登录或空间不足）", "Failed to create 115 temp save folder (not signed in or out of space)"))
    }

    /** 个人盘列目录：`GET /files`（文件夹的 fid 取 cid，文件的 fid 取 fid，fidToken 存 pickcode=pc） */
    private suspend fun listFiles(cid: String, cookie: String, offset: Int, limit: Int): List<PanFile> {
        val url = buildString {
            append(FILES_URL)
            append("?aid=1&cid=").append(encode(cid.ifBlank { ROOT_CID }))
            append("&o=user_ptime&asc=0&offset=").append(offset)
            append("&show_dir=1&limit=").append(limit)
            append("&snap=0&natsort=1&record_open_time=1&count_folders=1&format=json")
        }
        val json = getJson(url, cookie, REFERER)
        checkState(json, g("115 获取个人盘文件列表失败", "Failed to get 115 personal file list"))
        val arr = json.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<PanFile>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val fid = item.optString("fid")
            val isDir = fid.isBlank()
            val id = if (isDir) item.optString("cid") else fid
            if (id.isBlank()) continue
            out.add(
                PanFile(
                    fid = id,
                    name = item.optString("n"),
                    size = if (isDir) 0L else item.optLong("s"),
                    isDir = isDir,
                    fidToken = item.optString("pc"),
                )
            )
        }
        return out
    }

    private suspend fun waitNewFile(cid: String, name: String, cookie: String): PanFile? {
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        repeat(5) { index ->
            if (index > 0) delay(500)
            val files = runCatching { listFiles(cid, cookie, 0, PAGE_LIMIT) }.getOrNull() ?: return@repeat
            val hit = files.firstOrNull { item ->
                item.name == name || (item.name.startsWith("$base(") &&
                    (if (ext.isEmpty()) item.name.endsWith(")") else item.name.endsWith(".$ext")))
            }
            if (hit != null) return hit
        }
        return null
    }

    private suspend fun createDir(pid: String, name: String, cookie: String): String? {
        val json = postForm(
            FILE_ADD_URL, cookie, REFERER,
            form("pid" to pid.ifBlank { ROOT_CID }, "cname" to name),
        )
        checkState(json, g("创建文件夹失败", "Failed to create folder"))
        return json.optString("cid").ifBlank { json.optJSONObject("data")?.optString("cid").orEmpty() }
            .takeIf { it.isNotBlank() }
    }

    private suspend fun receiveShare(shareCode: String, receiveCode: String, fileId: String, toCid: String, cookie: String) {
        val json = postForm(
            SHARE_RECEIVE_URL, cookie, REFERER,
            form(
                "share_code" to shareCode,
                "receive_code" to receiveCode,
                "file_id" to fileId,
                "cid" to toCid.ifBlank { ROOT_CID },
            ),
        )
        checkState(json, g("115 转存失败（可能是网盘空间不足）", "115 save failed (cloud storage may be full)"))
    }

    private suspend fun deleteEntries(fids: List<String>, pid: String, cookie: String) {
        val ids = fids.filter { it.isNotBlank() }
        if (ids.isEmpty()) return
        val pairs = buildList {
            add("pid" to pid.ifBlank { ROOT_CID })
            ids.forEachIndexed { index, id -> add("fid[$index]" to id) }
            add("ignore_warn" to "1")
        }
        val body = form(*pairs.toTypedArray())
        var json = postForm(FILE_DELETE_URL, cookie, REFERER, body)
        if (errnoOf(json) == ERRNO_NEED_CONFIRM) json = postForm(FILE_DELETE_URL, cookie, REFERER, body)
        // 清理失败不向上抛：临时目录留在回收站也不影响已拿到的直链
        runCatching { checkState(json, g("清理临时目录失败", "Failed to clean up temp folder")) }
    }

    /**
     * 「电脑端」直链：`POST proapi.115.com/app/chrome/downurl?t=<unix秒>`。
     * 请求体 `data=<RSA/XOR 加密的 {"pickcode":…}>`，响应 data 用同一 key 解密出 JSON。
     */
    private suspend fun getAppDownloadLink(pickCode: String, cookie: String): Pan115Link? {
        if (pickCode.isBlank()) return null
        val key = Pan115Crypto.newKey()
        val payload = JSONObject().put("pickcode", pickCode).toString()
        val url = "$APP_DOWNLOAD_URL?t=${System.currentTimeMillis() / 1000}"
        val (json, cdnCookie) = postFormWithCookie(
            url, cookie, DOWNLOAD_REFERER,
            form("data" to Pan115Crypto.encode(payload, key)),
            CLIENT_UA,
        )
        checkState(json, g("取下载直链失败", "Failed to get direct download link"))
        val encrypted = json.optString("data")
        if (encrypted.isBlank()) return null
        val decoded = JSONObject(Pan115Crypto.decode(encrypted, key))
        val info = decoded.keys().asSequence()
            .mapNotNull { decoded.optJSONObject(it) }
            .firstOrNull { it.optJSONObject("url") != null }
            ?: return null
        val fileUrl = info.optJSONObject("url")?.optString("url").orEmpty()
        if (fileUrl.isBlank()) return null
        return Pan115Link(
            url = fileUrl,
            filename = info.optString("file_name"),
            size = info.optString("file_size").toLongOrNull() ?: info.optLong("file_size", -1L),
            cdnCookie = cdnCookie.orEmpty(),
        )
    }

    // ---------- 云盘页（个人盘浏览/配额/下载/重命名/删除/新建） ----------

    /** 云盘页列目录：自动翻页返回该目录全部条目（文件夹 fid=id、token="pickcode|parentCid"） */
    suspend fun cloudList(cid: String, cookie: String): List<CloudFile> = withContext(Dispatchers.IO) {
        val all = ArrayList<CloudFile>()
        val parent = cid.ifBlank { ROOT_CID }
        var offset = 0
        repeat(200) {
            val page = listFiles(parent, cookie, offset, PAGE_LIMIT)
            if (page.isEmpty()) return@withContext all
            for (f in page) {
                all.add(
                    CloudFile(
                        fid = f.fid,
                        name = f.name,
                        size = f.size,
                        isDir = f.isDir,
                        token = "${f.fidToken}|$parent",
                    )
                )
            }
            if (page.size < PAGE_LIMIT) return@withContext all
            offset += page.size
        }
        all
    }

    /** 云盘页空间配额 */
    suspend fun cloudQuota(cookie: String): CloudQuota? = withContext(Dispatchers.IO) {
        runCatching {
            val json = getJson("$API_BASE/files/index_info?count_space_nums=1", cookie, REFERER)
            checkState(json, g("获取 115 空间信息失败", "Failed to get 115 storage info"))
            val space = json.optJSONObject("data")?.optJSONObject("space_info") ?: return@runCatching null
            val total = space.optJSONObject("all_total")?.optLong("size") ?: 0L
            val used = space.optJSONObject("all_use")?.optLong("size") ?: 0L
            if (total <= 0L) null else CloudQuota(used, total)
        }.getOrNull()
    }

    /** 云盘页取下载直链：电脑端加密接口优先，失败退回网页接口（带 CDN Cookie） */
    suspend fun cloudDownload(file: CloudFile, cookie: String): CloudLink = withContext(Dispatchers.IO) {
        val parts = file.token.split("|")
        val pickCode = parts.getOrNull(0).orEmpty()
        if (pickCode.isBlank()) throw CloudDriveException(g("115 文件缺少 pickcode", "115 file is missing pickcode"))
        refreshClientVersion()
        val app = runCatching { getAppDownloadLink(pickCode, cookie) }.getOrNull()
        if (app != null && app.url.isNotBlank()) {
            val extra = if (app.cdnCookie.isNotBlank()) mapOf("Cookie" to mergeCookies(cookie, app.cdnCookie)) else emptyMap()
            return@withContext CloudLink(
                url = app.url,
                fileName = app.filename.ifBlank { file.name },
                size = if (app.size > 0L) app.size else file.size,
                extraHeaders = extra,
            )
        }
        val webUrl = "$API_BASE/files/download?pickcode=${encode(pickCode)}"
        val (json, cdnCookie) = executeJson(
            Request.Builder().url(webUrl)
                .header("Cookie", cookie)
                .header("User-Agent", WEB_UA)
                .header("Referer", REFERER)
                .get().build()
        )
        checkState(json, g("115 取下载直链失败", "Failed to get 115 direct download link"))
        val url = json.optString("data").let { d ->
            if (d.startsWith("http")) d else JSONObject(d).optJSONObject("url")?.optString("url").orEmpty()
        }
        if (url.isBlank()) throw CloudDriveException(g("115 没有返回下载地址", "115 returned no download URL"))
        val extra = if (!cdnCookie.isNullOrBlank()) mapOf("Cookie" to mergeCookies(cookie, cdnCookie)) else emptyMap()
        CloudLink(url = url, fileName = file.name, size = file.size, extraHeaders = extra)
    }

    /** 云盘页新建文件夹 */
    suspend fun cloudCreateFolder(parentCid: String, name: String, cookie: String): String =
        createDir(parentCid.ifBlank { ROOT_CID }, name, cookie)
            ?: throw CloudDriveException(g("115 新建文件夹失败（未返回 cid）", "Failed to create 115 folder (no cid returned)"))

    /** 云盘页重命名 */
    suspend fun cloudRename(file: CloudFile, newName: String, cookie: String) = withContext(Dispatchers.IO) {
        val body = form(
            "fid" to file.fid,
            "file_name" to newName,
            "files_new_name[${file.fid}]" to newName,
        )
        val json = postForm("$API_BASE/files/batch_rename", cookie, REFERER, body)
        checkState(json, g("115 重命名失败", "115 rename failed"))
    }

    /** 云盘页删除（进回收站，errno 800007 再确认一次） */
    suspend fun cloudDelete(file: CloudFile, cookie: String) = withContext(Dispatchers.IO) {
        val parent = file.token.split("|").getOrNull(1).orEmpty().ifBlank { ROOT_CID }
        val body = form("pid" to parent, "fid[0]" to file.fid, "ignore_warn" to "1")
        var json = postForm(FILE_DELETE_URL, cookie, REFERER, body)
        if (errnoOf(json) == ERRNO_NEED_CONFIRM) json = postForm(FILE_DELETE_URL, cookie, REFERER, body)
        checkState(json, g("115 删除失败", "115 delete failed"))
    }

    /** 云盘页上传：sampleinitupload.php 取 OSS 直传策略 → 表单 POST 到 OSS（单次 multipart，无分片/秒传） */
    suspend fun cloudUpload(cookie: String, pid: String, file: java.io.File, name: String): String? =
        withContext(Dispatchers.IO) {
            if (file.length() > 5L * 1024 * 1024 * 1024) throw CloudDriveException(g("115 网页上传单文件不能超过 5GB", "115 web upload supports files up to 5GB"))
            val init = postForm(
                "https://uplb.115.com/3.0/sampleinitupload.php",
                cookie,
                REFERER,
                form(
                    "filename" to name,
                    "filesize" to file.length().toString(),
                    "target" to "U_1_${pid.ifBlank { ROOT_CID }}",
                    "path" to "",
                ),
            )
            if (init.has("state")) checkState(init, g("115 获取上传策略失败", "Failed to get 115 upload policy"))
            val host = init.optString("host")
            val objectKey = init.optString("object")
            val policy = init.optString("policy")
            val accessId = init.optString("accessid")
            val signature = init.optString("signature")
            val callback = init.optString("callback")
            val uri = runCatching { java.net.URI(host) }.getOrNull()
            val hostName = uri?.host.orEmpty()
            if (!hostName.endsWith(".aliyuncs.com")) throw CloudDriveException(g("115 上传服务器地址异常", "Abnormal 115 upload server address"))
            if (objectKey.isBlank() || policy.isBlank() || accessId.isBlank() || signature.isBlank() || callback.isBlank()) {
                throw CloudDriveException(g("115 上传凭证不完整", "Incomplete 115 upload credentials"))
            }
            val body = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart("name", name)
                .addFormDataPart("key", objectKey)
                .addFormDataPart("policy", policy)
                .addFormDataPart("OSSAccessKeyId", accessId)
                .addFormDataPart("success_action_status", "200")
                .addFormDataPart("callback", callback)
                .addFormDataPart("signature", signature)
                .addFormDataPart(
                    "file", name,
                    okhttp3.RequestBody.create(
                        "application/octet-stream".toMediaTypeOrNull()!!,
                        file,
                    ),
                )
                .build()
            val req = Request.Builder()
                .url("https://$hostName${uri?.rawPath.orEmpty()}")
                .header("User-Agent", WEB_UA)
                .post(body)
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw CloudDriveException(g("115 上传失败（HTTP ${resp.code}）", "115 upload failed (HTTP ${resp.code})"))
                val json = runCatching { JSONObject(text) }.getOrNull()
                    ?: throw CloudDriveException(g("115 上传响应异常", "Unexpected 115 upload response"))
                if (json.has("state") && !json.optBoolean("state")) {
                    throw CloudDriveException(json.optString("error").ifBlank { g("115 上传失败", "115 upload failed") })
                }
                json.optJSONObject("data")?.optString("file_id")?.takeIf { it.isNotBlank() }
                    ?: json.optString("file_id").takeIf { it.isNotBlank() }
            }
        }

    // ---------- 内部 ----------

    private suspend fun refreshClientVersion() {
        if (clientVersionFetched) return
        clientVersionFetched = true
        runCatching {
            val json = getJson(APP_VERSION_URL, cookie = "", referer = REFERER)
            val win = json.optJSONObject("data")?.optJSONObject("win") ?: return@runCatching
            applyClientVersion(win.optString("version_code"))
        }
    }

    private fun parseShareFiles(data: JSONObject): List<PanFile> {
        val arr = data.optJSONArray("list") ?: return emptyList()
        val out = ArrayList<PanFile>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val fid = item.optString("fid")
            val isDir = item.optInt("fc", if (fid.isBlank()) 0 else 1) == 0
            val id = if (isDir) item.optString("cid") else fid
            if (id.isBlank()) continue
            out.add(
                PanFile(
                    fid = id,
                    name = item.optString("n"),
                    size = if (isDir) 0L else item.optLong("s"),
                    isDir = isDir,
                    fidToken = "",
                )
            )
        }
        return out
    }

    private fun baseBuilder(url: String, cookie: String, referer: String, userAgent: String = WEB_UA): Request.Builder {
        val b = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "application/json, text/plain, */*")
            .header("X-Requested-With", X_REQUESTED_WITH)
            .header("Referer", referer)
        if (cookie.isNotBlank()) b.header("Cookie", cookie)
        return b
    }

    private suspend fun getJson(url: String, cookie: String, referer: String): JSONObject =
        executeJson(baseBuilder(url, cookie, referer).get().build()).first

    private suspend fun postForm(
        url: String, cookie: String, referer: String, body: String, userAgent: String = WEB_UA,
    ): JSONObject = executeJson(
        baseBuilder(url, cookie, referer, userAgent)
            .header("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
            .post(body.toRequestBody(formMediaType))
            .build()
    ).first

    private suspend fun postFormWithCookie(
        url: String, cookie: String, referer: String, body: String, userAgent: String = WEB_UA,
    ): Pair<JSONObject, String?> = executeJson(
        baseBuilder(url, cookie, referer, userAgent)
            .header("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
            .post(body.toRequestBody(formMediaType))
            .build()
    )

    /** 执行请求：返回响应 JSON 与 Set-Cookie 里 path 绑定的那条 CDN Cookie */
    private suspend fun executeJson(request: Request): Pair<JSONObject, String?> = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            val downloadCookie = downloadCookie(response.headers("Set-Cookie"))
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful && body.isBlank()) {
                throw IllegalStateException(g("请求失败：HTTP ${response.code}", "Request failed: HTTP ${response.code}"))
            }
            val json = runCatching { JSONObject(body) }.getOrElse {
                throw IllegalStateException(g("115 返回异常（HTTP ${response.code}）", "115 returned an error (HTTP ${response.code})"))
            }
            json to downloadCookie
        }
    }

    private fun downloadCookie(headers: List<String>): String? {
        var fallback: String? = null
        for (raw in headers) {
            val pair = raw.substringBefore(';').trim()
            val name = pair.substringBefore('=', "")
            if (name.isBlank() || !pair.contains('=')) continue
            if (name.equals("expires", true) || name.equals("path", true) || name.equals("domain", true)) continue
            if (fallback == null) fallback = pair
            val path = pathAttrRegex.find(raw)?.groupValues?.get(1)?.trim()
            if (!path.isNullOrBlank() && path != "/") return pair
        }
        return fallback
    }

    private fun errnoOf(json: JSONObject): Int = json.optInt("errno", json.optInt("errNo", 0))

    private fun checkState(json: JSONObject, fallback: String) {
        if (json.optBoolean("state", false)) return
        val errno = errnoOf(json)
        val raw = json.optString("error").ifBlank { json.optString("msg") }
        val message = when (errno) {
            ERRNO_LOGIN_TIMEOUT -> g("115 登录已过期，请到「账号」页重新登录", "115 login expired, please sign in again on the Account tab")
            ERRNO_NEED_CODE -> g("这个 115 分享需要访问码，请把提取码一起粘贴（如：访问码：abcd）", "This 115 share needs an access code; paste it together with the link (e.g. 访问码：abcd)")
            ERRNO_WRONG_CODE -> g("115 提取码不正确", "Incorrect 115 passcode")
            ERRNO_SHARE_GONE -> g("115 分享链接不存在或已取消", "115 share link does not exist or was cancelled")
            ERRNO_EMPTY_FOLDER -> g("115 不允许分享空文件夹", "115 does not allow sharing empty folders")
            ERRNO_BUSY -> g("115 上一条操作还没完成，请稍后再试", "The previous 115 operation is still running, please try again later")
            ERRNO_WEB_SIZE_LIMIT -> g("115 网页端不提供大文件直链，请登录 115 账号后再下载", "115 web does not provide direct links for large files; sign in to 115 to download")
            ERRNO_CLIENT_TOO_OLD -> g("115 判定客户端版本过低，请稍后重试，或登录 115 账号后下载", "115 considers this client too old; try again later or sign in to 115 to download")
            else -> raw.ifBlank { fallback }
        }
        val suffix = if (errno != 0 && !message.contains(errno.toString())) "（$errno）" else ""
        throw IllegalStateException(message + suffix)
    }

    private fun form(vararg pairs: Pair<String, String>): String =
        pairs.joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
}