package marin.cloudrip.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 视频平台解析：哔哩哔哩 / 快手 / 小红书 / 抖音。
 * 只做「分享链接 → 无水印直链 → 加入下载」这一件事，解析结果直接是 [ParseResult.Ready]。
 */
object VideoApi {

    private const val UA_CHROME =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val UA_IPHONE =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val noRedirectClient = client.newBuilder().followRedirects(false).build()

    private data class Resp(val code: Int, val body: String, val finalUrl: String, val location: String?)

    private fun get(url: String, headers: Map<String, String>, follow: Boolean = true): Resp {
        val b = Request.Builder().url(url)
        headers.forEach { (k, v) -> b.header(k, v) }
        val c = if (follow) client else noRedirectClient
        c.newCall(b.build()).execute().use { r ->
            return Resp(
                code = r.code,
                body = r.body?.string().orEmpty(),
                finalUrl = r.request.url.toString(),
                location = r.header("Location"),
            )
        }
    }

    private fun expand(url: String, headers: Map<String, String> = emptyMap()): String {
        val r = get(url, headers + ("User-Agent" to UA_CHROME), follow = false)
        val loc = r.location
        return when {
            loc.isNullOrBlank() -> r.finalUrl
            loc.startsWith("//") -> "https:$loc"
            loc.startsWith("/") -> {
                val base = url.substringBefore("/", "").let { "https://" + url.removePrefix("https://").removePrefix("http://").substringBefore("/") }
                base + loc
            }
            else -> loc
        }
    }

