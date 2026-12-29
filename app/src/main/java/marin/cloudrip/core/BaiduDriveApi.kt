package marin.cloudrip.core

import marin.cloudrip.ui.g

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 百度网盘个人网盘浏览（云盘页用，精简移植自 YunX BaiduApi）：
 * - 列目录：优先 App 通道（clienttype=1 + MD5(BDUSS) 当 bdstoken + 派生 devuid），失败回退网页通道；
 * - 配额：yun.baidu.com/api/quota；
 * - 取直链：api/filemetas?dlink=1&fsids=[fs_id]（再经 P2P 加速判断）；
 * - 新建文件夹 / 重命名 / 删除：api/create、api/filemanager（都用 gettemplatevariable 取 bdstoken）；
 * 路径即 fid（百度操作都按绝对路径），token 字段保存绝对路径。
 */
object BaiduDriveApi {

    private const val UA_APP =
        "netdisk;8.9.7.101;android-android;10;JSbridge4.4.0;jointBridge;1.1.0"
    private const val UA_NETDISK = BaiduConstants.UA_NETDISK
    private const val UA_WEB = BaiduConstants.UA_WEB
    private const val APP_ID = BaiduConstants.APP_ID
    private const val PAGE_SIZE = 100
    private const val MAX_PAGES = 100

    private val FORM = "application/x-www-form-urlencoded; charset=UTF-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun cookieValue(cookie: String, name: String): String? =
        Regex("(?:^|;\\s*)" + Regex.escape(name) + "=([^;]+)").find(cookie)?.groupValues?.getOrNull(1)?.trim()

    private fun md5Hex(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")

    private fun executeJson(req: Request): JSONObject {
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            return runCatching { JSONObject(body) }.getOrElse {
                throw CloudDriveException(
                    if (resp.code == 401 || resp.code == 403 || body.contains("passport", ignoreCase = true))
                        g("百度登录态已失效，请到「账号」页重新登录", "Baidu login has expired; sign in again on the Account tab")
                    else g("百度接口返回异常（HTTP ${resp.code}）", "Baidu API returned an error (HTTP ${resp.code})")
                )
            }
        }
    }

    private fun listErrorMessage(json: JSONObject): String {
        val errno = json.optInt("errno", -1)
        val msg = listOf("err_msg", "errmsg", "show_msg")
            .firstNotNullOfOrNull { k -> json.optString(k).takeIf { it.isNotBlank() && it != "null" } }
            .orEmpty()
        return when {
            errno == -6 -> g("百度登录态已失效，请到「账号」页重新登录", "Baidu login has expired; sign in again on the Account tab")
            msg.isNotBlank() -> g("获取百度文件列表失败：$msg（errno=$errno）", "Failed to get Baidu file list: $msg (errno=$errno)")
            else -> g("获取百度文件列表失败（errno=$errno）", "Failed to get Baidu file list (errno=$errno)")
        }
    }

    private fun appBdstoken(cookie: String): String = md5Hex(cookieValue(cookie, "BDUSS").orEmpty())

    private fun appDeviceId(cookie: String): String =
        md5Hex("cloudrip|" + cookieValue(cookie, "BDUSS").orEmpty()).uppercase() + "|0"

