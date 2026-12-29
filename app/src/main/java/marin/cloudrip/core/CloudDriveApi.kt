package marin.cloudrip.core

import kotlinx.coroutines.Dispatchers
import marin.cloudrip.ui.g
import marin.cloudrip.ui.platformNamePlain
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 云盘个人文件（夸克 / UC 等个人网盘浏览用） */
data class CloudFile(
    val fid: String,
    val name: String,
    val size: Long,
    val isDir: Boolean,
    /** 平台附加信息：123 = "S3KeyFlag|Etag|StorageNode"，百度 = 绝对路径，夸克/UC 为空 */
    val token: String = "",
)

/** 云盘空间配额（单位字节） */
data class CloudQuota(val used: Long, val total: Long)

/** 云盘文件取链结果 */
data class CloudLink(
    val url: String,
    val fileName: String,
    val size: Long,
    /** 追加/覆盖到云盘下载头之上的字段（如 115 的 path 绑定 CDN Cookie） */
    val extraHeaders: Map<String, String> = emptyMap(),
)

class CloudDriveException(message: String) : Exception(message)

/**
 * 个人网盘浏览 API（第一批：夸克 / UC，均为 pc-api 的 /1/clouddrive 同构接口）。
 * 只用 SessionStore 里的账号 Cookie 做「列目录 / 配额 / 取直链 / 新建文件夹 / 重命名 / 删除」；
 * 下载直链的请求头与分享解析一致：Cookie + 官方 UA + 官方 Referer（UC 额外带 Origin，避免 OSS 限速）。
 */
object CloudDriveApi {

    private const val QUARK_API_BASE = "https://drive-pc.quark.cn"
    private const val QUARK_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.12-a038f7b798 Safari/537.36 Channel/pckk_other_ch"
    private const val QUARK_WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 QuarkPC/6.0.8.649"
    private const val QUARK_REFERER = "https://pan.quark.cn/"

    private const val UC_API_BASE = "https://pc-api.uc.cn"
    private const val UC_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private const val UC_CLOUD_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "uc-cloud-drive/1.6.1 Chrome/100.0.4896.160 Electron/18.3.5.16-b62cf9c50d Safari/537.36 Channel/ucpan_other_ch"
    private const val UC_REFERER = "https://drive.uc.cn/"
    private const val UC_ORIGIN = "https://drive.uc.cn"

    private val JSON = "application/json;charset=UTF-8".toMediaType()
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** 上传用客户端：分片 PUT 可能耗时较长，放宽写/读超时 */
    private val uploadClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** 该平台是否已支持云盘页 */
    fun supports(platform: Platform): Boolean =
        platform == Platform.QUARK || platform == Platform.UC ||
            platform == Platform.PAN123 || platform == Platform.BAIDU ||
            platform == Platform.C139 || platform == Platform.PAN115 ||
            platform == Platform.XUNLEI || platform == Platform.GUANGYA ||
            platform == Platform.ILANZOU || platform == Platform.LANZOU

    /** 根目录 fid：百度 / 139 是 "/"，其余是 "0" */
    fun rootFid(platform: Platform): String = when (platform) {
        Platform.BAIDU, Platform.C139 -> "/"
        Platform.LANZOU -> "-1"
        else -> "0"
    }

    private fun apiBase(platform: Platform) = if (platform == Platform.UC) UC_API_BASE else QUARK_API_BASE
    private fun pr(platform: Platform) = if (platform == Platform.UC) "UCBrowser" else "ucpro"
    private fun apiUa(platform: Platform) = if (platform == Platform.UC) UC_CLOUD_UA else QUARK_UA
    private fun downloadUa(platform: Platform) = if (platform == Platform.UC) UC_UA else QUARK_UA
    private fun referer(platform: Platform) = if (platform == Platform.UC) UC_REFERER else QUARK_REFERER
    private fun origin(platform: Platform) = if (platform == Platform.UC) UC_ORIGIN else "https://pan.quark.cn"

    private fun url(platform: Platform, path: String, extra: String = ""): String =
        "${apiBase(platform)}$path?pr=${pr(platform)}&fr=pc$extra"

    private fun getRequest(platform: Platform, url: String, cookie: String, ua: String? = null): Request =
        Request.Builder()
            .url(url)
            .header("Cookie", cookie)
            .header("User-Agent", ua ?: apiUa(platform))
            .header("Origin", origin(platform))
            .header("Referer", referer(platform))
            .get()
            .build()

    private fun postJson(platform: Platform, url: String, cookie: String, body: String, ua: String? = null): Request =
        Request.Builder()
            .url(url)
            .header("Cookie", cookie)
            .header("User-Agent", ua ?: apiUa(platform))
            .header("Origin", origin(platform))
            .header("Referer", referer(platform))
            .header("Content-Type", "application/json;charset=UTF-8")
            .post(body.toRequestBody(JSON))
            .build()