    private fun extractInline(html: String, key: String): String? {
        val re = Regex(Regex.escape(key) + """\s*=\s*(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
        return re.find(html)?.groupValues?.getOrNull(1)?.trim()
    }

    private fun fileBase(title: String, fallback: String): String =
        Parser.sanitizeFileName(title).take(80).ifBlank { fallback }.removeSuffix(".mp4")

    suspend fun parse(platform: Platform, url: String, input: String): ParseResult = withContext(Dispatchers.IO) {
        try {
            when (platform) {
                Platform.BILIBILI -> bilibili(url)
                Platform.KUAISHOU -> kuaishou(url)
                Platform.XHS -> xhs(url)
                Platform.DOUYIN -> douyin(url, input)
                else -> ParseResult.Error("暂不支持该视频平台")
            }
        } catch (e: Exception) {
            ParseResult.Error(e.message ?: "解析失败")
        }
    }

    // ---------------- 哔哩哔哩 ----------------

    private fun bilibili(url: String): ParseResult {
        val headers = mapOf("User-Agent" to UA_CHROME, "Referer" to "https://www.bilibili.com/")
        val bvid = Regex("BV[0-9A-Za-z]{10}").find(url)?.value
        val avid = Regex("/av(\\d+)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
        val viewUrl = when {
            bvid != null -> "https://api.bilibili.com/x/web-interface/view?bvid=$bvid"
            avid != null -> "https://api.bilibili.com/x/web-interface/view?aid=$avid"
            else -> throw PanException("没有识别到 B 站视频 ID（BV 号或 av 号）")
        }
        val view = runCatching { JSONObject(get(viewUrl, headers).body) }
            .getOrElse { throw PanException("B 站接口访问失败，请稍后再试") }
        if (view.optInt("code") != 0) {
            throw PanException("B 站解析失败：${view.optString("message").ifBlank { "code ${view.optInt("code")}" }}")
        }
        val data = view.optJSONObject("data") ?: throw PanException("B 站返回数据为空")
        val bv = data.optString("bvid")
        val cid = data.optJSONArray("pages")?.optJSONObject(0)?.optLong("cid")?.takeIf { it > 0 } ?: data.optLong("cid")
        if (bv.isBlank() || cid <= 0) throw PanException("B 站视频信息不完整")
        val title = data.optString("title").ifBlank { "bilibili_$bv" }
        val play = runCatching {
            JSONObject(
                get(
                    "https://api.bilibili.com/x/player/playurl?bvid=$bv&cid=$cid&qn=80&fnval=1&fnver=0&fourk=1&platform=html5&high_quality=1",
                    headers,
                ).body
            )
        }.getOrNull()
        val pd = play?.optJSONObject("data")
        val durl = pd?.optJSONArray("durl")?.optJSONObject(0)
        val vurl = durl?.optString("url").orEmpty()
        if (vurl.isBlank()) {
            throw PanException("B 站没有返回可下载的视频流（可能需要登录或该视频受版权限制）")
        }
        val finalUrl = if (vurl.startsWith("//")) "https:$vurl" else vurl
        val size = durl?.optLong("size", 0L) ?: 0L
        return ParseResult.Ready(
            url = finalUrl,
            fileName = fileBase(title, "bilibili_$bv") + ".mp4",
            size = if (size > 0) size else -1L,
            supportsRange = true,
            headers = headers,
        )
    }

    // ---------------- 快手 ----------------

    private fun kuaishou(url: String): ParseResult {
        val headers = mapOf("User-Agent" to UA_IPHONE, "Referer" to "https://v.kuaishou.com/")
        val pageUrl = expand(url, headers).replace("/fw/long-video/", "/fw/photo/")
        val resp = get(pageUrl, headers)
        if (resp.code !in 200..299) throw PanException("快手页面访问失败（HTTP ${resp.code}）")
        val initJson = extractInline(resp.body, "window.INIT_STATE")
            ?: throw PanException("快手页面改版或链接已失效（没有找到作品数据）")
        val init = runCatching { JSONObject(initJson) }.getOrElse { throw PanException("快手作品数据解析失败") }
        var photo: JSONObject? = null
        for (k in init.keys()) {
            val p = init.optJSONObject(k)?.optJSONObject("photo")
            if (p != null) { photo = p; break }
        }
        val p = photo ?: throw PanException("快手作品不存在或已删除")
        val title = if (p.isNull("caption")) "" else p.optString("caption")
        val videoUrl = p.optJSONArray("mainMvUrls")?.optJSONObject(0)?.optString("url").orEmpty()
        if (videoUrl.isBlank()) {
            throw PanException("该快手作品是图集或没有视频流，当前版本仅支持视频作品")
        }
        return ParseResult.Ready(
            url = videoUrl,
            fileName = fileBase(title, "kuaishou_${System.currentTimeMillis() / 1000}") + ".mp4",
            size = -1L,
            supportsRange = true,
            headers = headers,
        )
    }

    // ---------------- 小红书 ----------------

    private fun xhs(urlIn: String): ParseResult {
        var url = urlIn
        if (url.contains("xhslink.com") || url.contains("xiaohongshu.com")) {
            if (url.contains("xhslink.com")) url = expand(url)
        }
        val id = Regex("/(?:explore|discovery/item|item)/([0-9a-fA-F]{24})").find(url)?.groupValues?.get(1)
            ?: Regex("/([0-9a-fA-F]{24})(?:\\?|#|$)").find(url)?.groupValues?.get(1)
            ?: throw PanException("没有识别到小红书笔记 ID")
        val query = url.substringAfter('?', "").substringBefore('#')
        val target = "https://www.xiaohongshu.com/explore/$id" + if (query.isNotBlank()) "?$query" else ""
        val headers = mapOf(
            "User-Agent" to UA_CHROME,
            "Referer" to "https://www.xiaohongshu.com/",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        )
        val resp = get(target, headers)
        if (resp.finalUrl.contains("/login") || resp.finalUrl.contains("website-login") || resp.finalUrl.contains("captcha")) {
            throw PanException("小红书要求登录校验，暂时无法匿名解析（稍后再试，或把完整分享链接粘贴进来）")
        }
        if (resp.code !in 200..299) throw PanException("小红书页面访问失败（HTTP ${resp.code}）")
        val raw = extractInline(resp.body, "window.__INITIAL_STATE__")
            ?: throw PanException("小红书页面没有笔记数据（链接可能已失效或被风控）")
        val state = runCatching { JSONObject(raw.replace("undefined", "null")) }
            .getOrElse { throw PanException("小红书笔记数据解析失败") }
        val note = state.optJSONObject("note")
            ?.optJSONObject("noteDetailMap")
            ?.optJSONObject(id)
            ?.optJSONObject("note")
            ?: throw PanException("小红书笔记不存在或已删除")
        val title = note.optString("title").ifBlank { note.optString("desc").take(40) }
        val stream = note.optJSONObject("video")?.optJSONObject("media")?.optJSONObject("stream")
            ?: throw PanException("该小红书笔记是图文，当前版本仅支持视频笔记")
        var videoUrl = ""
        for (key in listOf("h265", "h264", "av1", "h266")) {
            val first = stream.optJSONArray(key)?.optJSONObject(0) ?: continue
            val u = first.optString("masterUrl").ifBlank { first.optString("master_url") }
            if (u.isNotBlank()) { videoUrl = u; break }
        }
        if (videoUrl.isBlank()) throw PanException("小红书没有返回可下载的视频流")
        val fixed = if (videoUrl.startsWith("http://")) "https://" + videoUrl.removePrefix("http://") else videoUrl
        return ParseResult.Ready(
            url = fixed,
            fileName = fileBase(title, "xiaohongshu_$id") + ".mp4",
            size = -1L,
            supportsRange = true,
            headers = mapOf("User-Agent" to UA_CHROME, "Referer" to "https://www.xiaohongshu.com/"),
        )
    }

    // ---------------- 抖音 ----------------

    private fun douyin(urlIn: String, input: String): ParseResult {
        var url = urlIn
        if (url.contains("v.douyin.com")) {
            url = expand(url, mapOf("User-Agent" to UA_IPHONE))
        } else if (!url.contains("douyin.com")) {
            val short = Regex("""https?://v\.douyin\.com/[A-Za-z0-9_-]+""").find(input)?.value
            if (short != null) url = expand(short, mapOf("User-Agent" to UA_IPHONE))
        }
        val id = Regex("/(?:video|note|slides)/(\\d{6,})").find(url)?.groupValues?.get(1)
            ?: Regex("[?&]modal_id=(\\d{6,})").find(url)?.groupValues?.get(1)
            ?: throw PanException("没有识别到抖音作品 ID（请粘贴完整的视频分享链接）")
        val headers = mapOf("User-Agent" to UA_IPHONE, "Referer" to "https://www.iesdouyin.com/")
        val resp = runCatching { get("https://www.iesdouyin.com/share/video/$id/", headers) }.getOrNull()
            ?: throw PanException("抖音页面访问失败，请稍后再试")
        val html = resp.body
        val raw = extractInline(html, "window._ROUTER_DATA")
            ?: throw PanException("抖音触发了风控验证，暂时无法解析这个链接，请稍后再试")
        val router = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw PanException("抖音页面数据解析失败，请稍后再试")
        val loader = router.optJSONObject("loaderData") ?: throw PanException("抖音页面数据为空")
        var item: JSONObject? = null
        for (k in loader.keys()) {
            val v = loader.optJSONObject(k) ?: continue
            val list = v.optJSONObject("videoInfoRes")?.optJSONArray("item_list")
            if (list != null && list.length() > 0) { item = list.optJSONObject(0); break }
        }
        val it = item ?: throw PanException("抖音作品不存在、已删除或触发风控")
        val title = it.optString("desc").take(80)
        val video = it.optJSONObject("video")
        val playAddr = video?.optJSONObject("play_addr")?.optJSONArray("url_list")
        var videoUrl = ""
        if (playAddr != null) {
            for (i in 0 until playAddr.length()) {
                val u = playAddr.optString(i)
                if (u.isNotBlank()) { videoUrl = u.replace("playwm", "play"); break }
            }
        }
        if (videoUrl.isBlank()) {
            val hasImages = (it.optJSONArray("images")?.length() ?: 0) > 0
            throw PanException(if (hasImages) "该抖音作品是图文/图集，当前版本仅支持视频作品" else "抖音没有返回可下载的视频流")
        }
        return ParseResult.Ready(
            url = videoUrl,
            fileName = fileBase(title, "douyin_$id") + ".mp4",
            size = -1L,
            supportsRange = true,
            headers = mapOf("User-Agent" to UA_IPHONE, "Referer" to "https://www.iesdouyin.com/"),
        )
    }
}