    private fun fetchList(cookie: String, dir: String, app: Boolean): List<CloudFile> {
        val out = ArrayList<CloudFile>()
        val seen = HashSet<String>()
        val encodedDir = enc(dir)
        for (page in 0 until MAX_PAGES) {
            val url = if (app) {
                val uid = appDeviceId(cookie)
                "https://pan.baidu.com/api/list?clienttype=1&app_id=$APP_ID" +
                    "&version=8.9.7.101&channel=&bdstoken=${appBdstoken(cookie)}&devuid=$uid&cuid=$uid" +
                    "&apn_id=0_0&freeisp=0&queryfree=2" +
                    "&start=${page * PAGE_SIZE}&limit=$PAGE_SIZE&preset=0&order=time&desc=1&dir=$encodedDir"
            } else {
                "https://pan.baidu.com/api/list?channel=chunlei&clienttype=0" +
                    "&app_id=$APP_ID&web=1&page=${page + 1}&num=$PAGE_SIZE" +
                    "&order=time&desc=1&dir=$encodedDir"
            }
            val req = Request.Builder()
                .url(url)
                .header("Cookie", cookie)
                .header("User-Agent", if (app) UA_APP else UA_WEB)
                .apply { if (!app) header("Referer", "https://pan.baidu.com/disk/main") }
                .get()
                .build()
            val json = executeJson(req)
            if (json.optInt("errno", 0) != 0) throw CloudDriveException(listErrorMessage(json))
            val arr = json.optJSONArray("list") ?: throw CloudDriveException(g("获取百度文件列表失败：返回数据不完整", "Failed to get Baidu file list: incomplete data"))
            var fresh = 0
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val path = item.optString("path")
                val fsId = item.optString("fs_id").ifBlank { path }
                if (fsId.isBlank() || !seen.add(fsId)) continue
                fresh++
                out.add(
                    CloudFile(
                        fid = fsId,
                        name = item.optString("server_filename").ifBlank { g("未命名", "Unnamed") },
                        size = item.optLong("size", 0L),
                        isDir = item.optInt("isdir", 0) == 1,
                        token = path,
                    )
                )
            }
            if (arr.length() < PAGE_SIZE || fresh == 0) break
        }
        return out
    }

    suspend fun list(cookie: String, dir: String): List<CloudFile> = withContext(Dispatchers.IO) {
        try {
            fetchList(cookie, dir, app = true)
        } catch (e: CloudDriveException) {
            if (e.message?.let { it.contains("登录态已失效") || it.contains("Baidu login has expired") } == true) throw e
            try {
                fetchList(cookie, dir, app = false)
            } catch (webError: CloudDriveException) {
                throw webError
            }
        }
    }

    suspend fun quota(cookie: String): CloudQuota? = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://yun.baidu.com/api/quota?clienttype=0&app_id=$APP_ID" +
                "&web=1&channel=chunlei&version=${System.currentTimeMillis()}"
            val req = Request.Builder()
                .url(url)
                .header("Cookie", cookie)
                .header("User-Agent", UA_NETDISK)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", "https://yun.baidu.com/disk/main")
                .get()
                .build()
            val json = executeJson(req)
            if (json.optInt("errno", 0) != 0) return@runCatching null
            val total = json.optLong("total", 0L)
            val used = json.optLong("used", 0L)
            if (total <= 0L) null else CloudQuota(used, total)
        }.getOrNull()
    }

    suspend fun downloadLink(cookie: String, file: CloudFile): CloudLink = withContext(Dispatchers.IO) {
        val fsId = file.fid
        val url = "https://pan.baidu.com/api/filemetas?dlink=1&fsids=[$fsId]&clienttype=0&app_id=$APP_ID&web=1"
        val req = Request.Builder()
            .url(url)
            .header("Cookie", cookie)
            .header("User-Agent", UA_NETDISK)
            .header("Referer", "https://pan.baidu.com/")
            .get()
            .build()
        val json = executeJson(req)
        if (json.optInt("errno", 0) != 0) throw CloudDriveException(g("百度取直链失败（errno=${json.optInt("errno")}）", "Failed to get Baidu direct link (errno=${json.optInt("errno")})"))
        val item = json.optJSONArray("info")?.optJSONObject(0) ?: throw CloudDriveException(g("百度没有返回文件下载信息", "Baidu returned no file download info"))
        val dlink = item.optString("dlink").takeIf { it.isNotBlank() } ?: throw CloudDriveException(g("百度没有返回下载直链", "Baidu returned no direct download link"))
        CloudLink(
            url = dlink,
            fileName = item.optString("filename").ifBlank { file.name },
            size = item.optLong("size", file.size),
        )
    }

    private suspend fun bdstoken(cookie: String): String = withContext(Dispatchers.IO) {
        val url = "https://pan.baidu.com/api/gettemplatevariable?clienttype=0&app_id=$APP_ID&web=1&fields=%5B%22bdstoken%22%5D"
        val req = Request.Builder().url(url).header("Cookie", cookie).header("User-Agent", UA_WEB).get().build()
        val json = runCatching { executeJson(req) }.getOrNull()
        json?.optJSONObject("result")?.optString("bdstoken").orEmpty()
    }

    private fun parentOf(path: String): String {
        val idx = path.lastIndexOf('/')
        return if (idx <= 0) "/" else path.substring(0, idx)
    }

    suspend fun createFolder(cookie: String, parentPath: String, name: String): String = withContext(Dispatchers.IO) {
        val token = bdstoken(cookie)
        if (token.isBlank()) throw CloudDriveException(g("百度登录态异常，请到「账号」页重新登录", "Baidu login is abnormal; sign in again on the Account tab"))
        val newPath = if (parentPath == "/" || parentPath.isBlank()) "/$name" else "$parentPath/$name"
        val body = "path=${enc(newPath)}&isdir=1&size&block_list=%5B%5D&method=post&dataType=json"
        val req = Request.Builder()
            .url("https://pan.baidu.com/api/create?a=commit&channel=chunlei&web=1&app_id=$APP_ID&clienttype=0&bdstoken=$token")
            .header("Cookie", cookie)
            .header("User-Agent", UA_NETDISK)
            .header("Referer", "https://yun.baidu.com/disk/main")
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .post(body.toRequestBody(FORM))
            .build()
        val json = executeJson(req)
        if (json.optInt("errno", 0) != 0) throw CloudDriveException(g("新建文件夹失败（errno=${json.optInt("errno")}）", "Failed to create folder (errno=${json.optInt("errno")})"))
        newPath
    }

    suspend fun rename(cookie: String, path: String, newName: String) = withContext(Dispatchers.IO) {
        val token = bdstoken(cookie)
        if (token.isBlank()) throw CloudDriveException(g("百度登录态异常，请到「账号」页重新登录", "Baidu login is abnormal; sign in again on the Account tab"))
        val filelist = JSONArray().put(JSONObject().put("path", path).put("newname", newName)).toString()
        val body = "filelist=${enc(filelist)}"
        val req = Request.Builder()
            .url("https://yun.baidu.com/api/filemanager?async=0&onnest=fail&opera=rename&bdstoken=$token&clienttype=0&app_id=$APP_ID&web=1")
            .header("Cookie", cookie)
            .header("User-Agent", UA_NETDISK)
            .header("Referer", "https://yun.baidu.com/disk/main")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .post(body.toRequestBody(FORM))
            .build()
        val json = executeJson(req)
        if (json.optInt("errno", 0) != 0) throw CloudDriveException(g("重命名失败（errno=${json.optInt("errno")}）", "Rename failed (errno=${json.optInt("errno")})"))
        Unit
    }

    suspend fun delete(cookie: String, path: String) = withContext(Dispatchers.IO) {
        val token = bdstoken(cookie)
        if (token.isBlank()) throw CloudDriveException(g("百度登录态异常，请到「账号」页重新登录", "Baidu login is abnormal; sign in again on the Account tab"))
        val body = "filelist=${enc(JSONArray().put(path).toString())}"
        val req = Request.Builder()
            .url("https://pan.baidu.com/api/filemanager?async=2&onnest=fail&opera=delete&bdstoken=$token&newVerify=1&clienttype=0&app_id=$APP_ID&web=1")
            .header("Cookie", cookie)
            .header("User-Agent", UA_NETDISK)
            .header("Referer", "https://yun.baidu.com/disk/main")
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .post(body.toRequestBody(FORM))
            .build()
        val json = executeJson(req)
        if (json.optInt("errno", 0) != 0) throw CloudDriveException(g("删除失败（errno=${json.optInt("errno")}）", "Delete failed (errno=${json.optInt("errno")})"))
        Unit
    }
    // ---------- 上传（precreate 4MB 分块 → superfile2 逐块 POST → commit） ----------

    private fun md5Bytes(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun readChunk(file: java.io.File, start: Long, len: Int): ByteArray {
        val out = ByteArray(len)
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            raf.readFully(out)
        }
        return out
    }

    private fun md5Whole(file: java.io.File): String {
        val md = MessageDigest.getInstance("MD5")
        java.io.FileInputStream(file).use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun uploadServers(cookie: String, token: String, sign: String): List<String> {
        val url = buildString {
            append("https://d.pcs.baidu.com/rest/2.0/pcs/file")
            append("?channel=chunlei&web=1&app_id=$APP_ID")
            append("&clienttype=0&bdstoken=$token")
            append("&method=locateupload&upload_version=2.0")
            if (sign.isNotBlank()) append("&uploadsign=").append(enc(sign))
        }
        val json = runCatching {
            executeJson(
                Request.Builder().url(url).header("Cookie", cookie).header("User-Agent", UA_NETDISK).get().build()
            )
        }.getOrNull() ?: return emptyList()
        val servers = LinkedHashSet<String>()
        for (arrName in listOf("servers", "bak_servers")) {
            val arr = json.optJSONArray(arrName) ?: continue
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val uri = runCatching { java.net.URI(item.optString("server")) }.getOrNull() ?: continue
                val host = uri.host.orEmpty()
                if (uri.scheme != "https" || !host.endsWith(".pcs.baidu.com")) continue
                servers.add("https://$host")
                if (servers.size >= 3) return servers.toList()
            }
        }
        val host = json.optString("host")
        if (servers.isEmpty() && host.endsWith(".pcs.baidu.com")) servers.add("https://$host")
        return servers.toList()
    }

    /** 上传本地文件到百度个人网盘目录（parentPath 为绝对路径），返回 fs_id（可能为空串） */
    suspend fun upload(cookie: String, parentPath: String, file: java.io.File, name: String): String =
        withContext(Dispatchers.IO) {
            val size = file.length()
            if (size <= 0L) throw CloudDriveException(g("百度不支持上传空文件", "Baidu does not support uploading empty files"))
            val token = bdstoken(cookie)
            if (token.isBlank()) throw CloudDriveException(g("百度登录态异常，请到「账号」页重新登录", "Baidu login is abnormal; sign in again on the Account tab"))
            val path = if (parentPath == "/" || parentPath.isBlank()) "/$name" else "${parentPath.trimEnd('/')}/$name"
            val chunkSize = 4L * 1024 * 1024
            val count = maxOf(1L, (size + chunkSize - 1) / chunkSize)
            val blocks = ArrayList<String>()
            for (i in 0 until count) {
                val start = i * chunkSize
                val len = minOf(size - start, chunkSize).toInt()
                blocks.add(md5Bytes(readChunk(file, start, len)))
            }
            val blockJson = JSONArray(blocks).toString()
            val params = "channel=chunlei&web=1&app_id=$APP_ID&clienttype=0&bdstoken=$token"
            val sliceLen = minOf(size, 256L * 1024).toInt()
            val sliceMd5 = md5Bytes(readChunk(file, 0, sliceLen))
            val preBody = buildString {
                append("path=").append(enc(path))
                append("&isdir=0&size=").append(size)
                append("&autoinit=1&rtype=0")
                append("&block_list=").append(enc(blockJson))
                append("&content-md5=").append(md5Whole(file))
                append("&slice-md5=").append(sliceMd5)
            }
            val pre = executeJson(
                Request.Builder()
                    .url("https://pan.baidu.com/api/precreate?$params")
                    .header("Cookie", cookie)
                    .header("User-Agent", UA_NETDISK)
                    .header("Referer", "https://pan.baidu.com/disk/main")
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .post(preBody.toRequestBody(FORM))
                    .build()
            )
            if (pre.optInt("errno", 0) != 0) throw CloudDriveException(g("百度创建上传任务失败（errno=${pre.optInt("errno")}）", "Failed to create Baidu upload task (errno=${pre.optInt("errno")})"))
            if (pre.optInt("return_type") == 2) {
                return@withContext pre.optJSONObject("info")?.optString("fs_id").orEmpty()
            }
            val uploadId = pre.optString("uploadid")
            if (uploadId.isBlank()) throw CloudDriveException(g("百度没有返回 uploadid", "Baidu returned no uploadid"))
            val needed = pre.optJSONArray("block_list") ?: throw CloudDriveException(g("百度没有返回待上传分块", "Baidu returned no blocks to upload"))
            val servers = if (needed.length() == 0) emptyList() else uploadServers(cookie, token, pre.optString("uploadsign"))
            if (needed.length() > 0 && servers.isEmpty()) throw CloudDriveException(g("百度没有可用上传节点", "No available Baidu upload server"))
            val octet = "application/octet-stream".toMediaTypeOrNull()
            for (pos in 0 until needed.length()) {
                val index = needed.optInt(pos, -1)
                if (index < 0 || index >= count) throw CloudDriveException(g("百度分块序号异常", "Abnormal Baidu block index"))
                val start = index * chunkSize
                val len = minOf(size - start, chunkSize).toInt()
                val bytes = readChunk(file, start, len)
                val url = "${servers.first()}/rest/2.0/pcs/superfile2?$params" +
                    "&method=upload&type=tmpfile&path=${enc(path)}&uploadid=$uploadId&partseq=$index"
                val req = Request.Builder()
                    .url(url)
                    .header("Cookie", cookie)
                    .header("User-Agent", UA_NETDISK)
                    .post(bytes.toRequestBody(octet))
                    .build()
                val part = runCatching { executeJson(req) }.getOrNull()
                    ?: throw CloudDriveException(g("百度分块上传响应异常", "Unexpected Baidu block upload response"))
                val remote = part.optString("md5")
                if (!remote.equals(blocks[index], ignoreCase = true)) {
                    throw CloudDriveException(g("百度分块校验失败（第 ${index + 1} 块）", "Baidu block verification failed (block ${index + 1})"))
                }
            }
            val commitBody = buildString {
                append("path=").append(enc(path))
                append("&isdir=0&size=").append(size)
                append("&uploadid=").append(enc(uploadId))
                append("&block_list=").append(enc(blockJson))
                append("&rtype=0")
                append("&local_mtime=").append(System.currentTimeMillis() / 1000)
            }
            val committed = executeJson(
                Request.Builder()
                    .url("https://pan.baidu.com/api/create?a=commit&$params")
                    .header("Cookie", cookie)
                    .header("User-Agent", UA_NETDISK)
                    .header("Referer", "https://yun.baidu.com/disk/main")
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .post(commitBody.toRequestBody(FORM))
                    .build()
            )
            if (committed.optInt("errno", 0) != 0) throw CloudDriveException(g("百度合并分块失败（errno=${committed.optInt("errno")}）", "Failed to merge Baidu blocks (errno=${committed.optInt("errno")})"))
            committed.optString("fs_id")
        }

}