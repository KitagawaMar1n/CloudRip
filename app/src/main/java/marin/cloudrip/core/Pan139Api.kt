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
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 139（移动云盘）分享解析。
 * - 列目录：匿名即可，请求/响应 body 都是 AES-192-CBC（key 固定，随机 IV 前置 base64）。
 * - 取直链：dlFromOutLinkV3，需要登录态 Cookie 里的 authorization（Basic）并做 mcloud-sign 签名。
 */
object Pan139Api {

    private const val LIST_URL =
        "https://share-kd-njs.yun.139.com/yun-share/richlifeApp/devapp/IOutLink/getOutLinkInfoV6"
    private const val DL_URL =
        "https://share-kd-njs.yun.139.com/yun-share/richlifeApp/devapp/IOutLink/dlFromOutLinkV3"

    private const val SHARE_MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/150.0.0.0 Mobile Safari/537.36"
    private const val SHARE_X_DEVICEINFO = "||3|12.27.0|||||chrome 150.0.0.0|360X444|zh-cn|||"
    private const val SHARE_X_HUAWEI_CHANNELSRC = "10245500"
    private const val SHARE_X_MM_SOURCE = "0002"

    private val KEY = "PVGDwmcvfs1uV3d1".toByteArray(Charsets.UTF_8)

    private val JSON = "application/json;charset=UTF-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    // ---- AES-CBC / PKCS5，IV 前置 base64 ----

