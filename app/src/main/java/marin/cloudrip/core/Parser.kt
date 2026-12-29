package marin.cloudrip.core

import marin.cloudrip.ui.platformNamePlain

import marin.cloudrip.ui.g

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/**
 * 解析调度：根据平台走不同的解析器。
 * M1 只接了直链（任意 http/https 文件地址）；网盘/视频平台留到后续里程碑逐个接入。
 */
object Parser {

    const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    suspend fun parse(input: String): ParseResult = withContext(Dispatchers.IO) {
        val d = LinkDetector.detect(input)
        when (d.platform) {
            Platform.EMPTY -> ParseResult.Error(g("请先粘贴链接", "Please paste a link first"))
            Platform.UNKNOWN -> ParseResult.Error(g("没有识别到链接，请检查输入", "No link recognized, please check your input"))
            Platform.DIRECT -> parseDirect(d.url!!)
            Platform.MAGNET -> parseMagnet(d.url!!)
            Platform.QUARK, Platform.UC -> parsePan(d.platform, d.url!!, input)
            Platform.XUNLEI, Platform.BAIDU, Platform.PAN123, Platform.C139,
            Platform.PAN115, Platform.LANZOU, Platform.ILANZOU, Platform.GUANGYA ->
                parsePanHub(d.platform, d.url!!, input)
            Platform.DOUYIN, Platform.KUAISHOU, Platform.XHS, Platform.BILIBILI,
            Platform.WEIBO, Platform.ACFUN, Platform.WECHAT, Platform.PIXIV ->
                VideoApi.parse(d.platform, d.url!!, input)
            else -> ParseResult.Unsupported(
                d.platform,
                g("${platformNamePlain(d.platform)}的解析器还没接入（M1 先做通用直链下载，网盘/视频平台按里程碑逐个补）。", "${platformNamePlain(d.platform)} parser is not available yet (M1 supports direct links first; cloud drives and video platforms are added in milestones)."),
            )
        }
    }

    /** 磁力链接：元数据要等 Gopeed 内核去解析，这里只给出显示名，直接交给下载引擎建磁力任务 */
    private fun parseMagnet(url: String): ParseResult {
        if (!MagnetLink.isMagnet(url)) return ParseResult.Error(g("不是有效的磁力链接", "Not a valid magnet link"))
        return ParseResult.Ready(
            url = url.trim(),
            fileName = MagnetLink.displayName(url),
            size = -1L,
            supportsRange = false,
            magnet = true,
        )
    }

    /** 夸克 / UC 网盘分享：token → 根目录文件列表 */
    private suspend fun parsePan(platform: Platform, url: String, input: String): ParseResult {
        val id = PanApi.pwdIdOf(platform, url) ?: return ParseResult.Error(g("分享链接里没有找到分享 ID", "No share ID found in the share link"))
        val passcode = LinkDetector.extractPasscode(input).orEmpty()
        return try {
            val s = PanApi.resolveShare(platform, id, passcode)
            ParseResult.Share(platform, id, passcode, s.stoken, s.title, s.files, s.total)
        } catch (e: Exception) {
            ParseResult.Error(e.message ?: g("解析失败", "Parse failed"))
        }
    }

    /** 迅雷 / 百度 / 123 / 139：统一走 PanHub */
    private suspend fun parsePanHub(platform: Platform, url: String, input: String): ParseResult {
        val id = PanHub.pwdIdOf(platform, url) ?: return ParseResult.Error(g("分享链接里没有找到分享 ID", "No share ID found in the share link"))
        val passcode = (PanHub.passcodeFromUrl(platform, url) ?: LinkDetector.extractPasscode(input)).orEmpty()
        return try {
            val s = PanHub.resolve(platform, id, passcode)
            ParseResult.Share(platform, id, passcode, s.stoken, s.title, s.files, s.total)
        } catch (e: Exception) {
            ParseResult.Error(e.message ?: g("解析失败", "Parse failed"))
        }
    }

    /** 对任意 http(s) 地址发 Range: bytes=0-0 探测：拿文件名、总大小、是否支持断点续传 */
    private fun parseDirect(url: String): ParseResult {
        // m3u8 / HLS：不走 Range 探测，交给下载引擎按分片拉取
        val cleanPath = url.substringBefore('?').substringBefore('#')
        if (cleanPath.endsWith(".m3u8", ignoreCase = true)) {
            val rawName = nameFromUrl(url)
            val base = rawName.removeSuffix(".m3u8").removeSuffix(".M3U8").ifBlank { "video_stream" }
            val fileName = sanitizeFileName(if (base.endsWith(".ts", true) || base.endsWith(".mp4", true)) base else "$base.ts")
            return ParseResult.Ready(url = url, fileName = fileName, size = -1L, supportsRange = false, hls = true)
        }
        try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Range", "bytes=0-0")
                .header("Accept-Encoding", "identity")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 416) {
                    return ParseResult.Error(g("服务器返回 HTTP ${resp.code}", "Server returned HTTP ${resp.code}"))
                }
                val total = parseTotal(resp.header("Content-Range"))
                    ?: resp.header("Content-Length")?.toLongOrNull()
                    ?: -1L
                val name = fileNameFromDisposition(resp.header("Content-Disposition"))
                    ?: nameFromUrl(resp.request.url.toString())
                return ParseResult.Ready(
                    url = resp.request.url.toString(),
                    fileName = sanitizeFileName(name),
                    size = if (resp.code == 206) total else total,
                    supportsRange = resp.code == 206,
                )
            }
        } catch (e: Exception) {
            return ParseResult.Error(g("连接失败：${e.message ?: e.javaClass.simpleName}", "Connection failed: ${e.message ?: e.javaClass.simpleName}"))
        }
    }

    private fun parseTotal(contentRange: String?): Long? {
        if (contentRange == null) return null
        return Regex("""/(\d+)\s*$""").find(contentRange)?.groupValues?.getOrNull(1)?.toLongOrNull()
    }

    private fun fileNameFromDisposition(cd: String?): String? {
        if (cd.isNullOrBlank()) return null
        Regex("""filename\*\s*=\s*([^']*)'[^']*'([^;]+)""").find(cd)?.let { m ->
            val charset = m.groupValues[1].ifBlank { "UTF-8" }
            runCatching { URLDecoder.decode(m.groupValues[2].trim(), charset) }.getOrNull()?.let { return it }
        }
        Regex("""filename\s*=\s*"([^"]+)"""").find(cd)?.let { return it.groupValues[1] }
        Regex("""filename\s*=\s*([^;]+)""").find(cd)?.let { return it.groupValues[1].trim() }
        return null
    }

    private fun nameFromUrl(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').trimEnd('/')
        val seg = path.substringAfterLast('/')
        return if (seg.isBlank()) "download.bin" else seg
    }

    fun sanitizeFileName(name: String): String {
        var n = name.replace(Regex("""[\\/:*?"<>|\r\n\t]"""), "_").trim().trim('.')
        if (n.isBlank()) n = "download.bin"
        if (n.length > 120) {
            val ext = n.substringAfterLast('.', "")
            n = if (ext.length <= 8 && n.contains('.')) {
                n.dropLast(ext.length + 1).take(110) + "." + ext
            } else n.take(120)
        }
        return n
    }
}