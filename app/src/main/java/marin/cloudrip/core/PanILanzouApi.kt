package marin.cloudrip.core

import kotlinx.coroutines.Dispatchers
import marin.cloudrip.ui.g
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 蓝奏云优享版（ilanzou.com）分享解析（移植自 YunX ILanzouApi，只保留匿名分享：列目录 + 取直链）。
 *
 * - 目录：`apix.ilanzou.com/unproved/share/list`（匿名可用；根目录不传 folderId，子目录传数字 id，页大小 60）；
 * - 取链：`apix.ilanzou.com/unproved/file/redirect`（匿名可用，302 Location 或 JSON url）；
 * - 查询参数里的 `timestamp` / `auth` / `downloadId` 都是 AES-ECB-PKCS5 加密后的 hex（key 见 [AES_KEY]）；
 * - 请求必须带齐 Chrome client hints 头，否则站点 WAF 会对 share/list 返回空列表。
 */
private val JSON = "application/json; charset=utf-8".toMediaType()

data class ILanzouAccount(val userId: String, val nick: String, val used: Long, val total: Long, val account: String = "")

object PanILanzouApi {

    private const val API_BASE = "https://apis.ilanzou.com"
    private const val WEB_SITE = "https://www.ilanzou.com"
    const val DOWNLOAD_REFERER = "$WEB_SITE/"
    const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val DEV_TYPE = "6"
    private const val DEV_MODEL = "chrome"
    private const val SHARE_DEV_MODEL = "Chrome"
    private const val DEV_VERSION = "125"
    private const val PAGE_SIZE = 60
    private const val GET_UUID = "$API_BASE/unproved/getUuid"
    private const val SHARE_API_BASE = "https://apix.ilanzou.com"
    private const val SHARE_LIST = "$SHARE_API_BASE/unproved/share/list"
    private const val SHARE_REDIRECT = "$SHARE_API_BASE/unproved/file/redirect"
    private const val AES_KEY = "lanZouY-disk-app"
    private const val LOGIN = "$API_BASE/unproved/login"
    private const val ACCOUNT_MAP = "$API_BASE/proved/user/account/map"
    private const val FILE_LIST = "$API_BASE/proved/record/file/list"
    private const val FOLDER_SAVE = "$API_BASE/proved/file/folder/save"
    private const val FOLDER_EDIT = "$API_BASE/proved/file/folder/edit"
    private const val FILE_EDIT = "$API_BASE/proved/file/edit"
    private const val FILE_DELETE = "$API_BASE/proved/file/delete"
    private const val FILE_REDIRECT = "$API_BASE/unproved/file/redirect"
    private const val ROOT_FOLDER_ID = "0"
    private const val UPLOAD_TOKEN = "$API_BASE/proved/7n/getUpToken"
    private const val UPLOAD_RESULT = "$API_BASE/unproved/7n/results"
    private const val QINIU_UPLOAD = "https://upload.qiniup.com"
    private const val QINIU_BUCKET = "wpanstore-lanzou"

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    @Volatile
    private var cachedUuid: String? = null