    private fun encryptBody(plain: String): String {
        val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(KEY, "AES"), IvParameterSpec(iv))
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + ct, Base64.NO_WRAP)
    }

    private fun decryptBody(b64: String): String {
        val raw = Base64.decode(b64.trim(), Base64.DEFAULT)
        if (raw.size <= 16) throw IllegalArgumentException("bad cipher")
        val iv = raw.copyOfRange(0, 16)
        val ct = raw.copyOfRange(16, raw.size)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(KEY, "AES"), IvParameterSpec(iv))
        var d = cipher.doFinal(ct)
        if (d.size > 2 && d[0] == 0x1f.toByte() && d[1] == 0x8b.toByte()) {
            d = GZIPInputStream(ByteArrayInputStream(d)).use { it.readBytes() }
        }
        return String(d, Charsets.UTF_8)
    }

    private fun parseResponse(text: String): JSONObject =
        runCatching { JSONObject(decryptBody(text)) }.getOrElse { JSONObject(text) }

    // ---- 签名 ----

    private fun md5(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    /** 与 JS encodeURIComponent 一致 */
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

    /** mcloud-sign: ts,rand16,sign；sign = md5(md5(b64(sorted(encodeURIComponent(body)))) + md5(ts:rand)).upper */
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

    // ---- Cookie 工具 ----

    /** 网页登录态需要保留的 Cookie 字段 */
    val KEEP_KEYS = setOf(
        "Os_SSo_Sid", "RMKEY", "UserData", "Login_UserNumber",
        "_139_index_isLoginType", "UUIDToken", "JSESSIONID",
        "areaCode8011", "provCode8011",
        "authorization", "auth_token", "token", "ud_id",
        "ORCHES-I-ACCOUNT-SIMPLIFY", "ORCHES-I-ACCOUNT-ENCRYPT", "nation_code",
        "platform", "cutover_status", "isUserDomainError", "a_k", "skey", "WT_FPC",
    )

    fun isValidCookie(cookie: String?): Boolean {
        if (cookie.isNullOrBlank()) return false
        val kvs = cookie.split(";").map { it.trim() }
        if (kvs.any { it.startsWith("authorization=") && it.length > "authorization=".length }) return true
        val hasSso = kvs.any { it.startsWith("Os_SSo_Sid=") && it.length > "Os_SSo_Sid=".length }
        val hasRmkey = kvs.any { it.startsWith("RMKEY=") && it.length > "RMKEY=".length }
        return hasSso && hasRmkey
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
                String(
                    Base64.decode(auth.removePrefix("Basic").trim(), Base64.DEFAULT),
                    Charsets.UTF_8,
                ).split(":").getOrNull(1)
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

    // ---- 列目录 ----

    private fun listSync(linkId: String, passcode: String, pcaId: String): JSONObject {
        val reqJson = JSONObject()
            .put("account", "")
            .put("linkID", linkId)
            .put("passwd", passcode)
            .put("caSrt", 1)
            .put("coSrt", 1)
            .put("srtDr", 0)
            .put("bNum", 1)
            .put("pCaID", pcaId)
            .put("eNum", 200)
        val plain = JSONObject().put("getOutLinkInfoReq", reqJson).toString()
        val req = Request.Builder()
            .url(LIST_URL)
            .header("hcy-cool-flag", "1")
            .header("x-deviceinfo", SHARE_X_DEVICEINFO)
            .header("x-huawei-channelsrc", SHARE_X_HUAWEI_CHANNELSRC)
            .header("x-mm-source", SHARE_X_MM_SOURCE)
            .header("Content-Type", "application/json;charset=UTF-8")
            .header("User-Agent", SHARE_MOBILE_UA)
            .header("Origin", "https://yun.139.com")
            .header("Referer", "https://yun.139.com/")
            .header("Accept", "application/json, text/plain, */*")
            .post(encryptBody(plain).toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = runCatching { parseResponse(text) }.getOrElse {
                throw PanException(g("服务器返回异常（HTTP ${resp.code}）", "Server returned an error (HTTP ${resp.code})"))
            }
            val resultCode = json.optString("resultCode")
            if (resultCode.isNotBlank() && resultCode != "0") {
                val desc = json.optString("desc")
                throw PanException(
                    when {
                        desc.contains("提取码") || desc.contains("密码") || resultCode == "9188" -> g("提取码不正确，请检查后重试", "Incorrect passcode, please check and try again")
                        desc.contains("过期") || desc.contains("失效") || desc.contains("不存在") -> g("分享不存在或已失效", "Share does not exist or has expired")
                        desc.isNotBlank() -> desc
                        else -> g("接口返回错误（$resultCode）", "API returned error ($resultCode)")
                    }
                )
            }
            if (!json.optBoolean("success", true)) {
                throw PanException(json.optString("desc").ifBlank { g("接口返回错误", "API returned error") })
            }
            return json
        }
    }

    private fun parseFiles(data: JSONObject): List<PanFile> {
        val out = ArrayList<PanFile>()
        data.optJSONArray("caLst")?.let { ca ->
            for (i in 0 until ca.length()) {
                val o = ca.optJSONObject(i) ?: continue
                out.add(
                    PanFile(
                        fid = o.optString("caID"),
                        name = o.optString("caName").ifBlank { g("未命名", "Unnamed") },
                        size = 0L,
                        isDir = true,
                        fidToken = "",
                    )
                )
            }
        }
        data.optJSONArray("coLst")?.let { co ->
            for (i in 0 until co.length()) {
                val o = co.optJSONObject(i) ?: continue
                out.add(
                    PanFile(
                        fid = o.optString("coID"),
                        name = o.optString("coName").ifBlank { g("未命名", "Unnamed") },
                        size = o.optLong("coSize", 0L),
                        isDir = o.optInt("coType", 1) == 2,
                        fidToken = "",
                    )
                )
            }
        }
        return out
    }

    suspend fun resolve(linkId: String, passcode: String): PanApi.ShareData = withContext(Dispatchers.IO) {
        val json = listSync(linkId, passcode, "root")
        val data = json.optJSONObject("data") ?: throw PanException(g("返回数据为空", "Empty response data"))
        val files = parseFiles(data)
        PanApi.ShareData(
            stoken = "",
            title = data.optString("lkName").ifBlank { g("139 网盘分享", "139 Drive share") },
            files = files,
            total = files.size,
        )
    }

    suspend fun listAll(linkId: String, passcode: String, pcaId: String): Pair<List<PanFile>, Int> =
        withContext(Dispatchers.IO) {
            val json = listSync(linkId, passcode, pcaId.ifBlank { "root" })
            val data = json.optJSONObject("data") ?: return@withContext emptyList<PanFile>() to 0
            val files = parseFiles(data)
            files to files.size
        }

    // ---- 取直链 ----

    suspend fun downloadUrl(linkId: String, file: PanFile, cookie: String): PanApi.DownloadLink =
        withContext(Dispatchers.IO) {
            val authorization = authorizationOf(cookie)
            if (authorization.isNullOrBlank()) {
                throw PanException(g("139 云盘登录态缺少 authorization，请到「账号」页重新粘贴 Cookie", "139 Drive login is missing authorization; paste the Cookie again on the Account tab"))
            }
            val account = accountOf(cookie)
            val reqV3 = JSONObject()
                .put("account", account)
                .put("linkID", linkId)
                .put("coIDLst", JSONObject().put("item", JSONArray().put(file.fid)))
                .put("commonAccountInfo", JSONObject().put("account", account).put("accountType", 1))
            val plain = JSONObject().put("dlFromOutLinkReqV3", reqV3).toString()
            val req = Request.Builder()
                .url(DL_URL)
                .header("Authorization", authorization)
                .header("hcy-cool-flag", "1")
                .header("x-deviceinfo", SHARE_X_DEVICEINFO)
                .header("x-huawei-channelsrc", SHARE_X_HUAWEI_CHANNELSRC)
                .header("x-mm-source", SHARE_X_MM_SOURCE)
                .header("mcloud-sign", signHeader(plain))
                .header("Content-Type", "application/json;charset=UTF-8")
                .header("User-Agent", SHARE_MOBILE_UA)
                .header("Origin", "https://yun.139.com")
                .header("Referer", "https://yun.139.com/")
                .header("Accept", "application/json, text/plain, */*")
                .post(encryptBody(plain).toRequestBody(JSON))
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val json = runCatching { parseResponse(text) }.getOrElse {
                    throw PanException(g("服务器返回异常（HTTP ${resp.code}）", "Server returned an error (HTTP ${resp.code})"))
                }
                val resultCode = json.optString("resultCode")
                if (resultCode.isNotBlank() && resultCode != "0") {
                    val desc = json.optString("desc")
                    throw PanException(
                        when {
                            resultCode == "200000401" || desc.contains("鉴权") ->
                                g("需要登录 139 云盘账号后才能取直链（到「账号」页粘贴 Cookie）", "Sign in to your 139 Drive account to get a direct link (paste the Cookie on the Account tab)")
                            desc.isNotBlank() -> desc
                            else -> g("取下载链接失败（$resultCode）", "Failed to get download URL ($resultCode)")
                        }
                    )
                }
                val url = json.optJSONObject("data")?.optString("redrUrl").orEmpty()
                if (url.isBlank()) throw PanException(g("没有拿到下载地址", "No download URL returned"))
                PanApi.DownloadLink(
                    url = url,
                    headers = mapOf(
                        "User-Agent" to SHARE_MOBILE_UA,
                        "Referer" to "https://yun.139.com/",
                    ),
                )
            }
        }

    }