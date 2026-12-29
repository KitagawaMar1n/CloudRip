package marin.cloudrip.core

import marin.cloudrip.ui.g

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 139 云盘（中国移动·移动云盘）个人盘接口：列目录 / 配额 / 取直链 / 新建文件夹 / 重命名 / 删除。
 * 个人盘管理接口在 personal-kd-njs.yun.139.com（明文 JSON + Authorization + mcloud-sign + 渠道头），
 * 移植自 YunX C139Api。
 */
object C139DriveApi {

    private const val CLOUD_BASE = "https://personal-kd-njs.yun.139.com"
    private const val FILE_LIST_URL = "$CLOUD_BASE/hcy/file/list"
    private const val FILE_CREATE_URL = "$CLOUD_BASE/hcy/file/create"
    private const val FILE_UPDATE_URL = "$CLOUD_BASE/hcy/file/update"
    private const val BATCH_TRASH_URL = "$CLOUD_BASE/hcy/recyclebin/batchTrash"
    private const val DOWNLOAD_URL = "$CLOUD_BASE/hcy/file/getDownloadUrl"
    private const val QUOTA_URL = "https://user-njs.yun.139.com/user/disk/quota/detail"
    private const val FILE_UPLOAD_CREATE_URL = "$CLOUD_BASE/hcy/file/create"
    private const val FILE_UPLOAD_URL_URL = "$CLOUD_BASE/hcy/file/getUploadUrl"
    private const val FILE_UPLOAD_COMPLETE_URL = "$CLOUD_BASE/hcy/file/complete"

    private const val YUN_CHANNEL_SOURCE = "10000034"
    private const val MCLOUD_VERSION = "7.17.9"
    private const val MCLOUD_CLIENT = "10701"
    private const val MCLOUD_CHANNEL = "1000101"
    private const val YUN_MODULE_TYPE = "100"
    private const val M4C_SRC = "10002"
    private const val M4C_CALLER = "PC"
    private const val X_DEVICEINFO = "||9|7.17.9|chrome|116.0.0.0|2cdaf7ada9e353c70eba99092e177991||windows 10||zh-CN|||"
    private const val X_CLIENT_INFO = "||9|7.17.9|chrome|116.0.0.0|2cdaf7ada9e353c70eba99092e177991||windows 10||zh-CN|||dW5kZWZpbmVk||"
    private const val PC_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Safari/537.36"

    private val JSON = "application/json;charset=UTF-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    // ---------- 签名 ----------

