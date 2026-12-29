package marin.cloudrip.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 百度 locatedownload 动态签名 + P2P 快照生成（移植自 YunX BaiduApi 的下载直链部分）。
 *
 * 流程：gettemplatevariable(uk) → /api/report/user(uinfo → RC4 解出 sk) → 按时间/账号/设备动态算 rand →
 * 字典序 query 两级 MD5 生成 psign → locatedownload 拿 CDN 候选与 AES 密钥 →
 * /cms/fgid?method=query 拿 fgid → 拼 `baidu-p2p://` 快照（含 CDN 回退候选）。
 * 任一步失败都返回已拿到的 CDN 直链（或 null 交由调用方回退 filemetas dlink）。
 */
object BaiduP2pLocator {

    const val PREFIX = "baidu-p2p://"

    data class Result(val specUrl: String?, val cdnUrl: String?)

    private const val LEGACY_LOCATEDOWNLOAD_RAND = "5ed606e9da222cde0474cdf70eda884b"
    private const val LEGACY_DEVUID = "0F1E9FC2E084472DA5A61C4CF4C759AF"
    private const val LEGACY_DEVICE_ID = "348642637967375013"

    private val FORM = "application/x-www-form-urlencoded".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun cookieValue(cookie: String, name: String): String? =
        cookie.split(';').asSequence().map { it.trim() }
            .firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.takeIf { it.isNotBlank() }

