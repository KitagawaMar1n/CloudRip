package marin.cloudrip.core

import marin.cloudrip.ui.g

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit

/** 分享下载受限（业务码 207）：分享者未开启免登录下载，需要登录后转存再从个人盘取链 */
class GuangYaShareRestrictedException : Exception(g("光鸭这个分享需要登录后才能下载（分享者未开启免登录下载）", "This GuangYa share requires login to download (sharer disabled guest downloads)"))

data class GuangYaLink(val url: String, val size: Long)

/** 光鸭设备标识：deviceId 32 位 hex + deviceSign（wdi10.<32hex><32hex>） */
data class GuangYaDevice(val deviceId: String, val deviceSign: String)

data class GuangYaTokens(val accessToken: String, val refreshToken: String, val expiresIn: Long = 0L)

data class GuangYaAccountInfo(val userId: String, val nickname: String)

data class GuangYaSmsChallenge(val verificationId: String, val isUser: Boolean, val expiresIn: Int)

/** 光鸭人机验证未通过（captcha_required/captcha_invalid），可重试 */
class GuangYaCaptchaException : Exception()

/**
 * 光鸭云盘（guangyapan.com）分享解析（移植自 YunX GuangYaApi，只保留匿名分享：列目录 + 取直链）。
 *
 * - 摘要取标题 → 提取码换分享访问令牌 → 游标翻页列目录 → get_share_download_url 取链；
 * - 业务接口都要求 `did`（32 位 hex 设备号）+ `dt` + 每次重新生成的 `traceparent`，
 *   匿名请求用进程内随机兜底设备号；
 * - 分享下载地址若返回业务码 207（受限分享），要求登录后转存取得 —— 本版本尚未接入光鸭账号登录，
 *   会直接给出明确提示；
 * - 直链是签名 CDN 地址，下载必须带官网 UA + Referer（不带 Cookie/Authorization）。
 */
object GuangYaApi {

    const val API_BASE = "https://api.guangyapan.com"
    const val ACCOUNT_BASE = "https://account.guangyapan.com"
    const val WEB_SITE = "https://www.guangyapan.com"
    const val DOWNLOAD_REFERER = "$WEB_SITE/"
    const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val SHARE_SUMMARY = "$API_BASE/userres/v1/get_share_summary"
    private const val SHARE_ACCESS_TOKEN = "$API_BASE/userres/v1/get_share_access_token"
    private const val SHARE_FILES = "$API_BASE/userres/v1/get_share_page_files_list"
    private const val SHARE_DOWNLOAD = "$API_BASE/userres/v1/get_share_download_url"
    private const val RESTORE_SHARE = "$API_BASE/userres/v1/restore_share"
    private const val FILE_LIST = "$API_BASE/userres/v1/file/get_file_list"
    private const val CREATE_DIR = "$API_BASE/userres/v1/file/create_dir"
    private const val DELETE_FILE = "$API_BASE/userres/v1/file/delete_file"
    private const val RES_DOWNLOAD = "$API_BASE/userres/v1/get_res_download_url"
    private const val TASK_STATUS = "$API_BASE/userres/v1/get_task_status"
    private const val GET_ASSETS = "$API_BASE/assets/v1/get_assets"
    private const val RENAME = "$API_BASE/userres/v1/file/rename"
    private const val PAGE_SIZE = 100
    private const val TASK_DELAY_MS = 750L
    private const val TASK_MAX_POLLS = 80

    // 账号 API（account.guangyapan.com）
    private const val CLIENT_ID = "aMe-8VSlkrbQXpUR"
    private const val CLIENT_VERSION = "0.0.1"
    private const val SDK_VERSION = "9.1.3"
    private const val PROTOCOL_VERSION = "301"
    private const val DEVICE_MODEL = "chrome%2F131.0.0.0"
    private const val DEVICE_NAME = "PC-Chrome"
    private const val OS_VERSION = "Win32"
    private const val PLATFORM_VERSION = "1"
    private const val AUTH_TOKEN = "$ACCOUNT_BASE/v1/auth/token"
    private const val USER_ME = "$ACCOUNT_BASE/v1/user/me"
    private const val CAPTCHA_INIT = "$ACCOUNT_BASE/v1/shield/captcha/init"
    private const val SIGNIN = "$ACCOUNT_BASE/v1/auth/signin"
    private const val SIGNUP = "$ACCOUNT_BASE/v1/auth/signup"
    private const val VERIFICATION = "$ACCOUNT_BASE/v1/auth/verification"
    private const val VERIFICATION_VERIFY = "$ACCOUNT_BASE/v1/auth/verification/verify"

    private val jsonMediaType = "application/json;charset=UTF-8".toMediaType()
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** 匿名分享请求兜底设备号（业务 API 始终需要 did） */
    private val publicDeviceId: String = buildString(32) {
        val rnd = ThreadLocalRandom.current()
        repeat(32) { append("0123456789abcdef"[rnd.nextInt(16)]) }
    }

    private fun newTraceparent(): String {
        val rnd = ThreadLocalRandom.current()
        fun hex(n: Int) = buildString(n) { repeat(n) { append("0123456789abcdef"[rnd.nextInt(16)]) } }
        return "00-${hex(32)}-${hex(16)}-01"
    }