    private fun md5(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    private fun encodeUriComponent(s: String): String {
        val sb = StringBuilder()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xff
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "-_.!~*'()") {
                sb.append(ch)
            } else {
                sb.append('%').append("%02X".format(c))
            }
        }
        return sb.toString()
    }

    private fun signHeader(plain: String): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        val pool = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val rand = buildString { repeat(16) { append(pool.random()) } }
        val encoded = encodeUriComponent(plain)
        val sorted = encoded.toCharArray().sorted().joinToString("")
        val b64 = Base64.encodeToString(sorted.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val sign = md5(md5(b64) + md5("$ts:$rand")).uppercase()
        return "$ts,$rand,$sign"
    }

    private fun authorizationOf(cookie: String?): String? {
        cookie?.split(";")?.forEach { kv ->
            val t = kv.trim()
            if (t.startsWith("authorization=")) {
                val v = t.substringAfter('=').trim()
                if (v.isNotBlank()) return v
            }
        }
        return null
    }

    private fun accountOf(cookie: String?): String {
        if (cookie.isNullOrBlank()) return ""
        cookie.split(";").forEach { kv ->
            val t = kv.trim()
            if (t.startsWith("ORCHES-I-ACCOUNT-ENCRYPT=")) {
                val v = t.substringAfter('=')
                val decoded = runCatching {
                    String(Base64.decode(v, Base64.DEFAULT), Charsets.UTF_8)
                }.getOrNull()
                if (!decoded.isNullOrBlank()) return decoded
            }
        }
        authorizationOf(cookie)?.let { auth ->
            val acc = runCatching {
                String(Base64.decode(auth.removePrefix("Basic").trim(), Base64.DEFAULT), Charsets.UTF_8)
                    .split(":").getOrNull(1)
            }.getOrNull()
            if (!acc.isNullOrBlank()) return acc
        }
        cookie.split(";").forEach { kv ->
            val t = kv.trim()
            if (t.startsWith("Login_UserNumber=")) {
                val v = t.substringAfter('=').trim()
                if (v.isNotBlank()) return v
            }
        }
        return ""
    }

    private fun authOrThrow(cookie: String?): String =
        authorizationOf(cookie) ?: throw CloudDriveException(g("139 登录态缺少 authorization，请到「账号」页重新登录", "139 login is missing authorization; sign in again on the Account tab"))

    private fun checkCloud(json: JSONObject, fallback: String) {
        val code = json.optString("code")
        if (json.optBoolean("success", true) && (code == "0000" || code == "0")) return
        val msg = json.optString("message").ifBlank { fallback }
        if (code == "04000005" || msg.contains("认证", ignoreCase = false) || msg.contains("登录")) {
            throw CloudDriveException(g("139 云盘登录态已失效，请到「账号」页重新登录", "139 Drive login has expired; sign in again on the Account tab"))
        }
        throw CloudDriveException("$fallback：$msg（$code）")
    }

    private fun cloudPost(
        url: String,
        plainBody: String,
        authorization: String,
        cookie: String? = null,
        needSkey: Boolean = false,
    ): JSONObject {
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", authorization)
            .header("mcloud-sign", signHeader(plainBody))
            .header("x-yun-channel-source", YUN_CHANNEL_SOURCE)
            .header("x-yun-app-channel", YUN_CHANNEL_SOURCE)
            .header("x-huawei-channelSrc", YUN_CHANNEL_SOURCE)
            .header("mcloud-version", MCLOUD_VERSION)
            .header("mcloud-client", MCLOUD_CLIENT)
            .header("mcloud-channel", MCLOUD_CHANNEL)
            .header("mcloud-route", "001")
            .header("x-yun-module-type", YUN_MODULE_TYPE)
            .header("x-yun-api-version", "v1")
            .header("x-yun-svc-type", "1")
            .header("x-SvcType", "1")
            .header("caller", "web")
            .header("x-inner-ntwk", "2")
            .header("CMS-DEVICE", "default")
            .header("x-m4c-src", M4C_SRC)
            .header("x-m4c-caller", M4C_CALLER)
            .header("X-Deviceinfo", X_DEVICEINFO)
            .header("x-yun-client-info", X_CLIENT_INFO)
            .header("INNER-HCY-ROUTER-HTTPS", "1")
            .header("Sec-Fetch-Site", "same-site")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Dest", "empty")
            .header("X-Requested-With", "mark.via")
            .header("Content-Type", "application/json;charset=UTF-8")
            .header("User-Agent", PC_UA)
            .header("Origin", "https://yun.139.com")
            .header("Referer", "https://yun.139.com/")
            .header("Accept", "application/json, text/plain, */*")
        if (cookie != null) {
            builder.header("Cookie", cookie)
            if (needSkey) {
                val skey = cookie.split(";").map { it.trim() }
                    .firstOrNull { it.startsWith("skey=") }?.substringAfter('=')
                if (!skey.isNullOrBlank()) builder.header("mcloud-skey", skey)
            }
        }
        val request = builder.post(plainBody.toRequestBody(JSON)).build()
        client.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            return runCatching { JSONObject(body) }.getOrElse {
                throw CloudDriveException(g("139 接口返回异常（HTTP ${resp.code}）", "139 API returned an error (HTTP ${resp.code})"))
            }
        }
    }

    // ---------- 云盘页 API ----------

    suspend fun list(cookie: String, parentFileId: String): List<CloudFile> = withContext(Dispatchers.IO) {
        val authorization = authOrThrow(cookie)
        val all = ArrayList<CloudFile>()
        val seen = HashSet<String>()
        var cursor: String? = null
        repeat(200) {
            val cursorValue: Any = cursor?.takeIf { it.isNotBlank() && it != "null" } ?: JSONObject.NULL
            val req = JSONObject()
                .put("pageInfo", JSONObject().put("pageSize", 100).put("pageCursor", cursorValue))
                .put("orderBy", "updated_at")
                .put("orderDirection", "DESC")
                .put("parentFileId", parentFileId)
                .put("imageThumbnailStyleList", JSONArray().put("Small").put("Large"))
            val resp = cloudPost(FILE_LIST_URL, req.toString(), authorization)
            checkCloud(resp, g("获取 139 文件列表失败", "Failed to get 139 file list"))
            val data = resp.optJSONObject("data") ?: return@withContext all
            val arr = data.optJSONArray("items")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val fid = item.optString("fileId")
                    if (fid.isBlank() || !seen.add(fid)) continue
                    all.add(
                        CloudFile(
                            fid = fid,
                            name = item.optString("name").ifBlank { g("未命名", "Unnamed") },
                            size = item.optLong("size", 0L),
                            isDir = item.optString("type") == "folder",
                            token = parentFileId,
                        )
                    )
                }
            }
            val next = if (data.isNull("nextPageCursor")) null
            else data.optString("nextPageCursor").takeIf { it.isNotBlank() && it != "null" }
            if (next == null || next == cursor) return@withContext all
            cursor = next
        }
        all
    }

    suspend fun quota(cookie: String): CloudQuota? = withContext(Dispatchers.IO) {
        val authorization = authorizationOf(cookie) ?: return@withContext null
        val account = accountOf(cookie)
        if (account.isBlank()) return@withContext null
        runCatching {
            val req = JSONObject()
                .put("userDomainId", "")
                .put("commonAccountInfo", JSONObject().put("account", account).put("accountType", 1))
            val resp = cloudPost(QUOTA_URL, req.toString(), authorization, cookie, needSkey = true)
            checkCloud(resp, g("获取 139 空间信息失败", "Failed to get 139 storage info"))
            val data = resp.optJSONObject("data") ?: return@runCatching null
            val total = data.optLong("diskSize") * 1024L * 1024L
            val used = data.optJSONArray("quotaList")?.optJSONObject(0)?.optLong("usedSize")?.times(1024L * 1024L)
                ?: run {
                    val free = data.optLong("freeDiskSize")
                    total - free * 1024L * 1024L
                }
            if (total <= 0L) null else CloudQuota(used.coerceAtLeast(0L), total)
        }.getOrNull()
    }

    suspend fun downloadLink(cookie: String, file: CloudFile): CloudLink = withContext(Dispatchers.IO) {
        val authorization = authOrThrow(cookie)
        val req = JSONObject().put("fileId", file.fid)
        val resp = cloudPost(DOWNLOAD_URL, req.toString(), authorization)
        checkCloud(resp, g("获取 139 下载直链失败", "Failed to get 139 direct download link"))
        val data = resp.optJSONObject("data") ?: throw CloudDriveException(g("139 没有返回下载地址", "139 returned no download URL"))
        val url = data.optString("url")
        if (url.isBlank()) throw CloudDriveException(g("139 没有返回下载地址", "139 returned no download URL"))
        CloudLink(
            url = url,
            fileName = data.optString("name").ifBlank { file.name },
            size = data.optLong("size", 0L).takeIf { it > 0L } ?: file.size,
        )
    }

    suspend fun createFolder(cookie: String, parentFileId: String, name: String): String = withContext(Dispatchers.IO) {
        val authorization = authOrThrow(cookie)
        val req = JSONObject()
            .put("parentFileId", parentFileId)
            .put("name", name)
            .put("description", "")
            .put("type", "folder")
            .put("fileRenameMode", "force_rename")
        val resp = cloudPost(FILE_CREATE_URL, req.toString(), authorization)
        checkCloud(resp, g("139 新建文件夹失败", "Failed to create folder on 139"))
        resp.optJSONObject("data")?.optString("fileId")?.takeIf { it.isNotBlank() }
            ?: throw CloudDriveException(g("139 没有返回新文件夹 ID", "139 returned no new folder ID"))
    }

    suspend fun rename(cookie: String, file: CloudFile, newName: String) = withContext(Dispatchers.IO) {
        val authorization = authOrThrow(cookie)
        val req = JSONObject().put("fileId", file.fid).put("name", newName).put("description", "")
        val resp = cloudPost(FILE_UPDATE_URL, req.toString(), authorization)
        checkCloud(resp, g("139 重命名失败", "Failed to rename on 139"))
    }

    /** 上传本地文件到个人盘目录：SHA256 + 100MB 分片 PUT 到预签名地址 → complete；返回新文件 fileId */
    suspend fun upload(cookie: String, parentFileId: String, file: java.io.File, name: String): String =
        withContext(Dispatchers.IO) {
            val authorization = authOrThrow(cookie)
            val size = file.length()
            val md = MessageDigest.getInstance("SHA-256")
            java.io.FileInputStream(file).use { ins ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            val hash = md.digest().joinToString("") { "%02x".format(it) }
            val partSize = 100L * 1024 * 1024
            val count = maxOf(1L, (size + partSize - 1) / partSize)
            if (count > 100L) throw CloudDriveException(g("139 应用内上传暂支持单文件 10GB 以内", "In-app 139 upload supports files up to 10GB"))
            val parts = (0 until count).map { index ->
                JSONObject()
                    .put("partNumber", (index + 1).toInt())
                    .put("partSize", minOf(size - index * partSize, partSize))
                    .put("parallelHashCtx", JSONObject().put("partOffset", index * partSize))
            }
            val createBody = JSONObject()
                .put("contentHash", hash)
                .put("contentHashAlgorithm", "SHA256")
                .put("contentType", "application/octet-stream")
                .put("parallelUpload", false)
                .put("partInfos", JSONArray().apply { parts.forEach { put(it) } })
                .put("size", size)
                .put("parentFileId", parentFileId)
                .put("name", name)
                .put("type", "file")
                .put("fileRenameMode", "auto_rename")
            val created = cloudPost(FILE_UPLOAD_CREATE_URL, createBody.toString(), authorization)
            checkCloud(created, g("139 创建上传任务失败", "Failed to create 139 upload task"))
            val data = created.optJSONObject("data") ?: throw CloudDriveException(g("139 没有返回上传任务", "139 returned no upload task"))
            if (data.optBoolean("exist")) throw CloudDriveException(g("139 已存在同名文件", "A file with the same name already exists on 139"))
            val fileId = data.optString("fileId").takeIf { it.isNotBlank() }
                ?: throw CloudDriveException(g("139 上传任务未创建", "139 upload task was not created"))
            if (data.optBoolean("rapidUpload")) return@withContext fileId
            val uploadId = data.optString("uploadId").takeIf { it.isNotBlank() }
                ?: throw CloudDriveException(g("139 没有返回 uploadId", "139 returned no uploadId"))
            val addresses = data.optJSONArray("partInfos")
                ?: throw CloudDriveException(g("139 分片地址不完整", "139 upload part URLs are incomplete"))
            val octet = "application/octet-stream".toMediaType()
            for (i in 0 until addresses.length()) {
                val part = addresses.optJSONObject(i) ?: continue
                val index = part.optInt("partNumber") - 1
                val url = part.optString("uploadUrl")
                if (url.isBlank()) throw CloudDriveException(g("139 缺少分片上传地址", "139 upload part URL missing"))
                val start = index * partSize
                val end = minOf(size, start + partSize)
                val bytes = ByteArray((end - start).toInt())
                java.io.RandomAccessFile(file, "r").use { raf ->
                    raf.seek(start)
                    raf.readFully(bytes)
                }
                val req = Request.Builder()
                    .url(url)
                    .header("Content-Type", "application/octet-stream")
                    .header("Origin", "https://yun.139.com")
                    .header("Referer", "https://yun.139.com/")
                    .put(bytes.toRequestBody(octet))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw CloudDriveException(g("139 上传失败（HTTP ${resp.code}）", "139 upload failed (HTTP ${resp.code})"))
                }
            }
            val completeBody = JSONObject()
                .put("contentHash", hash)
                .put("contentHashAlgorithm", "SHA256")
                .put("fileId", fileId)
                .put("uploadId", uploadId)
            val completed = cloudPost(FILE_UPLOAD_COMPLETE_URL, completeBody.toString(), authorization)
            checkCloud(completed, g("139 合并分片失败", "Failed to merge 139 parts"))
            fileId
        }

    suspend fun delete(cookie: String, file: CloudFile) = withContext(Dispatchers.IO) {
        val authorization = authOrThrow(cookie)
        val req = JSONObject().put("fileIds", JSONArray().put(file.fid))
        val resp = cloudPost(BATCH_TRASH_URL, req.toString(), authorization)
        checkCloud(resp, g("139 删除失败", "139 delete failed"))
    }
}