    private fun execute(request: Request): JSONObject {
        client.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(body) }.getOrElse {
                throw CloudDriveException(g("服务器返回异常（HTTP ${resp.code}）", "Server returned an error (HTTP ${resp.code})"))
            }
            return json
        }
    }

    private fun ensureOk(platform: Platform, json: JSONObject, fallback: String) {
        val status = json.optInt("status", 0)
        val code = json.optInt("code", 0)
        if (status == 200 || (status == 0 && code == 0)) return
        val msg = json.optString("message").ifBlank { json.optString("msg") }
        val mapped = when {
            code == 31001 -> g("${platformNamePlain(platform)}登录态已失效，请到「账号」页重新登录", "${platformNamePlain(platform)} login has expired; sign in again on the Account tab")
            msg.contains("not login", ignoreCase = true) || msg.contains("未登录") -> g("${platformNamePlain(platform)}登录态已失效，请重新登录", "${platformNamePlain(platform)} login has expired; please sign in again")
            code == 21001 -> g("文件不存在或已被删除", "File does not exist or has been deleted")
            msg.isNotBlank() -> msg
            else -> fallback
        }
        throw CloudDriveException(if (status != 0 && code == 0 && msg.isBlank()) g("$fallback（HTTP 状态 $status）", "$fallback (HTTP status $status)") else mapped)
    }

    private fun dataOf(json: JSONObject): JSONObject? = json.optJSONObject("data")

    /** 列目录（自动翻页，默认每页 100，封顶 100 页） */
    suspend fun list(platform: Platform, cookie: String, parentFid: String): List<CloudFile> = withContext(Dispatchers.IO) {
        when (platform) {
            Platform.BAIDU -> return@withContext BaiduDriveApi.list(cookie, parentFid)
            Platform.PAN123 -> return@withContext list123(parentFid, cookie)
            Platform.C139 -> return@withContext C139DriveApi.list(cookie, parentFid)
            Platform.PAN115 -> return@withContext Pan115Api.cloudList(parentFid, cookie)
            Platform.XUNLEI -> return@withContext XunleiApi.cloudList(cookie, parentFid)
            Platform.ILANZOU -> {
                val (token, uuid, _) = ilanzouCreds(cookie)
                val dir = if (parentFid.startsWith("d:")) parentFid.removePrefix("d:") else parentFid
                return@withContext PanILanzouApi.cloudList(token, uuid, dir).map {
                    CloudFile(fid = it.fid, name = it.name, size = it.size, isDir = it.isDir)
                }
            }
            Platform.LANZOU -> {
                val (ck, uid, vei) = lanzouCreds(cookie)
                return@withContext LanzouApi.listCloudFiles(ck, uid, vei, parentFid).map {
                    CloudFile(fid = it.fid, name = it.name, size = it.size, isDir = it.isDir)
                }
            }
            Platform.GUANGYA -> {
                val token = GuangYaSession.accessToken()
                    ?: throw CloudDriveException(g("光鸭登录已过期，请到「账号」页重新登录", "GuangYa login has expired; sign in again on the Account tab"))
                return@withContext GuangYaApi.listCloudFiles(token, parentFid).map {
                    CloudFile(fid = it.fid, name = it.name, size = it.size, isDir = it.isDir)
                }
            }
            else -> {}
        }
        val all = ArrayList<CloudFile>()
        var page = 1
        while (true) {
            val u = buildString {
                append(url(platform, "/1/clouddrive/file/sort"))
                if (platform == Platform.QUARK) append("&uc_param_str=")
                append("&pdir_fid=").append(parentFid)
                append("&_page=").append(page)
                append("&_size=100")
                append("&_fetch_total=1")
                append("&_fetch_sub_dirs=0")
                append("&_sort=file_type:asc,updated_at:desc")
                if (platform == Platform.QUARK) append("&fetch_all_file=1&fetch_risk_file_name=1")
            }
            val json = execute(getRequest(platform, u, cookie))
            ensureOk(platform, json, g("获取云盘文件列表失败", "Failed to get cloud drive file list"))
            val arr = dataOf(json)?.optJSONArray("list") ?: JSONArray()
            val batch = ArrayList<CloudFile>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val fid = item.optString("fid").takeIf { it.isNotBlank() } ?: continue
                batch.add(
                    CloudFile(
                        fid = fid,
                        name = item.optString("file_name").ifBlank { item.optString("fname") }.ifBlank { g("未命名", "Unnamed") },
                        size = item.optLong("size", item.optLong("fsize", 0L)),
                        isDir = item.optBoolean("dir", false) || item.optInt("isdir") == 1,
                    )
                )
            }
            all.addAll(batch)
            if (batch.size < 100 || page >= 100) break
            page++
        }
        all
    }

    /** 空间配额 */
    suspend fun quota(platform: Platform, cookie: String): CloudQuota? = withContext(Dispatchers.IO) {
        when (platform) {
            Platform.BAIDU -> return@withContext BaiduDriveApi.quota(cookie)
            Platform.PAN123 -> return@withContext quota123(cookie)
            Platform.C139 -> return@withContext C139DriveApi.quota(cookie)
            Platform.PAN115 -> return@withContext Pan115Api.cloudQuota(cookie)
            Platform.XUNLEI -> return@withContext XunleiApi.cloudQuota(cookie)
            Platform.GUANGYA -> return@withContext runCatching {
                GuangYaSession.accessToken()?.let { GuangYaApi.quota(it) }
            }.getOrNull()
            Platform.ILANZOU -> return@withContext runCatching {
                val (token, uuid, _) = ilanzouCreds(cookie)
                PanILanzouApi.accountInfo(token, uuid)?.takeIf { it.total > 0L }?.let { CloudQuota(it.used, it.total) }
            }.getOrNull()
            Platform.LANZOU -> return@withContext null
            else -> {}
        }
        runCatching {
            val u = url(platform, "/1/clouddrive/member", "&fetch_subscribe=true&_ch=home")
            val ua = if (platform == Platform.UC) UC_CLOUD_UA else QUARK_WEB_UA
            val json = execute(getRequest(platform, u, cookie, ua))
            if (json.optInt("status", 0) != 200 && json.optInt("code", 0) != 0) return@runCatching null
            val data = dataOf(json) ?: return@runCatching null
            val total = data.optLong("total_capacity", 0L)
            val used = data.optLong("use_capacity", 0L)
            if (total <= 0L) null else CloudQuota(used, total)
        }.getOrNull()
    }

    /** 个人云盘文件取下载直链 */
    suspend fun downloadLink(platform: Platform, cookie: String, file: CloudFile): CloudLink = withContext(Dispatchers.IO) {
        when (platform) {
            Platform.BAIDU -> return@withContext BaiduDriveApi.downloadLink(cookie, file)
            Platform.PAN123 -> return@withContext downloadLink123(cookie, file)
            Platform.C139 -> return@withContext C139DriveApi.downloadLink(cookie, file)
            Platform.PAN115 -> return@withContext Pan115Api.cloudDownload(file, cookie)
            Platform.XUNLEI -> return@withContext XunleiApi.cloudDownload(cookie, file)
            Platform.ILANZOU -> {
                val (token, uuid, cachedUserId) = ilanzouCreds(cookie)
                var userId = cachedUserId
                if (userId.isBlank()) userId = PanILanzouApi.accountInfo(token, uuid)?.userId.orEmpty()
                if (userId.isBlank()) throw CloudDriveException(g("蓝奏优享登录态缺少用户 ID，请重新登录", "Lanzou Pro login is missing the user ID; please sign in again"))
                val rawId = file.fid.removePrefix("f:")
                val url = PanILanzouApi.cloudDownload(token, uuid, userId, rawId)
                return@withContext CloudLink(url = url, fileName = file.name, size = file.size)
            }
            Platform.LANZOU -> {
                val (ck, uid, vei) = lanzouCreds(cookie)
                val url = LanzouApi.cloudDownload(ck, uid, vei, file.fid.removePrefix("f:"), file.name)
                return@withContext CloudLink(url = url, fileName = file.name, size = file.size)
            }
            Platform.GUANGYA -> {
                val token = GuangYaSession.accessToken()
                    ?: throw CloudDriveException(g("光鸭登录已过期，请到「账号」页重新登录", "GuangYa login has expired; sign in again on the Account tab"))
                val link = GuangYaApi.getDownloadLink(
                    token,
                    PanFile(fid = file.fid, name = file.name, size = file.size, isDir = false, fidToken = ""),
                )
                return@withContext CloudLink(
                    url = link.url,
                    fileName = file.name,
                    size = if (link.size > 0L) link.size else file.size,
                )
            }
            else -> {}
        }
        val fid = file.fid
        val body = JSONObject().put("fids", JSONArray().put(fid)).toString()
        val downloadUrl = if (platform == Platform.UC) {
            "$UC_API_BASE/1/clouddrive/file/download?pr=UCBrowser&fr=pc&sys=win32&ve=1.6.1"
        } else {
            "$QUARK_API_BASE/1/clouddrive/file/download?pr=ucpro&fr=pc&sys=win32&ve=3.23.2"
        }
        val ua = if (platform == Platform.UC) UC_CLOUD_UA else apiUa(platform)
        val json = execute(postJson(platform, downloadUrl, cookie, body, ua))
        ensureOk(platform, json, g("获取下载直链失败", "Failed to get direct download link"))
        val arr = json.optJSONArray("data")
        val item = (if (arr != null && arr.length() > 0) arr.optJSONObject(0) else dataOf(json)?.optJSONObject("file"))
            ?: throw CloudDriveException(g("没有返回下载直链（文件可能已被限制或风控）", "No direct download link returned (the file may be restricted or flagged)"))
        val link = item.optString("download_url").ifBlank { item.optString("url") }
        if (link.isBlank()) throw CloudDriveException(g("没有返回下载直链（文件可能已被限制或风控）", "No direct download link returned (the file may be restricted or flagged)"))
        CloudLink(
            url = link,
            fileName = item.optString("file_name").ifBlank { item.optString("filename") },
            size = item.optLong("size", 0L),
        )
    }

    /** 云盘文件下载请求头 */
    fun downloadHeaders(platform: Platform, cookie: String): Map<String, String> = buildMap {
        when (platform) {
            Platform.BAIDU -> {
                put("Cookie", cookie)
                put("User-Agent", BaiduConstants.UA_NETDISK)
                put("Referer", "https://pan.baidu.com/")
            }
            Platform.PAN123 -> {
                put("Cookie", cookie)
                put("User-Agent", PAN123_UA)
                put("Referer", "https://yun.123pan.cn/")
            }
            Platform.PAN115 -> {
                put("Cookie", cookie)
                put("User-Agent", Pan115Api.WEB_UA)
                put("Referer", "https://115.com/")
            }
            Platform.C139 -> {
                put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                put("Referer", "https://yun.139.com/")
            }
            Platform.XUNLEI -> {
                put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                put("Referer", "https://pan.xunlei.com/")
            }
            Platform.GUANGYA -> {
                put("User-Agent", GuangYaApi.WEB_UA)
                put("Referer", GuangYaApi.DOWNLOAD_REFERER)
            }
            Platform.ILANZOU -> {
                put("User-Agent", PanILanzouApi.WEB_UA)
                put("Referer", PanILanzouApi.DOWNLOAD_REFERER)
                put("Origin", "https://www.ilanzou.com")
            }
            Platform.LANZOU -> {
                // 蓝奏直链节点要求 down_ip=1；登录态与文件无关可不带完整 Cookie
                put("Cookie", "down_ip=1")
                put("User-Agent", LanzouApi.WEB_UA)
                put("Referer", "https://pan.lanzoui.com/")
            }
            else -> {
                put("Cookie", cookie)
                put("User-Agent", downloadUa(platform))
                put("Referer", referer(platform))
                if (platform == Platform.UC) put("Origin", UC_ORIGIN)
            }
        }
    }

    /** 新建文件夹，返回 fid（百度返回绝对路径） */
    suspend fun createFolder(platform: Platform, cookie: String, parentFid: String, name: String): String = withContext(Dispatchers.IO) {
        when (platform) {
            Platform.BAIDU -> return@withContext BaiduDriveApi.createFolder(cookie, parentFid, name)
            Platform.PAN123 -> return@withContext createFolder123(cookie, parentFid, name)
            Platform.C139 -> return@withContext C139DriveApi.createFolder(cookie, parentFid, name)
            Platform.PAN115 -> return@withContext Pan115Api.cloudCreateFolder(parentFid, name, cookie)
            Platform.XUNLEI -> return@withContext XunleiApi.cloudCreateFolder(cookie, parentFid, name)
            Platform.ILANZOU -> {
                val (token, uuid, _) = ilanzouCreds(cookie)
                val dir = if (parentFid.startsWith("d:")) parentFid.removePrefix("d:") else parentFid
                return@withContext "d:" + PanILanzouApi.cloudCreateDir(token, uuid, dir, name)
            }
            Platform.LANZOU -> {
                val (ck, uid, vei) = lanzouCreds(cookie)
                val dir = if (parentFid.startsWith("d:")) parentFid.removePrefix("d:") else parentFid
                return@withContext "d:" + LanzouApi.cloudCreateFolder(ck, uid, vei, dir, name)
            }
            Platform.GUANGYA -> {
                val token = GuangYaSession.accessToken()
                    ?: throw CloudDriveException(g("光鸭登录已过期，请到「账号」页重新登录", "GuangYa login has expired; sign in again on the Account tab"))
                return@withContext GuangYaApi.createDir(token, parentFid, name)
            }
            else -> {}
        }
        val body = JSONObject()
            .put("pdir_fid", parentFid)
            .put("file_name", name)
            .put("dir_path", "")
            .put("dir_init_lock", false)
            .toString()
        val json = execute(postJson(platform, url(platform, "/1/clouddrive/file", "&uc_param_str="), cookie, body))
        ensureOk(platform, json, g("新建文件夹失败", "Failed to create folder"))
        dataOf(json)?.optString("fid").orEmpty()
    }

    /** 重命名 */
    suspend fun rename(platform: Platform, cookie: String, file: CloudFile, newName: String) = withContext(Dispatchers.IO) {
        when (platform) {
            Platform.BAIDU -> { BaiduDriveApi.rename(cookie, file.token.ifBlank { file.fid }, newName); return@withContext }
            Platform.C139 -> { C139DriveApi.rename(cookie, file, newName); return@withContext }
            Platform.PAN115 -> { Pan115Api.cloudRename(file, newName, cookie); return@withContext }
            Platform.XUNLEI -> { XunleiApi.cloudRename(cookie, file, newName); return@withContext }
            Platform.ILANZOU -> {
                val (token, uuid, _) = ilanzouCreds(cookie)
                PanILanzouApi.cloudRename(token, uuid, file.fid, newName)
                return@withContext
            }
            Platform.LANZOU -> {
                val (ck, uid, vei) = lanzouCreds(cookie)
                LanzouApi.cloudRename(ck, uid, vei, file.fid, newName)
                return@withContext
            }
            Platform.GUANGYA -> {
                val token = GuangYaSession.accessToken()
                    ?: throw CloudDriveException(g("光鸭登录已过期，请到「账号」页重新登录", "GuangYa login has expired; sign in again on the Account tab"))
                GuangYaApi.renameFile(token, file.fid, newName)
                return@withContext
            }
            Platform.PAN123 -> {
                val json = postAuth123("/b/api/file/rename", JSONObject()
                    .put("driveId", 0)
                    .put("fileId", file.fid.toLongOrNull() ?: 0L)
                    .put("fileName", newName)
                    .put("duplicate", 1)
                    .put("event", "fileRename")
                    .put("operatePlace", "right")
                    .put("RequestSource", JSONObject.NULL).toString(), cookie)
                check123(json, g("重命名失败", "Rename failed"))
                return@withContext
            }
            else -> {}
        }
        val fid = file.fid
        val body = JSONObject().put("fid", fid).put("file_name", newName).toString()
        val extra = if (platform == Platform.QUARK) "&uc_param_str=" else ""
        val json = execute(postJson(platform, url(platform, "/1/clouddrive/file/rename", extra), cookie, body))
        ensureOk(platform, json, g("重命名失败", "Rename failed"))
        Unit
    }

    /** 删除（进回收站，action_type=2） */
    suspend fun delete(platform: Platform, cookie: String, file: CloudFile) = withContext(Dispatchers.IO) {
        when (platform) {
            Platform.BAIDU -> { BaiduDriveApi.delete(cookie, file.token.ifBlank { file.fid }); return@withContext }
            Platform.C139 -> { C139DriveApi.delete(cookie, file); return@withContext }
            Platform.PAN115 -> { Pan115Api.cloudDelete(file, cookie); return@withContext }
            Platform.XUNLEI -> { XunleiApi.cloudDelete(cookie, file); return@withContext }
            Platform.ILANZOU -> {
                val (token, uuid, _) = ilanzouCreds(cookie)
                PanILanzouApi.cloudDelete(token, uuid, file.fid)
                return@withContext
            }
            Platform.LANZOU -> {
                val (ck, uid, vei) = lanzouCreds(cookie)
                LanzouApi.cloudDelete(ck, uid, vei, file.fid)
                return@withContext
            }
            Platform.GUANGYA -> {
                val token = GuangYaSession.accessToken()
                    ?: throw CloudDriveException(g("光鸭登录已过期，请到「账号」页重新登录", "GuangYa login has expired; sign in again on the Account tab"))
                GuangYaApi.deleteFiles(token, listOf(file.fid))
                return@withContext
            }
            Platform.PAN123 -> {
                val parts = file.token.split("|")
                val list = JSONArray().put(JSONObject()
                    .put("FileId", file.fid.toLongOrNull() ?: 0L)
                    .put("FileName", file.name)
                    .put("Type", if (file.isDir) 1 else 0)
                    .put("Size", file.size)
                    .put("S3KeyFlag", parts.getOrNull(0).orEmpty())
                    .put("Etag", parts.getOrNull(1).orEmpty()))
                val json = postAuth123("/b/api/file/trash", JSONObject()
                    .put("driveId", 0)
                    .put("fileTrashInfoList", list)
                    .put("operation", true)
                    .put("event", "intoRecycle")
                    .put("operatePlace", 1)
                    .put("safeBox", false).toString(), cookie)
                check123(json, g("删除失败", "Delete failed"))
                return@withContext
            }
            else -> {}
        }
        val fid = file.fid
        val body = JSONObject()
            .put("action_type", 2)
            .put("filelist", JSONArray().put(fid))
            .put("exclude_fids", JSONArray())
            .toString()
        val extra = if (platform == Platform.QUARK) "&uc_param_str=" else ""
        val json = execute(postJson(platform, url(platform, "/1/clouddrive/file/delete", extra), cookie, body))
        ensureOk(platform, json, g("删除失败", "Delete failed"))
        Unit
    }
    /** 是否支持云盘上传（全部 10 个云盘平台） */
    fun supportsUpload(platform: Platform): Boolean =
        platform == Platform.PAN115 || platform == Platform.LANZOU || platform == Platform.C139 ||
            platform == Platform.BAIDU || platform == Platform.QUARK || platform == Platform.UC ||
            platform == Platform.PAN123 || platform == Platform.GUANGYA || platform == Platform.ILANZOU ||
            platform == Platform.XUNLEI

    /**
     * 上传本地文件到个人云盘目录；成功返回新文件 fid。
     * 目前支持 115（OSS 表单直传）与蓝奏云（html5up 表单直传），其余平台抛 CloudDriveException。
     */
    suspend fun upload(
        platform: Platform,
        cookie: String,
        parentFid: String,
        file: java.io.File,
        name: String,
    ): String = withContext(Dispatchers.IO) {
        when (platform) {
            Platform.PAN115 -> {
                val pid = if (parentFid.startsWith("d:")) parentFid.removePrefix("d:") else parentFid
                val id = Pan115Api.cloudUpload(cookie, pid, file, name)
                return@withContext "f:" + (id ?: "")
            }
            Platform.LANZOU -> {
                val (ck, uid, vei) = lanzouCreds(cookie)
                val dir = if (parentFid.startsWith("d:")) parentFid.removePrefix("d:") else parentFid
                return@withContext LanzouApi.cloudUpload(ck, uid, vei, dir, file, name)
            }
            Platform.C139 -> return@withContext C139DriveApi.upload(cookie, parentFid, file, name)
            Platform.BAIDU -> return@withContext BaiduDriveApi.upload(cookie, parentFid, file, name)
            Platform.QUARK, Platform.UC -> return@withContext uploadQuark(platform, cookie, parentFid, file, name)
            Platform.PAN123 -> return@withContext upload123(cookie, parentFid, file, name)
            Platform.GUANGYA -> {
                val token = GuangYaSession.accessToken()
                    ?: throw CloudDriveException(g("光鸭登录已过期，请到「账号」页重新登录", "GuangYa login has expired; sign in again on the Account tab"))
                return@withContext GuangYaApi.upload(token, parentFid, file, name)
            }
            Platform.ILANZOU -> {
                val (token, uuid, _) = ilanzouCreds(cookie)
                val dir = if (parentFid.startsWith("d:")) parentFid.removePrefix("d:") else parentFid
                return@withContext PanILanzouApi.cloudUpload(token, uuid, dir, file, name)
            }
            Platform.XUNLEI -> return@withContext XunleiApi.cloudUpload(cookie, parentFid, file, name)
            else -> throw CloudDriveException(g("${platformNamePlain(platform)}暂不支持应用内上传", "${platformNamePlain(platform)} does not support in-app upload yet"))
        }
    }

    // ---------- 蓝奏云普通版凭证 ----------

    private fun lanzouCreds(cookie: String): Triple<String, String, String> {
        val json = runCatching { JSONObject(cookie) }.getOrNull()
            ?: throw CloudDriveException(g("蓝奏云登录态异常，请到「账号」页重新登录", "Lanzou Cloud login is abnormal; sign in again on the Account tab"))
        val ck = json.optString("cookie")
        val uid = json.optString("uid")
        val vei = json.optString("vei")
        if (ck.isBlank() || uid.isBlank() || vei.isBlank()) {
            throw CloudDriveException(g("蓝奏云登录已过期，请到「账号」页重新登录", "Lanzou Cloud login has expired; sign in again on the Account tab"))
        }
        return Triple(ck, uid, vei)
    }

    // ---------- 蓝奏优享凭证 ----------

    private fun ilanzouCreds(cookie: String): Triple<String, String, String> {
        val json = runCatching { JSONObject(cookie) }.getOrNull()
            ?: throw CloudDriveException(g("蓝奏优享登录态异常，请到「账号」页重新登录", "Lanzou Pro login is abnormal; sign in again on the Account tab"))
        val token = json.optString("appToken")
        val uuid = json.optString("uuid")
        if (token.isBlank() || uuid.isBlank()) throw CloudDriveException(g("蓝奏优享登录已过期，请到「账号」页重新登录", "Lanzou Pro login has expired; sign in again on the Account tab"))
        return Triple(token, uuid, json.optString("userId"))
    }

    // ---------- 123 云盘（个人盘） ----------

    private const val PAN123_UA = "Dart/3.12 (dart:io)"
    private const val PAN123_WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Safari/537.36"
    private const val PAN123_API = "https://yun.123pan.cn"
    private const val PAN123_DL_REFERER = "https://yun.123pan.cn/"

    private fun sign123(path: String): Pair<String, String> {
        val ts = System.currentTimeMillis() / 1000
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = (ts + 57600L) * 1000L
        }
        val minute = String.format(
            "%04d%02d%02d%02d%02d",
            cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH) + 1,
            cal.get(java.util.Calendar.DAY_OF_MONTH), cal.get(java.util.Calendar.HOUR_OF_DAY),
            cal.get(java.util.Calendar.MINUTE),
        )
        val table = "adefghlmyijnopkqrstubcvwsz"
        val substituted = minute.map { table[it - '0'] }.joinToString("")
        val crc = java.util.zip.CRC32()
        crc.update(substituted.toByteArray(Charsets.UTF_8))
        val authKey = java.lang.Long.toHexString(crc.value and 0xFFFFFFFFL)
        val random = java.util.concurrent.ThreadLocalRandom.current().nextInt(0, 10_000_000)
        val data = "$ts|$random|$path|web|3|$authKey"
        val crc2 = java.util.zip.CRC32()
        crc2.update(data.toByteArray(Charsets.UTF_8))
        return authKey to "$ts-$random-${java.lang.Long.toHexString(crc2.value and 0xFFFFFFFFL)}"
    }

    private fun loginuuid123(): String = "cloudrip-" + java.util.UUID.randomUUID().toString().take(16)

    private fun executeJson123(req: Request): JSONObject {
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            return runCatching { JSONObject(body) }.getOrElse {
                throw CloudDriveException(g("123 接口返回异常（HTTP ${resp.code}）", "123 API returned an error (HTTP ${resp.code})"))
            }
        }
    }

    private fun check123(json: JSONObject, fallback: String) {
        val code = json.optInt("code", -1)
        if (code == 0) return
        val msg = json.optString("message").ifBlank { fallback }
        throw CloudDriveException(
            when {
                code == 401 || msg.contains("登录", ignoreCase = true) -> g("123 云盘登录态已失效，请到「账号」页重新登录", "123 Pan login has expired; sign in again on the Account tab")
                msg.contains("quot") -> g("空间不足", "Not enough space")
                else -> g("$fallback：$msg（$code）", "$fallback: $msg ($code)")
            }
        )
    }

    private fun getAuth123(path: String, query: String, token: String): JSONObject {
        val (ak, av) = sign123(path)
        val req = Request.Builder()
            .url("$PAN123_API$path?$query")
            .header("platform", "web")
            .header("app-version", "3")
            .header("authorization", "Bearer $token")
            .header("loginuuid", loginuuid123())
            .header("auth-key", ak)
            .header("auth-value", av)
            .header("User-Agent", PAN123_WEB_UA)
            .header("Accept", "application/json, text/plain, */*")
            .get()
            .build()
        return executeJson123(req)
    }

    private fun postAuth123(path: String, body: String, token: String): JSONObject {
        val (ak, av) = sign123(path)
        val req = Request.Builder()
            .url("$PAN123_API$path")
            .header("platform", "web")
            .header("app-version", "3")
            .header("authorization", "Bearer $token")
            .header("loginuuid", loginuuid123())
            .header("auth-key", ak)
            .header("auth-value", av)
            .header("Content-Type", "application/json;charset=UTF-8")
            .header("User-Agent", PAN123_WEB_UA)
            .post(body.toRequestBody(JSON))
            .build()
        return executeJson123(req)
    }

    private suspend fun quota123(token: String): CloudQuota? = withContext(Dispatchers.IO) {
        runCatching {
            val json = getAuth123("/b/api/user/info", "", token)
            check123(json, g("获取空间信息失败", "Failed to get storage info"))
            val data = json.optJSONObject("data") ?: return@runCatching null
            val used = data.optLong("SpaceUsed", 0L)
            val total = data.optLong("SpacePermanent", 0L) + data.optLong("SpaceTemp", 0L)
            if (total <= 0L) null else CloudQuota(used, total)
        }.getOrNull()
    }

    private suspend fun list123(parentFileId: String, token: String): List<CloudFile> = withContext(Dispatchers.IO) {
        val all = ArrayList<CloudFile>()
        var next = "0"
        repeat(200) {
            val query = "driveId=0&limit=100&next=$next&orderBy=update_time&orderDirection=desc" +
                "&parentFileId=$parentFileId&trashed=false&SearchData=&Page=1&OnlyLookAbnormalFile=0" +
                "&event=homeListFile&operateType=1&inDirectSpace=false"
            val json = getAuth123("/b/api/file/list/new", query, token)
            check123(json, g("获取 123 文件列表失败", "Failed to get 123 file list"))
            val data = json.optJSONObject("data") ?: return@withContext all
            val arr = data.optJSONArray("InfoList") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val fid = item.optString("FileId").takeIf { it.isNotBlank() } ?: continue
                all.add(
                    CloudFile(
                        fid = fid,
                        name = item.optString("FileName").ifBlank { g("未命名", "Unnamed") },
                        size = item.optLong("Size", 0L),
                        isDir = item.optInt("Type", 0) == 1,
                        token = "${item.optString("S3KeyFlag")}|${item.optString("Etag")}|${item.optString("StorageNode")}",
                    )
                )
            }
            val nextRaw = data.optString("Next", "-1")
            if (nextRaw == "-1" || nextRaw.isBlank()) return@withContext all
            next = nextRaw
        }
        all
    }

    private suspend fun downloadLink123(token: String, file: CloudFile): CloudLink = withContext(Dispatchers.IO) {
        val parts = file.token.split("|")
        val body = JSONObject()
            .put("driveId", 0)
            .put("etag", parts.getOrNull(1).orEmpty())
            .put("fileId", file.fid.toLongOrNull() ?: 0L)
            .put("s3keyFlag", parts.getOrNull(0).orEmpty())
            .put("type", 0)
            .put("fileName", file.name)
            .put("size", file.size)
        val (ak, av) = sign123("/api/file/download_info")
        val req = Request.Builder()
            .url("$PAN123_API/api/file/download_info")
            .header("platform", "web")
            .header("app-version", "3")
            .header("authorization", "Bearer $token")
            .header("loginuuid", loginuuid123())
            .header("auth-key", ak)
            .header("auth-value", av)
            .header("Content-Type", "application/json;charset=UTF-8")
            .header("User-Agent", PAN123_WEB_UA)
            .post(body.toString().toRequestBody(JSON))
            .build()
        val json = executeJson123(req)
        check123(json, g("获取 123 下载直链失败", "Failed to get 123 direct download link"))
        val raw = json.optJSONObject("data")?.optString("DownloadUrl").orEmpty()
        if (raw.isBlank()) throw CloudDriveException(g("123 没有返回下载地址", "123 returned no download URL"))
        val decoded = decode123Url(raw) ?: raw
        var url = decoded
        repeat(5) {
            val next = probe123Redirect(url) ?: return@repeat
            url = next
        }
        CloudLink(url = url, fileName = file.name, size = file.size)
    }

    private fun decode123Url(downloadUrl: String): String? {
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

    private fun probe123Redirect(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("Referer", PAN123_DL_REFERER)
            .header("User-Agent", PAN123_UA)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
            if (len in 0..8192) {
                val body = resp.body?.string().orEmpty()
                if (body.trimStart().startsWith("{")) {
                    JSONObject(body).optJSONObject("data")?.optString("redirect_url")?.takeIf { it.isNotBlank() }
                } else null
            } else null
        }
    }.getOrNull()

    private suspend fun createFolder123(token: String, parentFileId: String, name: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("driveId", 0)
            .put("parentFileId", parentFileId.toLongOrNull() ?: 0L)
            .put("fileName", name)
            .put("size", 0)
            .put("type", 1)
            .put("etag", "")
            .put("duplicate", 1)
            .put("NotReuse", true)
            .put("RequestSource", JSONObject.NULL)
        val json = postAuth123("/b/api/file/upload_request", body.toString(), token)
        check123(json, g("新建文件夹失败", "Failed to create folder"))
        val data = json.optJSONObject("data") ?: throw CloudDriveException(g("123 没有返回新文件夹 ID", "123 returned no new folder ID"))
        data.optJSONObject("Info")?.optString("FileId").orEmpty()
            .ifBlank { data.optString("FileId") }
            .ifBlank { data.optString("fileId") }
            .ifBlank { throw CloudDriveException(g("123 没有返回新文件夹 ID", "123 returned no new folder ID")) }
    }


    // ---------- 夸克 / UC 上传（OSS 分片直传，两家协议一致） ----------

    private const val QUARK_OSS_AGENT = "aliyun-sdk-js/6.6.1 Chrome 98.0.4758.80 on Windows 10 64-bit"

    private fun hexOf(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = digits[v ushr 4]
            out[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(out)
    }

    /** 一次遍历同时算 MD5 与 SHA-1（十六进制小写） */
    private fun md5Sha1(file: java.io.File): Pair<String, String> {
        val md5 = java.security.MessageDigest.getInstance("MD5")
        val sha1 = java.security.MessageDigest.getInstance("SHA-1")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md5.update(buf, 0, n)
                sha1.update(buf, 0, n)
            }
        }
        return hexOf(md5.digest()) to hexOf(sha1.digest())
    }

    private fun httpDate(): String {
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
        return fmt.format(java.util.Date())
    }

    private fun xmlEscape(value: String): String = value
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    private fun xmlErrorOf(body: String): Boolean =
        Regex("<(?:[\\w-]+:)?Error(?:\\s|>)").containsMatchIn(body)

    private fun completeXml(etags: List<String>): String = buildString {
        append("<CompleteMultipartUpload>")
        etags.forEachIndexed { index, etag ->
            append("<Part><PartNumber>").append(index + 1).append("</PartNumber><ETag>")
            append(xmlEscape(etag)).append("</ETag></Part>")
        }
        append("</CompleteMultipartUpload>")
    }

    /** 上传接口专用：status 必须为 200，返回 data（可能为空对象） */
    private fun quarkUploadPost(platform: Platform, cookie: String, path: String, body: JSONObject): JSONObject {
        val json = execute(postJson(platform, url(platform, path), cookie, body.toString()))
        if (json.optInt("status", 0) != 200) {
            val code = json.optInt("code", 0)
            val msg = json.optString("message").ifBlank { json.optString("msg") }
            throw CloudDriveException(
                when {
                    code == 31001 || msg.contains("not login", ignoreCase = true) || msg.contains("未登录") ->
                        g("${platformNamePlain(platform)}登录态已失效，请到「账号」页重新登录", "${platformNamePlain(platform)} login has expired; sign in again on the Account tab")
                    msg.isNotBlank() -> msg
                    else -> g("${platformNamePlain(platform)}上传请求失败（code=$code）", "${platformNamePlain(platform)} upload request failed (code=$code)")
                }
            )
        }
        return json.optJSONObject("data") ?: JSONObject()
    }

    private class FileRangeBody(
        private val file: java.io.File,
        private val start: Long,
        private val len: Long,
        private val type: MediaType,
    ) : RequestBody() {
        override fun contentType(): MediaType = type
        override fun contentLength(): Long = len
        override fun writeTo(sink: BufferedSink) {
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

    private class BytesBody(private val bytes: ByteArray, private val type: MediaType) : RequestBody() {
        override fun contentType(): MediaType = type
        override fun contentLength(): Long = bytes.size.toLong()
        override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
    }

    /**
     * 夸克 / UC 上传：file/upload/pre 建任务 → file/update/hash 登记 MD5/SHA1（finish=true 秒传）
     * → 逐片向 file/upload/auth 换 OSS 授权并 PUT → OSS 合并（带 x-oss-callback）→ file/upload/finish。
     * OSS 阶段不带 Cookie；x-oss-date 与待签串里的日期必须是同一次取值。
     */
    private fun uploadQuark(platform: Platform, cookie: String, parentFid: String, file: java.io.File, name: String): String {
        val size = file.length()
        if (size <= 0L) throw CloudDriveException(g("${platformNamePlain(platform)}不支持上传空文件", "${platformNamePlain(platform)} does not support uploading empty files"))
        val mime = java.net.URLConnection.guessContentTypeFromName(name)?.takeIf { it.isNotBlank() }
            ?: "application/octet-stream"
        val now = System.currentTimeMillis()
        val pre = quarkUploadPost(platform, cookie, "file/upload/pre", JSONObject()
            .put("ccp_hash_update", true)
            .put("dir_name", "")
            .put("file_name", name)
            .put("format_type", mime)
            .put("pdir_fid", parentFid)
            .put("size", size)
            .put("l_created_at", now)
            .put("l_updated_at", now)
            .put("same_path_reuse", false))
        val taskId = pre.optString("task_id")
        if (taskId.isBlank()) throw CloudDriveException(g("${platformNamePlain(platform)}创建上传任务失败（未返回 task_id）", "Failed to create ${platformNamePlain(platform)} upload task (no task_id returned)"))
        val (md5, sha1) = md5Sha1(file)
        val hashRes = quarkUploadPost(platform, cookie, "file/update/hash", JSONObject()
            .put("md5", md5).put("sha1", sha1).put("task_id", taskId))
        if (hashRes.optBoolean("finish")) return "" // 秒传
        val bucket = pre.optString("bucket")
        val objKey = pre.optString("obj_key")
        val uploadId = pre.optString("upload_id")
        val host = runCatching { java.net.URI(pre.optString("upload_url")).host }.getOrNull().orEmpty()
        if (host.isBlank()) throw CloudDriveException(g("${platformNamePlain(platform)}上传地址异常", "${platformNamePlain(platform)} upload URL is invalid"))
        if (bucket.isBlank() || objKey.isBlank() || uploadId.isBlank()) {
            throw CloudDriveException(g("${platformNamePlain(platform)}上传凭证不完整", "${platformNamePlain(platform)} upload credentials are incomplete"))
        }
        val bucketHost = if (host.startsWith("$bucket.")) host else "$bucket.$host"
        val objectPath = objKey.split('/').joinToString("/") {
            java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
        val address = "https://$bucketHost/$objectPath"
        val declared = pre.optJSONObject("metadata")?.optLong("part_size", 0L) ?: 0L
        val partSize = if (declared > 0L) declared else 8L * 1024 * 1024
        val authInfo = pre.opt("auth_info")
        val callback = pre.opt("callback") ?: throw CloudDriveException(g("${platformNamePlain(platform)}上传缺少回调信息", "${platformNamePlain(platform)} upload is missing callback info"))
        val ua = apiUa(platform)
        val ref = origin(platform) + "/"

        fun authorize(meta: String): String {
            val res = quarkUploadPost(platform, cookie, "file/upload/auth", JSONObject()
                .put("auth_info", authInfo).put("auth_meta", meta).put("task_id", taskId))
            val key = res.optString("auth_key")
            if (key.isBlank()) throw CloudDriveException(g("${platformNamePlain(platform)}上传鉴权失败（未返回 auth_key）", "${platformNamePlain(platform)} upload authorization failed (no auth_key returned)"))
            return key
        }

        val count = maxOf(1L, (size + partSize - 1) / partSize)
        val etags = ArrayList<String>()
        val partType = mime.toMediaType()
        for (index in 0 until count) {
            val start = index * partSize
            val len = minOf(size - start, partSize)
            val date = httpDate()
            val meta = "PUT\n\n$mime\n$date\n" +
                "x-oss-date:$date\nx-oss-user-agent:$QUARK_OSS_AGENT\n" +
                "/$bucket/$objKey?partNumber=${index + 1}&uploadId=$uploadId"
            val key = authorize(meta)
            val req = Request.Builder()
                .url("$address?partNumber=${index + 1}&uploadId=$uploadId")
                .header("Authorization", key)
                .header("Referer", ref)
                .header("User-Agent", ua)
                .header("x-oss-date", date)
                .header("x-oss-user-agent", QUARK_OSS_AGENT)
                .put(FileRangeBody(file, start, len, partType))
                .build()
            uploadClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw CloudDriveException(g("${platformNamePlain(platform)}分片上传失败（HTTP ${resp.code}）", "${platformNamePlain(platform)} part upload failed (HTTP ${resp.code})"))
                if (xmlErrorOf(body)) throw CloudDriveException(g("${platformNamePlain(platform)}分片上传被拒绝（签名或授权失效）", "${platformNamePlain(platform)} part upload was rejected (signature or authorization expired)"))
                val etag = resp.header("ETag").orEmpty()
                if (etag.isBlank()) throw CloudDriveException(g("${platformNamePlain(platform)}分片上传未返回 ETag", "${platformNamePlain(platform)} part upload returned no ETag"))
                etags.add(etag)
            }
        }

        val xml = completeXml(etags)
        val xmlBytes = xml.toByteArray(Charsets.UTF_8)
        val date = httpDate()
        val contentMd5 = android.util.Base64.encodeToString(
            java.security.MessageDigest.getInstance("MD5").digest(xmlBytes), android.util.Base64.NO_WRAP,
        )
        val callbackB64 = android.util.Base64.encodeToString(
            callback.toString().toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP,
        )
        val completeMeta = "POST\n$contentMd5\napplication/xml\n$date\n" +
            "x-oss-callback:$callbackB64\nx-oss-date:$date\nx-oss-user-agent:$QUARK_OSS_AGENT\n" +
            "/$bucket/$objKey?uploadId=$uploadId"
        val completeReq = Request.Builder()
            .url("$address?uploadId=$uploadId")
            .header("Authorization", authorize(completeMeta))
            .header("Content-MD5", contentMd5)
            .header("Referer", ref)
            .header("User-Agent", ua)
            .header("x-oss-callback", callbackB64)
            .header("x-oss-date", date)
            .header("x-oss-user-agent", QUARK_OSS_AGENT)
            .post(BytesBody(xmlBytes, "application/xml".toMediaType()))
            .build()
        uploadClient.newCall(completeReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful || xmlErrorOf(body)) {
                throw CloudDriveException(g("${platformNamePlain(platform)}合并分片失败（HTTP ${resp.code}）", "Failed to merge ${platformNamePlain(platform)} parts (HTTP ${resp.code})"))
            }
        }
        quarkUploadPost(platform, cookie, "file/upload/finish", JSONObject()
            .put("obj_key", objKey).put("task_id", taskId))
        return ""
    }


    // ---------- 123 云盘上传（预签名分片直传） ----------

    /**
     * 123 上传：`upload_request`（整文件 MD5 作 etag，Reuse=true 秒传）→ 16MB 分片向服务端换预签名地址
     * → 逐片 PUT → `upload_complete/v2` 合并。服务端只回 S3 直传密钥（无 uploadId）的分支暂不支持。
     */
    private fun upload123(cookie: String, parentFid: String, file: java.io.File, name: String): String {
        val size = file.length()
        if (size <= 0L) throw CloudDriveException(g("123 云盘不支持上传空文件", "123 Pan does not support uploading empty files"))
        val etag = md5Sha1(file).first
        val preBody = JSONObject()
            .put("driveId", 0)
            .put("duplicate", 1)
            .put("etag", etag)
            .put("fileName", name)
            .put("parentFileId", parentFid.toLongOrNull() ?: 0L)
            .put("size", size)
            .put("type", 0)
        val pre = postAuth123("/b/api/file/upload_request", preBody.toString(), cookie)
        check123(pre, g("创建 123 上传任务失败", "Failed to create 123 upload task"))
        val data = pre.optJSONObject("data") ?: throw CloudDriveException(g("123 云盘没有返回上传任务", "123 Pan returned no upload task"))
        val info = data.optJSONObject("Info")
        val fileId = info?.optString("FileId").orEmpty()
            .ifBlank { data.optString("FileId") }
            .ifBlank { data.optString("fileId") }
        if (fileId.isBlank() || fileId == "0") throw CloudDriveException(g("123 云盘没有返回文件 ID", "123 Pan returned no file ID"))
        if (data.optBoolean("Reuse")) return fileId // 秒传
        if (data.optString("Key").isBlank()) throw CloudDriveException(g("123 云盘上传任务未创建成功", "123 Pan upload task was not created"))
        val uploadId = data.optString("UploadId")
        if (uploadId.isBlank()) {
            throw CloudDriveException(g("123 云盘未返回分片上传凭证（当前仅支持预签名分片上传模式）", "123 Pan returned no part upload credentials (only presigned multipart upload is supported)"))
        }
        val common = JSONObject()
            .put("StorageNode", data.opt("StorageNode") ?: JSONObject.NULL)
            .put("bucket", data.optString("Bucket"))
            .put("key", data.optString("Key"))
            .put("uploadId", uploadId)
        val chunkSize = 16L * 1024 * 1024
        val count = maxOf(1L, (size + chunkSize - 1) / chunkSize)
        val putType = "application/octet-stream".toMediaType()
        for (index in 0 until count) {
            val body = JSONObject(common.toString())
                .put("partNumberStart", (index + 1).toInt())
                .put("partNumberEnd", (index + 2).toInt())
            val single = count == 1L
            val resp = postAuth123(
                if (single) "/b/api/file/s3_upload_object/auth" else "/b/api/file/s3_repare_upload_parts_batch",
                body.toString(), cookie,
            )
            check123(resp, g("123 获取上传地址失败", "Failed to get 123 upload URL"))
            val urls = resp.optJSONObject("data")?.optJSONObject("presignedUrls")
                ?: throw CloudDriveException(g("123 没有返回分片上传地址", "123 returned no part upload URL"))
            val url = urls.optString((index + 1).toString())
            if (url.isBlank()) throw CloudDriveException(g("123 没有返回分片上传地址", "123 returned no part upload URL"))
            val start = index * chunkSize
            val len = minOf(size - start, chunkSize)
            val req = Request.Builder()
                .url(url)
                .put(FileRangeBody(file, start, len, putType))
                .build()
            uploadClient.newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    throw CloudDriveException(g("123 分片上传失败（HTTP ${r.code}）", "123 part upload failed (HTTP ${r.code})"))
                }
                if (xmlErrorOf(text)) throw CloudDriveException(g("123 分片上传被拒绝", "123 part upload was rejected"))
            }
        }
        val completeBody = JSONObject(common.toString())
            .put("fileId", fileId.toLongOrNull() ?: 0L)
            .put("fileSize", size)
            .put("isMultipart", count > 1L)
        val done = postAuth123("/b/api/file/upload_complete/v2", completeBody.toString(), cookie)
        check123(done, g("123 合并分片失败", "Failed to merge 123 parts"))
        return done.optJSONObject("data")?.optJSONObject("file_info")?.optString("FileId")
            ?.takeIf { it.isNotBlank() && it != "0" }
            ?: fileId
    }

}
