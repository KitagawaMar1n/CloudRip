package marin.cloudrip.download

import marin.cloudrip.ui.g

import android.util.Log
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 移植 BaiduP2pDownloader 时用到的本地工具/文案占位：
 * 把 YunX 的 R.string / AppStrings / DiagnosticLog / LogRedactor / HttpClients / HttpRangePolicy
 * 在本包内提供等价实现，避免改动下载器主体逻辑。
 */
internal object R {
    object string {
        const val ed_baidu_p2p_bytes_mismatch = 1
        const val ed_baidu_p2p_cdn_failed = 2
        const val ed_baidu_p2p_cdn_md5 = 3
        const val ed_baidu_p2p_connect_failed = 4
        const val ed_baidu_p2p_content_range = 5
        const val ed_baidu_p2p_crc_failed = 6
        const val ed_baidu_p2p_crypto_unsupported = 7
        const val ed_baidu_p2p_key_missing = 8
        const val ed_baidu_p2p_need_login = 9
        const val ed_baidu_p2p_no_cdn_source = 10
        const val ed_baidu_p2p_node_and_cdn = 11
        const val ed_baidu_p2p_no_peers = 12
        const val ed_baidu_p2p_peer_private = 13
        const val ed_baidu_p2p_pop_http = 14
        const val ed_baidu_p2p_response_incomplete = 15
        const val ed_baidu_p2p_seed_failed = 16
        const val ed_baidu_p2p_size_mismatch = 17
        const val ed_baidu_p2p_upload_off_failed = 18
    }
}

internal object AppStrings {
    private val templates = mapOf(
        R.string.ed_baidu_p2p_bytes_mismatch to ("POP 返回字节数与请求不符（期望 %1\$d，实际 %2\$d）" to "POP returned an unexpected byte count (expected %1\$d, got %2\$d)"),
        R.string.ed_baidu_p2p_cdn_failed to ("CDN 补齐失败（HTTP %1\$d）" to "CDN fallback failed (HTTP %1\$d)"),
        R.string.ed_baidu_p2p_cdn_md5 to ("CDN 分片 MD5 校验失败（offset=%1\$d）" to "CDN chunk MD5 verification failed (offset=%1\$d)"),
        R.string.ed_baidu_p2p_connect_failed to ("连接百度 P2P 节点失败（%1\$s）" to "Failed to connect to Baidu P2P node (%1\$s)"),
        R.string.ed_baidu_p2p_content_range to ("Content-Range 不匹配（期望 %1\$d-%2\$d，实际 %3\$d-%4\$d）" to "Content-Range mismatch (expected %1\$d-%2\$d, got %3\$d-%4\$d)"),
        R.string.ed_baidu_p2p_crc_failed to ("POP 分片 CRC 校验失败（offset=%1\$d）" to "POP chunk CRC verification failed (offset=%1\$d)"),
        R.string.ed_baidu_p2p_crypto_unsupported to ("不支持的 P2P 加密参数（%1\$s）" to "Unsupported P2P encryption parameters (%1\$s)"),
        R.string.ed_baidu_p2p_key_missing to ("POP Keyversion=%1\$d 在密钥列表中不存在" to "POP Keyversion=%1\$d not found in the key list"),
        R.string.ed_baidu_p2p_need_login to ("百度 P2P 缺少登录 Cookie，请重新登录" to "Baidu P2P is missing the login Cookie; please sign in again"),
        R.string.ed_baidu_p2p_no_cdn_source to ("没有可用的 CDN 补齐源：%1\$s" to "No CDN fallback source available: %1\$s"),
        R.string.ed_baidu_p2p_node_and_cdn to ("P2P 节点与 CDN 补齐均失败：%1\$s" to "Both P2P nodes and CDN fallback failed: %1\$s"),
        R.string.ed_baidu_p2p_no_peers to ("百度 P2P 未返回可用节点，已回退 CDN" to "Baidu P2P returned no usable peers; fell back to CDN"),
        R.string.ed_baidu_p2p_peer_private to ("百度 P2P 节点地址不是公网 IPv4，已拒绝（%1\$s）" to "Rejected Baidu P2P peer address (not a public IPv4): %1\$s"),
        R.string.ed_baidu_p2p_pop_http to ("POP 节点响应异常（HTTP %1\$d）" to "POP node returned an error (HTTP %1\$d)"),
        R.string.ed_baidu_p2p_response_incomplete to ("百度 P2P 响应数据不完整" to "Incomplete Baidu P2P response"),
        R.string.ed_baidu_p2p_seed_failed to ("百度 P2P Seed 查询失败（%1\$s）" to "Baidu P2P Seed query failed (%1\$s)"),
        R.string.ed_baidu_p2p_size_mismatch to ("百度 P2P 文件大小不一致（%1\$d/%2\$d）" to "Baidu P2P file size mismatch (%1\$d/%2\$d)"),
        R.string.ed_baidu_p2p_upload_off_failed to ("关闭百度 P2P 上传能力失败（%1\$s）" to "Failed to disable Baidu P2P upload capability (%1\$s)"),
    )

    fun get(id: Int, vararg args: Any): String {
        val pair = templates[id]
        val tpl = if (pair != null) g(pair.first, pair.second) else g("百度 P2P 错误（$id）", "Baidu P2P error ($id)")
        if (args.isEmpty()) return tpl
        return runCatching { String.format(tpl, *args) }.getOrDefault(tpl)
    }
}

internal object DiagnosticLog {
    const val NETWORK = 0
    fun warn(category: Int, key: String, msg: String) {
        Log.w("BaiduP2p", "$key: $msg")
    }
}

internal object LogRedactor {
    fun url(value: String): String = value.substringBefore('?').take(120)
}

internal object HttpClients {
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    fun apiClient(): OkHttpClient = client
}

internal object HttpRangePolicy {
    data class ContentRange(val start: Long, val end: Long, val total: Long?)

    private val pattern = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

    fun parse(value: String?): ContentRange? {
        val match = pattern.matchEntire(value?.trim().orEmpty()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = match.groupValues[3].takeUnless { it == "*" }?.toLongOrNull()
        if (start < 0 || end < start || (total != null && end >= total)) return null
        return ContentRange(start, end, total)
    }

    fun matches(value: String?, requestedStart: Long, requestedEnd: Long?): Boolean {
        val range = parse(value) ?: return false
        if (range.start != requestedStart) return false
        return requestedEnd == null || range.end == requestedEnd
    }
}