    private fun templateVariable(cookie: String, fields: String): JSONObject? {
        val url = "https://pan.baidu.com/api/gettemplatevariable?clienttype=0" +
            "&app_id=${BaiduConstants.APP_ID}&web=1&fields=${enc(fields)}"
        val req = Request.Builder().url(url).header("Cookie", cookie).header("User-Agent", BaiduConstants.UA_WEB).get().build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                val json = JSONObject(resp.body?.string() ?: "{}")
                if (json.optInt("errno") != 0) null else json.optJSONObject("result")
            }
        }.getOrNull()
    }

    private fun fetchUid(cookie: String): String? =
        templateVariable(cookie, """["uk"]""")?.optString("uk")?.trim()?.takeIf { it.isNotBlank() && it != "null" }

    private fun fetchUinfo(cookie: String): String? {
        val body = "action=pc_uniyunguanjia_login&timestamp=${System.currentTimeMillis() / 1000}"
        val req = Request.Builder()
            .url("https://pan.baidu.com/api/report/user")
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_WEB)
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .header("X-Requested-With", "XMLHttpRequest")
            .post(body.toRequestBody(FORM))
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                val json = JSONObject(resp.body?.string() ?: "{}")
                if (json.optInt("errno") != 0) null else json.optString("uinfo").takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    private fun fetchFgid(uid: String, fsId: String, path: String, cookie: String): Pair<String, Long>? {
        if (uid.isBlank() || fsId.isBlank() || path.isBlank()) return null
        val url = "https://pan.baidu.com/cms/fgid?method=query&fsid=${enc(fsId)}&uk=${enc(uid)}&path=${enc(path)}"
        val req = Request.Builder().url(url).header("Cookie", cookie).header("User-Agent", BaiduConstants.UA_WEB).get().build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                val json = JSONObject(resp.body?.string() ?: "{}")
                if (json.optInt("error_code", -1) != 0) return@use null
                val fgid = json.optString("fgid").takeIf { it.isNotBlank() } ?: return@use null
                fgid to json.optLong("fsize", -1L)
            }
        }.getOrNull()
    }

    private fun deviceIdentity(cookie: String): Pair<String, String> {
        val bduss = cookieValue(cookie, "BDUSS").orEmpty()
        val digest = BaiduDownloadCrypto.sha256("cloudrip|download|$bduss".toByteArray())
        val devuid = BaiduDownloadCrypto.hex(digest).take(32).uppercase()
        var numeric = 0L
        for (i in 0 until 8) numeric = (numeric shl 8) or (digest[i].toLong() and 0xFF)
        numeric = (numeric and Long.MAX_VALUE).coerceAtLeast(1L)
        return devuid to numeric.toString()
    }

    /** 获取 locatedownload 信息并按需拼 P2P 快照；返回 (specUrl, 明文 CDN URL) */
    suspend fun locate(path: String, fsId: String, cookie: String, fileSize: Long): Result = withContext(Dispatchers.IO) {
        val bduss = cookieValue(cookie, "BDUSS") ?: return@withContext Result(null, null)
        val time = System.currentTimeMillis() / 1000
        val uid = fetchUid(cookie)
        val uinfo = if (uid != null) fetchUinfo(cookie) else null
        val sk = if (uid != null && uinfo != null) BaiduDownloadCrypto.decodeUinfo(uinfo, uid) ?: ByteArray(0) else ByteArray(0)
        val (devuid, deviceId) = if (uid != null) deviceIdentity(cookie) else LEGACY_DEVUID to LEGACY_DEVICE_ID
        val rand = if (uid != null) {
            BaiduDownloadCrypto.makeRand(bduss = bduss, uid = uid, sk = sk, time = time, devuid = devuid)
        } else {
            LEGACY_LOCATEDOWNLOAD_RAND
        }
        val params = linkedMapOf(
            "ant" to "1",
            "app_id" to BaiduConstants.APP_ID,
            "channel" to "00000000000000000000000040000001",
            "check_blue" to "1",
            "clienttype" to "9",
            "deviceid" to deviceId,
            "devuid" to devuid,
            "dpkg" to "1",
            "dsize" to "4194304",
            "dtype" to "1",
            "eck" to "1",
            "ehps" to "1",
            "err_ver" to "1.0",
            "es" to "1",
            "esl" to "1",
            "method" to "locatedownload",
            "open_pflag" to "0",
            "path" to enc(path),
            "rand" to rand,
            "sd" to "0",
            "time" to time.toString(),
            "ver" to "4.0",
            "version" to BaiduConstants.P2P_SDK_VERSION,
            "version_app" to "8.9.7.101",
            "vip" to "0",
        ).toSortedMap()
        val psign = BaiduDownloadCrypto.makePsign(params)
        val query = params.entries.joinToString("&") { "${it.key}=${it.value}" } + "&psign=$psign"
        val req = Request.Builder()
            .url("https://d.pcs.baidu.com/rest/2.0/pcs/file?$query")
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_P2SP)
            .header("Accept", "*/*")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .post("0".toRequestBody(FORM))
            .build()
        val json = runCatching {
            client.newCall(req).execute().use { resp -> JSONObject(resp.body?.string() ?: "{}") }
        }.getOrNull()
        if (json == null || json.optInt("errno", 0) != 0) return@withContext Result(null, null)

        data class Cdn(val url: String, val rank: Int, val encrypt: Int)
        val urls = ArrayList<Cdn>()
        json.optJSONArray("urls")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("url").takeIf { it.isNotBlank() } ?: continue
                urls.add(Cdn(u, o.optInt("rank", Int.MAX_VALUE), o.optInt("encrypt", 1)))
            }
        }
        val plainCdn = urls.asSequence()
            .filter { it.encrypt == 0 && it.url.startsWith("https://", ignoreCase = true) }
            .sortedBy { it.rank }
            .map { it.url }
            .distinct()
            .toList()
        val primaryKey = json.optJSONObject("encrypt_key")?.let(BaiduEncryptKey::fromJson)
        val keyList = ArrayList<BaiduEncryptKey>()
        json.optJSONArray("encrypt_key_list")?.let { arr ->
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { keyList.add(BaiduEncryptKey.fromJson(it)) }
        }
        if (primaryKey != null && keyList.none { it.version == primaryKey.version && it.key == primaryKey.key }) {
            keyList.add(primaryKey)
        }
        val cdnBest = plainCdn.firstOrNull()
        if (uid.isNullOrBlank() || fsId.isBlank() || cdnBest == null) {
            return@withContext Result(null, cdnBest)
        }
        val fgidInfo = fetchFgid(uid, fsId, path, cookie)
            ?: return@withContext Result(null, cdnBest)
        val size = fileSize.takeIf { it > 0L } ?: fgidInfo.second
        if (size <= 0L) return@withContext Result(null, cdnBest)
        val spec = BaiduP2pSpec(
            fgid = fgidInfo.first,
            fsId = fsId,
            uid = uid,
            path = path,
            fileSize = size,
            encryptKeys = keyList,
            sl = json.optLong("sl", 120L),
            fsl = json.optLong("fsl", -1L),
            localTime = time,
            serverTime = json.optLong("timestamp", time),
            devuid = devuid,
            deviceId = deviceId,
            cdnUrls = plainCdn.take(3),
        )
        Result(spec.toUrl(), cdnBest)
    }
}