    /** 分享 id：`https://www.ilanzou.com/s/<id>` */
    fun shareIdOf(url: String): String? =
        Regex("""ilanzou\.(?:com|net|org|cn)/s/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.getOrNull(1)

    suspend fun resolveShare(shareId: String): PanApi.ShareData {
        val id = ensureUuid()
        val files = shareList(shareId, null, id)
        return PanApi.ShareData(
            stoken = shareId,
            title = g("蓝奏优享分享", "Lanzou Pro share"),
            files = files,
            total = files.size,
        )
    }

    suspend fun listAll(shareId: String, dirFid: String): Pair<List<PanFile>, Int> {
        val folderId = when {
            dirFid.isBlank() -> null
            dirFid.startsWith("d:") -> dirFid.removePrefix("d:").takeIf { it.isNotBlank() }
            dirFid == "0" -> null
            else -> dirFid
        }
        val files = shareList(shareId, folderId, ensureUuid())
        return files to files.size
    }

    suspend fun downloadUrl(shareId: String, file: PanFile): String {
        val fileId = file.fid.removePrefix("f:")
        return shareDownload(shareId, fileId, ensureUuid(), file.name)
    }

    /** 分享 id 对应的文件名 → 取链 */
    private suspend fun shareList(shareId: String, folderId: String?, uuid: String): List<PanFile> =
        withContext(Dispatchers.IO) {
            val all = mutableListOf<PanFile>()
            val seen = mutableSetOf<String>()
            var page = 1
            while (page <= 1000) {
                val params = mutableListOf<Pair<String, String>>()
                if (!folderId.isNullOrBlank()) params += "folderId" to folderId
                params += "offset" to page.toString()
                params += "limit" to PAGE_SIZE.toString()
                val url = shareUrl(SHARE_LIST, uuid, shareId, params)
                val json = execShare(Request.Builder().url(url).headers(commonHeaders()).get().build())
                val list = json.optJSONArray("list") ?: break
                if (list.length() == 0) break
                var added = 0
                for (i in 0 until list.length()) {
                    val item = list.optJSONObject(i) ?: continue
                    val file = parseItem(item)
                    if (file != null && seen.add(file.fid)) {
                        all.add(file)
                        added++
                    }
                }
                if (added == 0) break
                val totalPage = json.optInt("totalPage", 0)
                if (totalPage > 0 && page >= totalPage) break
                if (totalPage <= 0 && list.length() < PAGE_SIZE) break
                page++
            }
            all
        }

    private suspend fun shareDownload(shareId: String, fileId: String, uuid: String, fileName: String): String =
        withContext(Dispatchers.IO) {
            val ts = System.currentTimeMillis()
            val params = listOf(
                "downloadId" to aesHex("$fileId|"), // 未登录用户 userId 传空串
                "enable" to "1",
                "devType" to DEV_TYPE,
                "uuid" to uuid,
                "timestamp" to aesHex(ts.toString()),
                "auth" to aesHex("$fileId|$ts"),
                "shareId" to shareId,
            )
            val query = params.joinToString("&") { (k, v) -> "$k=${encodeToken(v)}" }
            val url = "$SHARE_REDIRECT?$query"
            client.newCall(Request.Builder().url(url).headers(commonHeaders()).get().build()).execute().use { resp ->
                val location = resp.header("Location")
                if (resp.code in 300..399 && !location.isNullOrBlank()) {
                    val resolved = runCatching {
                        URI(SHARE_API_BASE).resolve(location).toString()
                    }.getOrDefault(location)
                    return@withContext resolved
                }
                val body = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(body) }.getOrNull()
                    ?: throw IllegalStateException(g("蓝奏优享没有返回下载地址", "Lanzou Pro returned no download URL"))
                val link = firstNonBlank(json.optString("url"), json.optJSONObject("data")?.optString("url").orEmpty())
                if (link.isBlank()) {
                    throw IllegalStateException(
                        firstNonBlank(json.optString("msg"), g("蓝奏优享没有返回下载地址（可能需要登录或权限不足）", "Lanzou Pro returned no download URL (login or higher permission may be required)")) +
                            if (fileName.isNotBlank()) g("：$fileName", ": $fileName") else ""
                    )
                }
                link
            }
        }

    // ---------- 账号登录（原生表单用） ----------

    /** 账号密码登录：返回 appToken（失败抛业务 msg） */
    suspend fun login(loginName: String, loginPwd: String): String = withContext(Dispatchers.IO) {
        val name = loginName.trim()
        if (name.isEmpty() || loginPwd.isEmpty()) throw IllegalStateException(g("请输入账号和密码", "Please enter account and password"))
        val uuid = ensureUuid()
        val url = buildUrl(LOGIN, uuid, appToken = null, extra = true, params = emptyList())
        val body = JSONObject().put("loginName", name).put("loginPwd", loginPwd).toString()
        val json = execShare(
            Request.Builder().url(url).headers(jsonHeaders()).post(body.toRequestBody(JSON)).build()
        )
        val token = json.optJSONObject("data")?.optString("appToken").orEmpty()
        if (token.length < 16) throw IllegalStateException(g("登录失败：服务器未返回登录令牌", "Login failed: server returned no login token"))
        token
    }

    /** 账号信息：返回 (userId, 昵称, 已用字节, 总字节) */
    suspend fun accountInfo(appToken: String, uuid: String): ILanzouAccount? = withContext(Dispatchers.IO) {
        runCatching {
            val url = buildUrl(ACCOUNT_MAP, uuid, appToken, extra = true, params = emptyList())
            val json = execShare(Request.Builder().url(url).headers(commonHeaders()).get().build())
            val map = json.optJSONObject("map") ?: return@runCatching null
            val userId = firstNonBlank(
                map.optString("userId"),
                map.optInt("userId", 0).takeIf { it != 0 }?.toString().orEmpty(),
            )
            if (userId.isBlank()) return@runCatching null
            val nick = firstNonBlank(map.optString("nickName"), map.optString("nickname"), map.optString("account"))
            val used = map.optLong("usedSize", 0L) * 1024L
            val total = (map.optLong("totalSize", 0L) + map.optLong("vipSize", 0L) + map.optLong("rewardSize", 0L)) * 1024L
            ILanzouAccount(userId, nick, used, total, firstNonBlank(map.optString("account"), nick))
        }.getOrNull()
    }

    // ---------- 个人云盘（云盘页） ----------

    /** 列目录：自动翻页（页大小 60，offset 从 1 开始） */
    suspend fun cloudList(appToken: String, uuid: String, folderId: String): List<PanFile> = withContext(Dispatchers.IO) {
        val all = ArrayList<PanFile>()
        val seen = HashSet<String>()
        var page = 1
        while (page <= 500) {
            val params = listOf(
                "offset" to page.toString(),
                "limit" to PAGE_SIZE.toString(),
                "folderId" to folderId,
                "type" to "0",
            )
            val url = buildUrl(FILE_LIST, uuid, appToken, extra = true, params = params)
            val json = execShare(Request.Builder().url(url).headers(commonHeaders()).get().build())
            val list = json.optJSONArray("list")
            if (list == null || list.length() == 0) break
            var added = 0
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val f = parseItem(item) ?: continue
                if (seen.add(f.fid)) { all.add(f); added++ }
            }
            if (added == 0) break
            val totalPage = json.optInt("totalPage", 0)
            if (totalPage > 0 && page >= totalPage) break
            if (totalPage <= 0 && list.length() < PAGE_SIZE) break
            page++
        }
        all
    }

    /** 新建目录：返回新目录数字 id */
    suspend fun cloudCreateDir(appToken: String, uuid: String, parentId: String, name: String): String =
        withContext(Dispatchers.IO) {
            val url = buildUrl(FOLDER_SAVE, uuid, appToken, extra = true, params = emptyList())
            val body = JSONObject()
                .put("folderDesc", "")
                .put("folderId", parentId.ifBlank { ROOT_FOLDER_ID })
                .put("folderName", name)
                .toString()
            val json = execShare(
                Request.Builder().url(url).headers(jsonHeaders()).post(body.toRequestBody(JSON)).build()
            )
            json.optJSONArray("list")?.optJSONObject(0)?.let {
                firstNonBlank(it.optString("id"), it.optInt("id", 0).toString())
            }.orEmpty().takeIf { it.isNotBlank() && it != "0" }
                ?: throw IllegalStateException(g("蓝奏优享没有返回新文件夹 ID", "Lanzou Pro returned no new folder ID"))
        }

    /** 重命名（文件 f: / 文件夹 d:） */
    suspend fun cloudRename(appToken: String, uuid: String, fid: String, newName: String) = withContext(Dispatchers.IO) {
        if (fid.startsWith("d:")) {
            val url = buildUrl(FOLDER_EDIT, uuid, appToken, extra = true, params = emptyList())
            val body = JSONObject()
                .put("folderDesc", "")
                .put("folderId", fid.removePrefix("d:"))
                .put("folderName", newName)
                .toString()
            execShare(Request.Builder().url(url).headers(jsonHeaders()).post(body.toRequestBody(JSON)).build())
        } else {
            val url = buildUrl(FILE_EDIT, uuid, appToken, extra = true, params = emptyList())
            val body = JSONObject()
                .put("fileDesc", "")
                .put("fileId", fid.removePrefix("f:"))
                .put("fileName", newName)
                .toString()
            execShare(Request.Builder().url(url).headers(jsonHeaders()).post(body.toRequestBody(JSON)).build())
        }
        Unit
    }

    /** 删除（文件 / 文件夹，status=0） */
    suspend fun cloudDelete(appToken: String, uuid: String, fid: String) = withContext(Dispatchers.IO) {
        val url = buildUrl(FILE_DELETE, uuid, appToken, extra = true, params = emptyList())
        val body = JSONObject()
            .put("folderIds", if (fid.startsWith("d:")) fid.removePrefix("d:") else "")
            .put("fileIds", if (fid.startsWith("f:")) fid.removePrefix("f:") else "")
            .put("status", 0)
            .toString()
        execShare(Request.Builder().url(url).headers(jsonHeaders()).post(body.toRequestBody(JSON)).build())
        Unit
    }

    /** 取个人盘下载直链：302 Location 或 JSON url */
    suspend fun cloudDownload(appToken: String, uuid: String, userId: String, fileId: String): String =
        withContext(Dispatchers.IO) {
            val ts = System.currentTimeMillis()
            val encTs = aesHex(ts.toString())
            val params = listOf(
                "enable" to "1",
                "downloadId" to aesHex("$fileId|$userId"),
                "auth" to aesHex("$fileId|$ts"),
                "timestamp" to encTs,
            )
            val url = buildUrl(FILE_REDIRECT, uuid, appToken, extra = false, params = params, timestamp = encTs)
            val noRedirect = client.newBuilder().followRedirects(false).build()
            noRedirect.newCall(Request.Builder().url(url).headers(commonHeaders()).get().build()).execute().use { resp ->
                val location = resp.header("Location")
                if (resp.code in 300..399 && !location.isNullOrBlank()) {
                    return@withContext runCatching {
                        URI(API_BASE).resolve(location).toString()
                    }.getOrDefault(location)
                }
                val body = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(body) }.getOrNull()
                    ?: throw IllegalStateException(g("蓝奏优享没有返回下载地址", "Lanzou Pro returned no download URL"))
                val code = json.optInt("code", -1)
                val link = firstNonBlank(json.optString("url"), json.optJSONObject("data")?.optString("url").orEmpty())
                if (code != 200 || link.isBlank()) {
                    throw IllegalStateException(firstNonBlank(json.optString("msg"), g("蓝奏优享没有返回下载地址", "Lanzou Pro returned no download URL")))
                }
                link
            }
        }


    // ---------- 上传（七牛） ----------

    private val uploadClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    private class LzFileBody(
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

    private fun md5FileHex(file: java.io.File): String {
        val md = java.security.MessageDigest.getInstance("MD5")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val bytes = md.digest()
        val digits = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = digits[v ushr 4]
            out[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(out)
    }

    /**
     * 上传到蓝奏优享目录，返回 `f:<id>`。
     * `7n/getUpToken` 用整文件 MD5 换七牛凭证（`upToken == "-1"` 即秒传）→
     * ≤8MB 走七牛表单直传，超过走七牛分片（初始化 / 逐片 PUT / 合并）→
     * 轮询 `7n/results` 等异步落库（status=1 才拿到 fileId）。
     */
    suspend fun cloudUpload(appToken: String, uuid: String, folderId: String, file: java.io.File, name: String): String =
        withContext(Dispatchers.IO) {
            val size = file.length()
            if (size <= 0L) throw IllegalStateException(g("蓝奏优享不支持上传空文件", "Lanzou Pro does not support uploading empty files"))
            val md5 = md5FileHex(file)
            val preUrl = buildUrl(UPLOAD_TOKEN, uuid, appToken, extra = true, params = emptyList())
            val preBody = JSONObject()
                .put("fileId", "")
                .put("fileName", name)
                .put("fileSize", maxOf(1L, (size + 1023) / 1024))
                .put("folderId", folderId.ifBlank { ROOT_FOLDER_ID })
                .put("md5", md5)
                .put("type", 1)
            val pre = execShare(
                Request.Builder().url(preUrl).headers(jsonHeaders()).post(preBody.toString().toRequestBody(JSON)).build()
            )
            val upToken = pre.optString("upToken")
            if (upToken.isBlank()) throw IllegalStateException(g("蓝奏优享上传鉴权失败（未返回 upToken）", "Lanzou Pro upload authorization failed (no upToken returned)"))
            if (upToken == "-1") {
                val id = pre.optJSONObject("map")?.optString("fileId").orEmpty()
                if (id.isBlank()) throw IllegalStateException(g("蓝奏优享秒传未返回文件 ID", "Lanzou Pro instant upload returned no file ID"))
                return@withContext "f:$id"
            }
            val account = accountInfo(appToken, uuid)?.account.orEmpty()
            if (account.isBlank()) throw IllegalStateException(g("蓝奏优享账号信息缺少用户名，无法生成上传路径", "Lanzou Pro account info is missing the username; cannot build upload path"))
            val cal = java.util.Calendar.getInstance()
            val key = "disk/${cal.get(java.util.Calendar.YEAR)}/" +
                "%02d".format(cal.get(java.util.Calendar.MONTH) + 1) + "/" +
                "%02d".format(cal.get(java.util.Calendar.DAY_OF_MONTH)) + "/" +
                "$account/${System.currentTimeMillis()}.rar"
            val qiniuHeaders = mapOf(
                "User-Agent" to WEB_UA,
                "Origin" to WEB_SITE,
                "Referer" to DOWNLOAD_REFERER,
            )
            val octet = "application/octet-stream".toMediaType()
            val token: String
            val partSize = 8L * 1024 * 1024
            if (size <= partSize) {
                val multipart = okhttp3.MultipartBody.Builder()
                    .setType(okhttp3.MultipartBody.FORM)
                    .addFormDataPart("token", upToken)
                    .addFormDataPart("key", key)
                    .addFormDataPart("fname", name)
                    .addFormDataPart("file", name, LzFileBody(file, 0L, size, octet))
                    .build()
                val builder = Request.Builder().url(QINIU_UPLOAD).post(multipart)
                qiniuHeaders.forEach { (k, v) -> builder.header(k, v) }
                uploadClient.newCall(builder.build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw IllegalStateException(g("蓝奏优享上传失败（HTTP ${resp.code}）", "Lanzou Pro upload failed (HTTP ${resp.code})"))
                    token = runCatching { JSONObject(body).optString("token") }.getOrDefault("")
                }
            } else {
                val auth = qiniuHeaders + ("Authorization" to "UpToken $upToken")
                val objectKey = android.util.Base64.encodeToString(
                    key.toByteArray(Charsets.UTF_8),
                    android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP,
                )
                val base = "$QINIU_UPLOAD/buckets/$QINIU_BUCKET/objects/$objectKey/uploads"
                val initBuilder = Request.Builder().url(base).post(okhttp3.RequestBody.create(null, ByteArray(0)))
                auth.forEach { (k, v) -> initBuilder.header(k, v) }
                val uploadId: String
                uploadClient.newCall(initBuilder.build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw IllegalStateException(g("蓝奏优享创建分片任务失败（HTTP ${resp.code}）", "Lanzou Pro failed to create multipart upload (HTTP ${resp.code})"))
                    uploadId = runCatching { JSONObject(body).optString("uploadId") }.getOrDefault("")
                }
                if (uploadId.isBlank()) throw IllegalStateException(g("蓝奏优享未返回分片任务 ID", "Lanzou Pro returned no multipart upload ID"))
                val parts = JSONArray()
                var offset = 0L
                while (offset < size) {
                    val stop = minOf(size, offset + partSize)
                    val number = parts.length() + 1
                    val partBuilder = Request.Builder()
                        .url("$base/$uploadId/$number")
                        .put(LzFileBody(file, offset, stop - offset, octet))
                    auth.forEach { (k, v) -> partBuilder.header(k, v) }
                    var etag = ""
                    uploadClient.newCall(partBuilder.build()).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) throw IllegalStateException(g("蓝奏优享分片上传失败（HTTP ${resp.code}）", "Lanzou Pro part upload failed (HTTP ${resp.code})"))
                        etag = runCatching { JSONObject(body).optString("etag") }.getOrDefault("")
                    }
                    if (etag.isBlank()) throw IllegalStateException(g("蓝奏优享分片上传未返回 etag", "Lanzou Pro part upload returned no etag"))
                    parts.put(JSONObject().put("partNumber", number).put("etag", etag))
                    offset = stop
                }
                val commitBody = JSONObject().put("fname", name).put("parts", parts).toString()
                val commitBuilder = Request.Builder()
                    .url("$base/$uploadId")
                    .post(commitBody.toRequestBody("application/json".toMediaType()))
                auth.forEach { (k, v) -> commitBuilder.header(k, v) }
                uploadClient.newCall(commitBuilder.build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw IllegalStateException(g("蓝奏优享合并分片失败（HTTP ${resp.code}）", "Lanzou Pro failed to merge parts (HTTP ${resp.code})"))
                    token = runCatching { JSONObject(body).optString("token") }.getOrDefault("")
                }
            }
            if (token.isBlank()) throw IllegalStateException(g("蓝奏优享上传未返回结果凭证", "Lanzou Pro upload returned no result token"))
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", java.util.Locale.US)
            repeat(30) {
                val url = buildUrl(
                    UPLOAD_RESULT, uuid, appToken = null, extra = true,
                    params = listOf("tokenList" to token, "tokenTime" to fmt.format(java.util.Date())),
                )
                val result = runCatching {
                    execShare(Request.Builder().url(url).headers(commonHeaders()).post("".toRequestBody()).build())
                }.getOrNull()
                val first = result?.optJSONArray("list")?.optJSONObject(0)
                if (first != null && first.optInt("status") == 1) {
                    val id = first.optString("fileId")
                    if (id.isNotBlank()) return@withContext "f:$id"
                }
                delay(1000L)
            }
            throw IllegalStateException(g("蓝奏优享上传后处理超时，请稍后刷新目录查看", "Lanzou Pro upload post-processing timed out; refresh the folder later"))
        }

    private fun jsonHeaders(): okhttp3.Headers =
        commonHeaders().newBuilder().add("Content-Type", "application/json; charset=utf-8").build()

    private fun parseItem(item: JSONObject): PanFile? {
        val fileType = item.optInt("fileType", 0)
        return if (fileType == 2) {
            val fid = firstNonBlank(item.optString("folderId"), item.optInt("folderId", 0).toString())
            if (fid.isBlank() || fid == "0") null
            else PanFile(
                fid = "d:$fid",
                name = item.optString("folderName"),
                size = 0L,
                isDir = true,
                fidToken = "",
            )
        } else {
            val fid = firstNonBlank(item.optString("fileId"), item.optInt("fileId", 0).toString())
            if (fid.isBlank() || fid == "0") null
            else PanFile(
                fid = "f:$fid",
                name = item.optString("fileName"),
                size = item.optLong("fileSize", 0L) * 1024L,
                isDir = false,
                fidToken = "",
            )
        }
    }

    private fun ensureUuid(): String {
        cachedUuid?.let { return it }
        val existing = cachedUuid?.takeIf { isValidUuid(it) }
        if (existing != null) return existing
        val url = buildUrl(GET_UUID, uuid = "", appToken = null, extra = true, params = emptyList())
        val json = runCatching { execShare(Request.Builder().url(url).headers(commonHeaders()).get().build()) }
            .getOrElse { throw IllegalStateException(g("蓝奏优享获取设备标识失败：${it.message}", "Failed to get Lanzou Pro device ID: ${it.message}")) }
        val uuid = json.optString("uuid")
        if (!isValidUuid(uuid)) throw IllegalStateException(g("蓝奏优享获取设备标识失败", "Failed to get Lanzou Pro device ID"))
        cachedUuid = uuid
        return uuid
    }

    /** 当前设备标识（登录页保存凭证时需要） */
    suspend fun currentUuid(): String = withContext(Dispatchers.IO) { ensureUuid() }

    private fun isValidUuid(uuid: String): Boolean = Regex("^[A-Za-z0-9_-]{8,128}$").matches(uuid)

    private fun buildUrl(
        path: String,
        uuid: String,
        appToken: String?,
        extra: Boolean,
        params: List<Pair<String, String>>,
        timestamp: String = aesHex(System.currentTimeMillis().toString()),
    ): String {
        val parts = mutableListOf<Pair<String, String>>()
        parts += "uuid" to uuid
        parts += "devType" to DEV_TYPE
        parts += "devCode" to uuid
        parts += "devModel" to DEV_MODEL
        parts += "devVersion" to DEV_VERSION
        parts += "appVersion" to ""
        parts += "timestamp" to timestamp
        if (!appToken.isNullOrBlank()) parts += "appToken" to appToken
        if (extra) parts += "extra" to "2"
        parts += params
        val query = parts.joinToString("&") { (k, v) -> "$k=${encodeToken(v)}" }
        return "$path?$query"
    }

    private fun shareUrl(
        path: String,
        uuid: String,
        shareId: String,
        params: List<Pair<String, String>>,
    ): String {
        val parts = mutableListOf<Pair<String, String>>()
        parts += "uuid" to uuid
        parts += "devType" to DEV_TYPE
        parts += "devCode" to uuid
        parts += "devModel" to SHARE_DEV_MODEL
        parts += "devVersion" to DEV_VERSION
        parts += "appVersion" to ""
        parts += "timestamp" to aesHex(System.currentTimeMillis().toString())
        parts += "extra" to "2"
        parts += "shareId" to shareId
        parts += params
        val query = parts.joinToString("&") { (k, v) -> "$k=${encodeToken(v)}" }
        return "$path?$query"
    }

    /** appToken 特殊编码：标准 query 编码后把 %3A 还原为冒号 */
    private fun encodeToken(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("%3A", ":")

    private fun commonHeaders(): okhttp3.Headers =
        okhttp3.Headers.Builder()
            .add("User-Agent", WEB_UA)
            .add("Origin", WEB_SITE)
            .add("Referer", DOWNLOAD_REFERER)
            .add("Accept", "application/json, text/plain, */*")
            .add("Accept-Language", "zh-CN,zh;q=0.9")
            .add("sec-ch-ua", "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"")
            .add("sec-ch-ua-mobile", "?0")
            .add("sec-ch-ua-platform", "\"Windows\"")
            .add("sec-fetch-dest", "empty")
            .add("sec-fetch-mode", "cors")
            .add("sec-fetch-site", "same-site")
            .build()

    /** 分享接口执行：非 200 时用服务端 msg（如「分享id不能为空」） */
    private fun execShare(request: Request): JSONObject {
        client.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(body) }.getOrElse {
                throw IllegalStateException(g("蓝奏优享请求失败（HTTP ${resp.code}）", "Lanzou Pro request failed (HTTP ${resp.code})"))
            }
            val code = json.optInt("code", -1)
            if (code != 200) {
                throw IllegalStateException(firstNonBlank(json.optString("msg"), g("蓝奏优享请求失败（$code）", "Lanzou Pro request failed ($code)")))
            }
            return json
        }
    }

    private fun aesHex(plain: String): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        val key = SecretKeySpec(AES_KEY.toByteArray(Charsets.UTF_8), "AES")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val out = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return out.joinToString("") { "%02x".format(it) }
    }

    private fun firstNonBlank(vararg values: String): String =
        values.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()
}