    fun shareIdOf(url: String): String? =
        Regex("""guangyapan\.com/s/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.getOrNull(1)

    // ---------- 分享 ----------

    /** 分享摘要标题（取不到返回 null，不阻塞解析） */
    suspend fun getShareSummary(shareId: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val json = executeJson(
                businessRequest(SHARE_SUMMARY, JSONObject().put("shareId", shareId).toString())
            )
            checkBusiness(json, g("获取光鸭分享信息失败", "Failed to get GuangYa share info"))
            val data = dataOf(json) ?: json
            firstNonBlank(data.optString("title"), data.optString("shareName")).ifBlank { null }
        }.getOrNull()
    }

    /** 提取码换分享访问令牌（code 209 = 提取码错误） */
    suspend fun getShareAccessToken(shareId: String, code: String): String = withContext(Dispatchers.IO) {
        val json = executeJson(
            businessRequest(
                SHARE_ACCESS_TOKEN,
                JSONObject().put("shareId", shareId).put("code", code.ifBlank { "" }).toString(),
            )
        )
        checkBusiness(json, g("获取光鸭分享令牌失败", "Failed to get GuangYa share token"))
        val data = dataOf(json) ?: throw IllegalStateException(g("光鸭分享链接无效或已失效", "GuangYa share link is invalid or expired"))
        firstNonBlank(data.optString("accessToken"), data.optString("access_token"))
            .ifBlank { throw IllegalStateException(g("光鸭分享链接无效或已失效", "GuangYa share link is invalid or expired")) }
    }

    /** 分享列目录一页：返回 (文件列表, 下一页游标 or null) */
    suspend fun listShareFiles(
        accessToken: String,
        parentId: String,
        cursor: String?,
    ): Pair<List<PanFile>, String?> = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("parentId", parentId)
            .put("pageSize", PAGE_SIZE)
            .put("orderBy", 0)
            .put("sortType", 0)
            .put("accessToken", accessToken)
            .apply {
                if (!cursor.isNullOrBlank()) put("cursor", cursor.toLongOrNull() ?: cursor)
            }
        val json = executeJson(businessRequest(SHARE_FILES, body.toString()))
        checkBusiness(json, g("获取光鸭分享文件列表失败", "Failed to get GuangYa share file list"))
        val data = dataOf(json) ?: return@withContext Pair(emptyList(), null)
        val list = parseFileList(listArray(data))
        val next = data.optString("cursor").takeIf { it.isNotBlank() }
        // 翻页判定三级回落：hasMore → total 与游标偏移比较 → 本页满且给了游标
        val hasMore = when {
            data.has("hasMore") -> data.optBoolean("hasMore")
            data.has("total") -> {
                val total = data.optLong("total", 0L)
                val offset = next?.toLongOrNull() ?: list.size.toLong()
                total > 0 && offset < total
            }
            else -> list.size >= PAGE_SIZE && next != null
        }
        Pair(list, if (hasMore) next else null)
    }

    /** 分享取下载地址；业务码 207 抛 [GuangYaShareRestrictedException] */
    suspend fun getShareDownloadUrl(file: PanFile, accessToken: String): GuangYaLink = withContext(Dispatchers.IO) {
        val json = executeJson(
            businessRequest(
                SHARE_DOWNLOAD,
                JSONObject().put("fileId", file.fid).put("accessToken", accessToken).toString(),
            )
        )
        if (json.optString("code") == "207") throw GuangYaShareRestrictedException()
        checkBusiness(json, g("光鸭取下载直链失败", "Failed to get GuangYa direct download link"))
        val data = dataOf(json) ?: throw IllegalStateException(g("光鸭没有返回下载地址", "GuangYa returned no download URL"))
        val url = firstNonBlank(
            data.optString("signedURL"), data.optString("signedUrl"), data.optString("downloadUrl"),
            data.optString("download_url"), data.optString("url"), data.optString("cdnUrl"),
        )
        if (url.isBlank()) throw IllegalStateException(g("光鸭没有返回有效的下载地址", "GuangYa returned no valid download URL"))
        val size = data.optString("size").toLongOrNull() ?: file.size
        GuangYaLink(url = url, size = size)
    }

    /** 分享入口：换令牌、取标题、翻完第一层目录 */
    suspend fun resolve(shareId: String, passcode: String): PanApi.ShareData {
        val token = getShareAccessToken(shareId, passcode)
        val title = getShareSummary(shareId)?.ifBlank { null } ?: g("光鸭分享", "GuangYa share")
        val files = listAll(token, rootId = "")
        return PanApi.ShareData(stoken = token, title = title, files = files, total = files.size)
    }

    /** 翻完某个目录的全部分页 */
    suspend fun listAll(accessToken: String, rootId: String): List<PanFile> {
        val all = ArrayList<PanFile>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        var page = 0
        do {
            val (files, next) = listShareFiles(accessToken, rootId, cursor)
            files.forEach { if (seen.add(it.fid)) all.add(it) }
            cursor = next
            page++
        } while (cursor != null && page < 1000)
        return all
    }


    // ---------- 账号 ----------

    fun newDeviceId(): String = buildString(32) {
        val rnd = ThreadLocalRandom.current()
        repeat(32) { append("0123456789abcdef"[rnd.nextInt(16)]) }
    }

    fun newDeviceSign(deviceId: String): String {
        val rnd = ThreadLocalRandom.current()
        val tail = buildString(32) { repeat(32) { append("0123456789abcdef"[rnd.nextInt(16)]) } }
        return "wdi10.$deviceId$tail"
    }

    fun deviceIdFromSign(deviceSign: String, fallback: String): String {
        val idx = deviceSign.indexOf('.')
        if (idx < 0) return fallback
        val rest = deviceSign.substring(idx + 1)
        return if (rest.length >= 32) rest.substring(0, 32) else fallback
    }

    /** 账号规范化：11 位手机号 → "+86 xxx"；带 +86 的去空格 */
    fun normalizeAccount(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return t
        val digits = t.filter { it.isDigit() }
        return when {
            t.startsWith("+86") -> "+86 " + digits.removePrefix("86")
            t.length == 11 && t.all { it.isDigit() } -> "+86 $t"
            else -> t
        }
    }

    private fun metaFor(account: String): JSONObject = when {
        account.startsWith("+") -> JSONObject().put("phone_number", account)
        account.contains("@") -> JSONObject().put("email", account)
        else -> JSONObject().put("username", account)
    }

    /** 初始化人机验证：token 可为空；url 非空表示必须走网页验证（应用内无法完成） */
    private suspend fun initCaptcha(device: GuangYaDevice, meta: JSONObject, action: String): Pair<String?, String?> =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("client_id", CLIENT_ID)
                .put("action", action)
                .put("device_id", device.deviceId)
                .put("captcha_token", "")
                .put("meta", meta)
            val json = executeJson(accountRequest(CAPTCHA_INIT, body.toString(), device))
            val token = json.optString("captcha_token").takeIf { it.isNotBlank() }
            val url = json.optString("url").takeIf { it.isNotBlank() }
            token to url
        }

    /** 账号密码登录：先初始化人机验证再 signin；仅 captcha 类错误重试（最多 2 次） */
    suspend fun signIn(username: String, password: String, device: GuangYaDevice): GuangYaTokens =
        withContext(Dispatchers.IO) {
            val normalized = normalizeAccount(username)
            val meta = metaFor(normalized)
            var captcha = initCaptcha(device, meta, "POST:/v1/auth/signin")
            var attempt = 0
            while (true) {
                try {
                    return@withContext doSignIn(normalized, password, captcha.first, device)
                } catch (e: GuangYaCaptchaException) {
                    if (attempt >= 2) throw IllegalStateException(g("光鸭人机验证未通过，请稍后重试", "GuangYa captcha failed, please try again later"))
                    attempt++
                    captcha = initCaptcha(device, meta, "POST:/v1/auth/signin")
                }
            }
            @Suppress("UNREACHABLE_CODE")
            throw IllegalStateException(g("光鸭登录失败", "GuangYa sign-in failed"))
        }

    private suspend fun doSignIn(
        username: String,
        password: String,
        captchaToken: String?,
        device: GuangYaDevice,
    ): GuangYaTokens {
        val body = JSONObject()
            .put("client_id", CLIENT_ID)
            .put("username", username)
            .put("password", password)
        val builder = accountRequest(SIGNIN, body.toString(), device)
        if (!captchaToken.isNullOrBlank()) builder.header("X-Captcha-Token", captchaToken)
        val json = executeJson(builder)
        val code = json.optString("code")
        val error = json.optString("error")
        if (code == "captcha_required" || error == "captcha_required" ||
            code == "captcha_invalid" || error == "captcha_invalid"
        ) throw GuangYaCaptchaException()
        if (!isSuccess(json)) throw IllegalStateException(mapSigninError(json, error))
        return parseTokens(json)
    }

    /** 刷新 Token；失败返回 null */
    suspend fun refreshToken(refreshToken: String, device: GuangYaDevice): GuangYaTokens? =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("client_id", CLIENT_ID)
                .put("grant_type", "refresh_token")
                .put("refresh_token", refreshToken)
            val json = executeJson(accountRequest(AUTH_TOKEN, body.toString(), device).header("X-Action", "401"))
            if (!isSuccess(json)) null else runCatching { parseTokens(json) }.getOrNull()
        }

    /** 发送短信验证码：先按发码 action 初始化人机验证，再带 X-Captcha-Token 发码 */
    suspend fun sendSmsCode(phoneNumber: String, device: GuangYaDevice): GuangYaSmsChallenge =
        withContext(Dispatchers.IO) {
            val meta = JSONObject().put("phone_number", phoneNumber)
            var captcha = initCaptcha(device, meta, "POST:/v1/auth/verification")
            if (!captcha.second.isNullOrBlank()) throw IllegalStateException(g("光鸭要求网页人机验证，请改用账号密码登录", "GuangYa requires web captcha verification; sign in with account and password instead"))
            var attempt = 0
            while (true) {
                try {
                    return@withContext doSendSmsCode(phoneNumber, captcha.first, device)
                } catch (e: GuangYaCaptchaException) {
                    if (attempt >= 2) throw IllegalStateException(g("光鸭人机验证未通过，请稍后重试", "GuangYa captcha failed, please try again later"))
                    attempt++
                    captcha = initCaptcha(device, meta, "POST:/v1/auth/verification")
                    if (!captcha.second.isNullOrBlank()) throw IllegalStateException(g("光鸭要求网页人机验证，请改用账号密码登录", "GuangYa requires web captcha verification; sign in with account and password instead"))
                }
            }
            @Suppress("UNREACHABLE_CODE")
            throw IllegalStateException(g("发送验证码失败", "Failed to send verification code"))
        }

    private suspend fun doSendSmsCode(phoneNumber: String, captchaToken: String?, device: GuangYaDevice): GuangYaSmsChallenge {
        val body = JSONObject()
            .put("client_id", CLIENT_ID)
            .put("phone_number", phoneNumber)
            .put("target", "ANY")
        val builder = accountRequest(VERIFICATION, body.toString(), device)
        // 始终带上 X-Captcha-Token（即使为空串）：服务端以该头存在与否判定 no captcha
        builder.header("X-Captcha-Token", captchaToken.orEmpty())
        val json = executeJson(builder)
        val code = json.optString("code")
        val error = json.optString("error")
        if (code == "captcha_required" || error == "captcha_required" ||
            code == "captcha_invalid" || error == "captcha_invalid"
        ) throw GuangYaCaptchaException()
        ensureAccountSuccess(json, g("发送验证码失败", "Failed to send verification code"))
        val verificationId = accountString(json, "verification_id")
        if (verificationId.isBlank()) throw IllegalStateException(g("验证码发送过于频繁，请稍后再试", "Verification code requested too often, please try again later"))
        return GuangYaSmsChallenge(
            verificationId = verificationId,
            isUser = accountBoolean(json, "is_user"),
            expiresIn = accountInt(json, "expires_in", 600).coerceIn(1, 1800),
        )
    }

    /** 校验短信验证码，返回 verification_token */
    suspend fun verifySmsCode(verificationId: String, code: String, device: GuangYaDevice): String =
        withContext(Dispatchers.IO) {
            if (!Regex("^[0-9]{4,8}$").matches(code)) throw IllegalStateException(g("验证码格式不正确", "Invalid verification code format"))
            val body = JSONObject()
                .put("client_id", CLIENT_ID)
                .put("verification_id", verificationId)
                .put("verification_code", code)
            val json = executeJson(accountRequest(VERIFICATION_VERIFY, body.toString(), device))
            ensureAccountSuccess(json, g("验证码不正确或已过期", "Verification code is incorrect or expired"))
            val token = accountString(json, "verification_token")
            if (token.isBlank()) throw IllegalStateException(g("验证码不正确或已过期", "Verification code is incorrect or expired"))
            token
        }

    /** 老用户短信登录 */
    suspend fun smsSignIn(phoneNumber: String, code: String, verificationToken: String, device: GuangYaDevice): GuangYaTokens =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("client_id", CLIENT_ID)
                .put("username", phoneNumber)
                .put("verification_code", code)
                .put("verification_token", verificationToken)
            val json = executeJson(accountRequest(SIGNIN, body.toString(), device))
            ensureAccountSuccess(json, g("验证码登录失败", "SMS sign-in failed"))
            parseTokens(json)
        }

    /** 新用户短信注册（name = 前 3 位 + **** + 后 4 位） */
    suspend fun smsSignUp(phoneNumber: String, name: String, code: String, verificationToken: String, device: GuangYaDevice): GuangYaTokens =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("client_id", CLIENT_ID)
                .put("phone_number", phoneNumber)
                .put("name", name)
                .put("verification_code", code)
                .put("verification_token", verificationToken)
            val json = executeJson(accountRequest(SIGNUP, body.toString(), device))
            ensureAccountSuccess(json, g("注册失败", "Registration failed"))
            parseTokens(json)
        }

    suspend fun fetchAccountInfo(accessToken: String, device: GuangYaDevice): GuangYaAccountInfo? =
        withContext(Dispatchers.IO) {
            runCatching {
                val json = executeJson(accountRequest(USER_ME, null, device, accessToken))
                if (!isSuccess(json)) return@runCatching null
                val userId = firstNonBlank(json.optString("sub"), json.optString("user_id"), json.optString("userId"))
                val nickname = firstNonBlank(
                    json.optString("nickname"), json.optString("nick_name"),
                    json.optString("name"), json.optString("username"),
                )
                if (userId.isBlank()) null else GuangYaAccountInfo(userId, nickname)
            }.getOrNull()
        }

    // ---------- 个人盘（受限分享转存用） ----------

    suspend fun createDir(accessToken: String, parentId: String, name: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("parentId", parentId)
            .put("dirName", name)
            .put("failIfNameExist", true)
        val json = executeJson(businessRequest(CREATE_DIR, body.toString(), accessToken))
        checkBusiness(json, g("光鸭创建临时目录失败", "Failed to create GuangYa temp folder"))
        val data = dataOf(json) ?: throw IllegalStateException(g("光鸭创建临时目录失败", "Failed to create GuangYa temp folder"))
        val id = firstNonBlank(data.optString("fileId"), data.optString("id"))
        if (id.isBlank() || data.optString("resType") == "1") throw IllegalStateException(g("光鸭创建临时目录失败", "Failed to create GuangYa temp folder"))
        id
    }

    suspend fun restoreShare(accountToken: String, shareToken: String, fileIds: List<String>, parentId: String) =
        withContext(Dispatchers.IO) {
            val ids = JSONArray().apply { fileIds.forEach { put(it) } }
            val body = JSONObject()
                .put("accessToken", shareToken)
                .put("fileIds", ids)
                .put("parentId", parentId)
            val json = executeJson(businessRequest(RESTORE_SHARE, body.toString(), accountToken))
            checkBusiness(json, g("光鸭转存分享失败", "Failed to save GuangYa share"))
            val taskId = dataOf(json)?.optString("taskId").orEmpty()
            if (taskId.isNotBlank()) waitTask(accountToken, taskId)
        }

    suspend fun listCloudFiles(accessToken: String, parentId: String): List<PanFile> = withContext(Dispatchers.IO) {
        val all = ArrayList<PanFile>()
        val seen = mutableSetOf<String>()
        var page = 0
        while (page < 1000) {
            val body = JSONObject()
                .put("parentId", parentId)
                .put("pageSize", PAGE_SIZE)
                .put("orderBy", 0)
                .put("sortType", 0)
                .put("page", page)
            val json = executeJson(businessRequest(FILE_LIST, body.toString(), accessToken))
            checkBusiness(json, g("获取光鸭文件列表失败", "Failed to get GuangYa file list"))
            val data = dataOf(json) ?: break
            val list = parseFileList(listArray(data))
            if (list.isEmpty()) break
            var added = 0
            list.forEach { if (seen.add(it.fid)) { all.add(it); added++ } }
            if (added == 0) break
            val total = data.optString("total").toLongOrNull() ?: data.optLong("total", 0L)
            if (total > 0 && all.size >= total) break
            if (total <= 0 && list.size < PAGE_SIZE) break
            page++
        }
        all
    }

    /** 云盘页空间配额：POST /assets/v1/get_assets（totalSpaceSize / usedSpaceSize） */
    suspend fun quota(accessToken: String): CloudQuota? = withContext(Dispatchers.IO) {
        runCatching {
            val json = executeJson(businessRequest(GET_ASSETS, "{}", accessToken))
            checkBusiness(json, g("获取光鸭空间信息失败", "Failed to get GuangYa storage info"))
            val data = dataOf(json) ?: return@runCatching null
            val total = data.optString("totalSpaceSize").toLongOrNull() ?: data.optLong("totalSpaceSize", 0L)
            val used = data.optString("usedSpaceSize").toLongOrNull() ?: data.optLong("usedSpaceSize", 0L)
            if (total <= 0L) null else CloudQuota(used = used, total = total)
        }.getOrNull()
    }

    /** 云盘页重命名：POST /userres/v1/file/rename（有 taskId 则轮询完成） */
    suspend fun renameFile(accessToken: String, fileId: String, newName: String) = withContext(Dispatchers.IO) {
        val body = JSONObject().put("fileId", fileId).put("newName", newName)
        val json = executeJson(businessRequest(RENAME, body.toString(), accessToken))
        checkBusiness(json, g("光鸭重命名失败", "Failed to rename on GuangYa"))
        dataOf(json)?.optString("taskId")?.takeIf { it.isNotBlank() }?.let { waitTask(accessToken, it) }
        Unit
    }

    suspend fun deleteFiles(accessToken: String, fileIds: List<String>) = withContext(Dispatchers.IO) {
        val ids = JSONArray().apply { fileIds.forEach { put(it) } }
        val body = JSONObject().put("fileIds", ids)
        val json = executeJson(businessRequest(DELETE_FILE, body.toString(), accessToken))
        checkBusiness(json, g("光鸭删除文件失败", "Failed to delete file on GuangYa"))
        val taskId = dataOf(json)?.optString("taskId").orEmpty()
        if (taskId.isNotBlank()) runCatching { waitTask(accessToken, taskId) }
        Unit
    }

    suspend fun getDownloadLink(accessToken: String, file: PanFile): GuangYaLink = withContext(Dispatchers.IO) {
        val json = executeJson(businessRequest(RES_DOWNLOAD, JSONObject().put("fileId", file.fid).toString(), accessToken))
        checkBusiness(json, g("光鸭取下载直链失败", "Failed to get GuangYa direct download link"))
        val data = dataOf(json) ?: throw IllegalStateException(g("光鸭没有返回下载地址", "GuangYa returned no download URL"))
        val url = firstNonBlank(
            data.optString("signedURL"), data.optString("signedUrl"), data.optString("downloadUrl"),
            data.optString("download_url"), data.optString("url"), data.optString("cdnUrl"),
        )
        if (url.isBlank()) throw IllegalStateException(g("光鸭没有返回有效的下载地址", "GuangYa returned no valid download URL"))
        val size = data.optString("size").toLongOrNull() ?: file.size
        GuangYaLink(url = url, size = size)
    }

    suspend fun waitTask(accessToken: String, taskId: String): Unit = withContext(Dispatchers.IO) {
        delay(TASK_DELAY_MS)
        repeat(TASK_MAX_POLLS) {
            val json = executeJson(businessRequest(TASK_STATUS, JSONObject().put("taskId", taskId).toString(), accessToken))
            checkBusiness(json, g("光鸭查询任务状态失败", "Failed to query GuangYa task status"))
            val data = dataOf(json) ?: return@repeat
            val status = data.optInt("status", 0)
            val detail = data.optJSONObject("detail")
            val detailCode = detail?.optInt("code", 0) ?: 0
            when {
                status == 2 && detailCode == 0 -> return@withContext
                status == 3 || (status == 2 && detailCode != 0) ->
                    throw IllegalStateException(detail?.optString("msg").orEmpty().ifBlank { g("光鸭操作失败", "GuangYa operation failed") })
            }
            delay(TASK_DELAY_MS)
        }
        throw IllegalStateException(g("光鸭操作超时，请稍后重试", "GuangYa operation timed out, please try again later"))
    }

    /**
     * 受限分享取链：在个人盘根目录建临时目录 → restore_share 转存 → 轮询同名文件出现 →
     * 从个人盘取直链。返回 (直链, 临时目录 id)，下载完成后由下载引擎调用 [deleteFiles] 清理临时目录。
     */
    suspend fun transferAndGetLink(
        shareId: String,
        passcode: String,
        shareToken: String,
        file: PanFile,
        accountToken: String,
    ): Pair<GuangYaLink, String> {
        val folderName = "CloudRip临时转存_${UUID.randomUUID().toString().take(8)}"
        val folderId = createDir(accountToken, "", folderName)
        try {
            restoreShare(accountToken, shareToken, listOf(file.fid), folderId)
            val target = pollCopiedFile(accountToken, folderId, file)
            val link = getDownloadLink(accountToken, target)
            return link to folderId
        } catch (e: Exception) {
            runCatching { deleteFiles(accountToken, listOf(folderId)) }
            throw e
        }
    }

    private suspend fun pollCopiedFile(accountToken: String, folderId: String, source: PanFile): PanFile {
        repeat(30) {
            delay(TASK_DELAY_MS)
            val files = runCatching { listCloudFiles(accountToken, folderId) }.getOrDefault(emptyList())
            val matches = files.filter { !it.isDir && it.name == source.name }
            if (matches.size > 1) throw IllegalStateException(g("光鸭临时目录里出现同名文件，无法确认转存结果", "A same-name file appeared in the GuangYa temp folder; cannot confirm the save result"))
            val target = matches.firstOrNull()
            if (target != null) {
                if (source.size > 0 && target.size > 0 && source.size != target.size) {
                    throw IllegalStateException(g("光鸭转存后文件大小不一致", "File size mismatch after saving to GuangYa"))
                }
                return target
            }
        }
        throw IllegalStateException(g("光鸭转存后未在账户里看到目标文件，请稍后重试", "Target file not found in the account after saving; try again later"))
    }

    private fun parseTokens(json: JSONObject): GuangYaTokens {
        val data = json.optJSONObject("data") ?: json
        val access = firstNonBlank(data.optString("access_token"), data.optString("accessToken"))
        if (access.isBlank()) throw IllegalStateException(g("光鸭登录失败", "GuangYa sign-in failed"))
        val refresh = firstNonBlank(data.optString("refresh_token"), data.optString("refreshToken"))
        return GuangYaTokens(access, refresh, expiresInSeconds(data))
    }

    private fun expiresInSeconds(data: JSONObject): Long {
        val now = System.currentTimeMillis()
        val direct = when (val value = data.opt("expires_in")) {
            is Number -> value.toLong()
            null -> 0L
            else -> value.toString().toLongOrNull() ?: 0L
        }
        if (direct > 0) return direct.coerceAtMost(31_536_000L)
        val absolute = data.opt("expire_time") ?: data.opt("expires_at") ?: return 0L
        val value = when (absolute) {
            is Number -> absolute.toLong()
            else -> absolute.toString().toLongOrNull() ?: return 0L
        }
        if (value <= 0) return 0L
        val millis = if (value > 1_000_000_000_000L) value else value * 1000L
        return ((millis - now) / 1000L).coerceIn(0L, 31_536_000L)
    }

    private fun accountNode(json: JSONObject): JSONObject = json.optJSONObject("data") ?: json

    private fun accountString(json: JSONObject, key: String): String {
        val node = accountNode(json)
        val nested = node.optString(key)
        if (nested.isNotBlank()) return nested
        return if (node !== json) json.optString(key) else ""
    }

    private fun accountBoolean(json: JSONObject, key: String): Boolean {
        val node = accountNode(json)
        return node.optBoolean(key, json.optBoolean(key, false))
    }

    private fun accountInt(json: JSONObject, key: String, default: Int): Int {
        val node = accountNode(json)
        return node.optString(key).toIntOrNull() ?: json.optString(key).toIntOrNull() ?: default
    }

    private fun ensureAccountSuccess(json: JSONObject, fallback: String) {
        if (isSuccess(json)) return
        val code = json.optString("code").ifBlank { json.optString("error") }
        val serverMsg = firstNonBlank(json.optString("msg"), json.optString("message"), json.optString("error_description"))
        val mapped = when {
            serverMsg.contains("captcha", ignoreCase = true) || code.contains("captcha", ignoreCase = true) ->
                g("光鸭人机验证未通过，请稍后重试", "GuangYa captcha failed, please try again later")
            code.contains("frequent", ignoreCase = true) || code == "429" || serverMsg.contains("频繁") ->
                g("操作过于频繁，请稍后再试", "Too many requests, please try again later")
            code.contains("verification", ignoreCase = true) || code.contains("code", ignoreCase = true) ||
                serverMsg.contains("验证码") -> g("验证码不正确或已过期", "Verification code is incorrect or expired")
            else -> serverMsg.ifBlank { fallback }
        }
        throw IllegalStateException(mapped)
    }

    private fun mapSigninError(json: JSONObject, error: String): String {
        val code = json.optString("code").ifBlank { error }
        val serverMsg = firstNonBlank(json.optString("msg"), json.optString("message"), json.optString("error_description"))
        return when (code) {
            "too_many_requests" -> g("登录过于频繁，请稍后再试", "Too many sign-in attempts, please try again later")
            "invalid_password", "invalid_account_or_password", "invalid_credentials", "unauthenticated", "user_not_found" ->
                g("账号或密码不正确", "Incorrect account or password")
            "password_required", "password_not_set" -> g("该账号未设置密码，请改用短信验证码登录", "This account has no password; sign in with SMS code instead")
            "verification_required", "verification_code_required" -> g("该账号需要短信验证码验证，请改用短信登录", "This account requires SMS verification; sign in with SMS instead")
            else -> serverMsg.ifBlank { g("光鸭登录失败", "GuangYa sign-in failed") }
        }
    }

    private fun accountRequest(
        url: String,
        body: String?,
        device: GuangYaDevice,
        token: String? = null,
    ): Request.Builder {
        val deviceId = deviceIdFromSign(device.deviceSign, device.deviceId)
        val builder = Request.Builder()
            .url(url)
            .header("X-Client-Id", CLIENT_ID)
            .header("X-Client-Version", CLIENT_VERSION)
            .header("X-Device-Id", URLEncoder.encode(deviceId, "UTF-8"))
            .header("X-Device-Model", DEVICE_MODEL)
            .header("X-Device-Name", DEVICE_NAME)
            .header("X-Device-Sign", URLEncoder.encode(device.deviceSign, "UTF-8"))
            .header("X-Os-Version", OS_VERSION)
            .header("X-Platform-Version", PLATFORM_VERSION)
            .header("X-Protocol-Version", PROTOCOL_VERSION)
            .header("X-Sdk-Version", SDK_VERSION)
            .header("Accept", "application/json, text/plain, */*")
            .header("Origin", WEB_SITE)
            .header("Referer", "$WEB_SITE/")
            .header("Accept-Language", "zh-CN")
            .header("User-Agent", WEB_UA)
        if (!token.isNullOrBlank()) builder.header("Authorization", "Bearer $token")
        return if (body == null) {
            builder.get()
        } else {
            builder.header("Content-Type", "application/json").post(body.toRequestBody(jsonMediaType))
        }
    }

    // ---------- 内部 ----------

    private fun parseFileList(arr: JSONArray?): List<PanFile> {
        if (arr == null) return emptyList()
        val out = ArrayList<PanFile>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val fid = firstNonBlank(
                item.optString("fileId"), item.optString("file_id"), item.optString("id"),
                item.optString("resId"), item.optString("resourceId"),
            )
            if (fid.isBlank()) continue
            val name = firstNonBlank(
                item.optString("fileName"), item.optString("name"), item.optString("filename"),
                item.optString("dirName"), item.optString("title"),
            )
            val size = firstNonBlank(item.optString("fileSize"), item.optString("size"), item.optString("file_size"))
                .toLongOrNull() ?: 0L
            val resType = item.optString("resType")
            val dirType = item.optString("dirType")
            val isDir = when (resType) {
                "2" -> true
                "1" -> false
                else -> item.optBoolean("isDir") || item.optBoolean("isdir") || item.optBoolean("dir") ||
                    item.optBoolean("isFolder") || item.optBoolean("folder") ||
                    item.optString("dirName").isNotBlank() ||
                    item.optString("type").lowercase() in setOf("folder", "dir", "directory", "0") ||
                    item.optString("fileType").lowercase() in setOf("folder", "dir", "directory", "0") ||
                    (!name.contains('.') && dirType == "1")
            }
            out.add(PanFile(fid = fid, name = if (isDir) name.ifBlank { g("未命名文件夹", "Untitled folder") } else name.ifBlank { g("未命名", "Unnamed") }, size = size, isDir = isDir, fidToken = ""))
        }
        return out
    }

    private fun listArray(data: JSONObject): JSONArray? =
        data.optJSONArray("list")
            ?: data.optJSONArray("items")
            ?: data.optJSONArray("files")
            ?: data.optJSONArray("records")
            ?: data.optJSONArray("content")

    private fun businessRequest(url: String, body: String, token: String? = null): Request.Builder {
        val b = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/plain, */*")
            .header("Content-Type", "application/json")
            .header("User-Agent", WEB_UA)
            .header("Origin", WEB_SITE)
            .header("Referer", DOWNLOAD_REFERER)
            .header("dt", "4")
            .header("traceparent", newTraceparent())
            .header("did", publicDeviceId)
            .post(body.toRequestBody(jsonMediaType))
        if (!token.isNullOrBlank()) b.header("Authorization", "Bearer $token")
        return b
    }

    private suspend fun executeJson(request: Request.Builder): JSONObject = withContext(Dispatchers.IO) {
        client.newCall(request.build()).execute().use { response ->
            val body = response.body?.string()
            if (body.isNullOrBlank()) {
                throw IllegalStateException(
                    if (!response.isSuccessful) g("请求失败：HTTP ${response.code}", "Request failed: HTTP ${response.code}") else g("服务器返回为空", "Server returned empty response")
                )
            }
            val json = runCatching { JSONObject(body) }.getOrElse {
                throw IllegalStateException(g("光鸭返回异常（HTTP ${response.code}）", "GuangYa returned an error (HTTP ${response.code})"))
            }
            json
        }
    }

    private fun checkBusiness(json: JSONObject, fallback: String) {
        if (isSuccess(json)) return
        val code = json.optString("code")
        val serverMsg = firstNonBlank(json.optString("msg"), json.optString("message"), json.optString("error_description"))
        val mapped = when (code) {
            "209" -> g("光鸭提取码不正确", "Incorrect GuangYa passcode")
            "200", "201", "202" -> g("光鸭分享不存在或已失效", "GuangYa share does not exist or has expired")
            "205", "206", "207", "504" -> g("光鸭分享下载受限（分享者未开启免登录下载）", "GuangYa share download restricted (sharer disabled guest downloads)")
            else -> null
        }
        throw IllegalStateException(mapped ?: serverMsg.ifBlank { if (code.isNotBlank()) "$fallback（$code）" else fallback })
    }

    private fun isSuccess(json: JSONObject): Boolean {
        if (json.optBoolean("success", true).not()) return false
        if (json.optString("error").isNotBlank()) return false
        val code = json.optString("code")
        return code.isBlank() || code == "0"
    }

    private fun dataOf(json: JSONObject): JSONObject? =
        json.optJSONObject("data") ?: json.takeIf { it.length() > 0 }

    private fun firstNonBlank(vararg values: String): String =
        values.firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()

    // ---------- 上传（OSS 临时凭据直传，OSS V1 签名） ----------

    private const val UPLOAD_TOKEN = "$API_BASE/nd.bizuserres.s/v1/get_res_center_token"
    private const val UPLOAD_TASK_INFO = "$API_BASE/nd.bizuserres.s/v1/file/get_info_by_task_id"
    private val UPLOAD_PENDING_CODES = setOf("145", "146", "147", "155", "163")
    private const val UPLOAD_POLL_MAX = 180

    private val uploadClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private class OssResp(val code: Int, val etag: String, val body: String) {
        val ok: Boolean get() = code in 200..299
    }

    private class OssFileBody(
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

    private class OssBytesBody(private val bytes: ByteArray, private val type: okhttp3.MediaType) : okhttp3.RequestBody() {
        override fun contentType(): okhttp3.MediaType = type
        override fun contentLength(): Long = bytes.size.toLong()
        override fun writeTo(sink: okio.BufferedSink) { sink.write(bytes) }
    }

    private fun ossHttpDate(): String {
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
        return fmt.format(java.util.Date())
    }

    private fun ossEscape(raw: String): String {
        val digits = "0123456789ABCDEF"
        val builder = StringBuilder()
        for (byte in raw.toByteArray(Charsets.UTF_8)) {
            val v = byte.toInt() and 0xFF
            val safe = v in 'A'.code..'Z'.code || v in 'a'.code..'z'.code || v in '0'.code..'9'.code ||
                v == '-'.code || v == '.'.code || v == '_'.code || v == '~'.code
            if (safe) builder.append(v.toChar())
            else builder.append('%').append(digits[v ushr 4]).append(digits[v and 0x0F])
        }
        return builder.toString()
    }

    private fun ossXmlError(body: String): Boolean =
        Regex("<(?:[\\w-]+:)?Error(?:\\s|>)").containsMatchIn(body)

    private fun ossXmlValue(body: String, tag: String): String {
        val match = Regex("<$tag>([\\s\\S]*?)</$tag>").find(body)?.groupValues?.get(1) ?: ""
        return match.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&amp;", "&")
    }

    private fun ossCompleteXml(etags: List<String>): String = buildString {
        append("<CompleteMultipartUpload>")
        etags.forEachIndexed { index, etag ->
            append("<Part><PartNumber>").append(index + 1).append("</PartNumber><ETag>")
            append(etag.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")).append("</ETag></Part>")
        }
        append("</CompleteMultipartUpload>")
    }

    private fun md5HexOf(file: java.io.File): String {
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
     * 光鸭上传：`get_res_center_token`（整文件 MD5 建任务，code=156 秒传）→ OSS 临时凭据直传
     * （V1 签名；单分片 PUT，大文件 `?uploads` 初始化 → 分片 PUT → 合并）→ 轮询 `get_info_by_task_id`
     * 等异步校验拿到 fileId。
     */
    suspend fun upload(accessToken: String, parentId: String, file: java.io.File, name: String): String =
        withContext(Dispatchers.IO) {
            val size = file.length()
            if (size <= 0L) throw IllegalStateException(g("光鸭不支持上传空文件", "GuangYa does not support uploading empty files"))
            val md5 = md5HexOf(file)
            val body = JSONObject()
                .put("capacity", 2)
                .put("name", name)
                .put("parentId", parentId)
                .put("res", JSONObject().put("fileSize", size).put("md5", md5))
            val json = executeJson(businessRequest(UPLOAD_TOKEN, body.toString(), accessToken))
            val code = json.optString("code")
            if (code != "156") checkBusiness(json, g("光鸭创建上传任务失败", "Failed to create GuangYa upload task"))
            val data = dataOf(json) ?: throw IllegalStateException(g("光鸭上传任务未创建", "GuangYa upload task was not created"))
            val taskId = data.optString("taskId")
            if (taskId.isBlank()) throw IllegalStateException(g("光鸭上传任务未创建", "GuangYa upload task was not created"))
            if (code != "156") {
                fun field(key: String): String =
                    data.optString(key).ifBlank { data.optJSONObject("creds")?.optString(key).orEmpty() }
                ossPut(
                    endpoint = data.optString("fullEndPoint").ifBlank { data.optString("endPoint") },
                    bucket = data.optString("bucketName"),
                    objectKey = data.optString("objectPath"),
                    accessKey = field("accessKeyID").ifBlank { field("accessKeyId") },
                    secretKey = field("secretAccessKey"),
                    securityToken = field("sessionToken"),
                    file = file,
                )
            }
            repeat(UPLOAD_POLL_MAX) {
                val status = executeJson(
                    businessRequest(UPLOAD_TASK_INFO, JSONObject().put("taskId", taskId).toString(), accessToken)
                )
                val fileId = dataOf(status)?.optString("fileId").orEmpty()
                if (fileId.isNotBlank()) return@withContext fileId
                val statusCode = status.optString("code")
                if (statusCode.isNotBlank() && statusCode != "0" && statusCode !in UPLOAD_PENDING_CODES) {
                    checkBusiness(status, g("光鸭查询上传进度失败", "Failed to query GuangYa upload progress"))
                }
                delay(1000L)
            }
            throw IllegalStateException(g("光鸭上传后校验超时，请稍后刷新目录查看", "Timed out verifying the upload; refresh the folder later"))
        }

    private fun ossPut(
        endpoint: String,
        bucket: String,
        objectKey: String,
        accessKey: String,
        secretKey: String,
        securityToken: String,
        file: java.io.File,
    ) {
        if (endpoint.isBlank() || bucket.isBlank() || objectKey.isBlank() || accessKey.isBlank() || secretKey.isBlank()) {
            throw IllegalStateException(g("光鸭上传凭证不完整", "Incomplete GuangYa upload credentials"))
        }
        var base = endpoint.trim()
        if (!base.startsWith("http://") && !base.startsWith("https://")) base = "https://$base"
        val schemeEnd = base.indexOf("://") + 3
        val originRest = base.substring(schemeEnd).trimEnd('/')
        val host = originRest.substringBefore('/')
        val finalHost = if (host.startsWith("$bucket.")) host else "$bucket.$host"
        val baseUrl = base.substring(0, schemeEnd) + finalHost
        val objectPath = objectKey.split('/').joinToString("/") { ossEscape(it) }
        val url = "$baseUrl/$objectPath"

        fun signature(method: String, type: String, date: String, canonical: String): String {
            val tokenPart = if (securityToken.isBlank()) "" else "x-oss-security-token:$securityToken\n"
            val toSign = "$method\n\n$type\n$date\n$tokenPart/$bucket/$objectKey$canonical"
            val mac = javax.crypto.Mac.getInstance("HmacSHA1")
            mac.init(javax.crypto.spec.SecretKeySpec(secretKey.toByteArray(Charsets.UTF_8), "HmacSHA1"))
            val sig = android.util.Base64.encodeToString(
                mac.doFinal(toSign.toByteArray(Charsets.UTF_8)), android.util.Base64.NO_WRAP,
            )
            return "OSS $accessKey:$sig"
        }

        fun request(
            method: String,
            params: Map<String, String> = emptyMap(),
            body: String? = null,
            start: Long? = null,
            end: Long? = null,
        ): OssResp {
            val date = ossHttpDate()
            val type = if (start == null) "application/xml" else "application/octet-stream"
            val canonicalQuery = params.keys.sorted().joinToString("&") { key ->
                val value = params.getValue(key)
                if (value.isEmpty()) ossEscape(key) else "${ossEscape(key)}=${ossEscape(value)}"
            }
            val canonical = if (canonicalQuery.isEmpty()) "" else "?$canonicalQuery"
            val builder = Request.Builder()
                .url(if (canonicalQuery.isEmpty()) url else "$url?$canonicalQuery")
                .header("Authorization", signature(method, type, date, canonical))
                .header("Date", date)
                .header("Content-Type", type)
            if (securityToken.isNotBlank()) builder.header("x-oss-security-token", securityToken)
            val bodyObj: okhttp3.RequestBody = if (start == null) {
                OssBytesBody((body ?: "").toByteArray(Charsets.UTF_8), type.toMediaType())
            } else {
                OssFileBody(file, start, end!! - start, type.toMediaType())
            }
            uploadClient.newCall(builder.method(method, bodyObj).build()).execute().use { resp ->
                return OssResp(resp.code, resp.header("ETag").orEmpty(), resp.body?.string().orEmpty())
            }
        }

        val size = file.length()
        if (size == 0L) {
            val r = request("PUT", start = 0L, end = 0L)
            if (!r.ok || ossXmlError(r.body)) throw IllegalStateException(g("光鸭上传失败（HTTP ${r.code}）", "GuangYa upload failed (HTTP ${r.code})"))
            return
        }
        val partSize = maxOf(8L * 1024 * 1024, (size + 8999) / 9000)
        if (size <= partSize) {
            val r = request("PUT", start = 0L, end = size)
            if (!r.ok || ossXmlError(r.body)) throw IllegalStateException(g("光鸭上传失败（HTTP ${r.code}）", "GuangYa upload failed (HTTP ${r.code})"))
            return
        }
        val init = request("POST", params = mapOf("uploads" to ""))
        if (!init.ok || ossXmlError(init.body)) throw IllegalStateException(g("光鸭创建分片任务失败（HTTP ${init.code}）", "Failed to create GuangYa multipart task (HTTP ${init.code})"))
        val uploadId = ossXmlValue(init.body, "UploadId")
        if (uploadId.isBlank()) throw IllegalStateException(g("光鸭未返回分片任务 ID", "GuangYa returned no multipart task ID"))
        var completed = false
        try {
            val etags = ArrayList<String>()
            var offset = 0L
            while (offset < size) {
                val stop = minOf(size, offset + partSize)
                val r = request(
                    "PUT",
                    params = mapOf("partNumber" to (etags.size + 1).toString(), "uploadId" to uploadId),
                    start = offset,
                    end = stop,
                )
                if (!r.ok) throw IllegalStateException(g("光鸭分片上传失败（HTTP ${r.code}）", "GuangYa multipart upload failed (HTTP ${r.code})"))
                if (r.etag.isBlank()) throw IllegalStateException(g("光鸭分片上传未返回 ETag", "GuangYa multipart upload returned no ETag"))
                etags.add(r.etag)
                offset = stop
            }
            val merged = request("POST", params = mapOf("uploadId" to uploadId), body = ossCompleteXml(etags))
            if (!merged.ok || ossXmlError(merged.body)) throw IllegalStateException(g("光鸭合并分片失败（HTTP ${merged.code}）", "Failed to merge GuangYa parts (HTTP ${merged.code})"))
            completed = true
        } finally {
            if (!completed) runCatching { request("DELETE", params = mapOf("uploadId" to uploadId)) }
        }
    }
}
