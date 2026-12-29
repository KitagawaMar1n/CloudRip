package marin.cloudrip.core

import marin.cloudrip.ui.g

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

    /**
     * 视频平台登录态校验（网页登录后由登录页调用）：
     * - 哔哩哔哩：nav 接口 isLogin=true 返回用户名；
     * - 小红书：行为探测 /explore 是否被 302 到 /login（不按 web_session 名字判断，游客态也会种这个 Cookie）。
     * 返回非 null 表示已登录（小红书无法取昵称，返回空串）。
     */
    suspend fun validateVideoCookie(platform: Platform, cookie: String): String? = withContext(Dispatchers.IO) {
        if (cookie.isBlank()) return@withContext null
        when (platform) {
            Platform.BILIBILI -> runCatching {
                val resp = get(
                    "https://api.bilibili.com/x/web-interface/nav",
                    mapOf(
                        "User-Agent" to UA_CHROME,
                        "Referer" to "https://www.bilibili.com/",
                        "Cookie" to cookie,
                    ),
                )
                val data = JSONObject(resp.body).optJSONObject("data") ?: return@runCatching null
                if (!data.optBoolean("isLogin")) null else data.optString("uname")
            }.getOrNull()
            Platform.XHS -> runCatching {
                val resp = get(
                    "https://www.xiaohongshu.com/explore",
                    mapOf(
                        "User-Agent" to UA_CHROME,
                        "Referer" to "https://www.xiaohongshu.com/",
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                        "Cookie" to cookie,
                    ),
                )
                val walled = resp.finalUrl.contains("/login") || resp.finalUrl.contains("website-login") ||
                    resp.finalUrl.contains("captcha") || resp.code == 401 || resp.code == 403
                if (walled) null else ""
            }.getOrNull()
            else -> null
        }
    }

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
                Platform.WEIBO -> weibo(url, input)
                Platform.ACFUN -> acfun(url)
                Platform.WECHAT -> wechat(url)
                Platform.PIXIV -> pixiv(url)
                else -> ParseResult.Error(g("暂不支持该视频平台", "Unsupported video platform"))
            }
        } catch (e: Exception) {
            ParseResult.Error(e.message ?: g("解析失败", "Parse failed"))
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
            else -> throw PanException(g("没有识别到 B 站视频 ID（BV 号或 av 号）", "Could not find a Bilibili video ID (BV or av)"))
        }
        val view = runCatching { JSONObject(get(viewUrl, headers).body) }
            .getOrElse { throw PanException(g("B 站接口访问失败，请稍后再试", "Bilibili API request failed, please try again later")) }
        if (view.optInt("code") != 0) {
            throw PanException(g("B 站解析失败：${view.optString("message").ifBlank { "code ${view.optInt("code")}" }}", "Bilibili parse failed: ${view.optString("message").ifBlank { "code ${view.optInt("code")}" }}"))
        }
        val data = view.optJSONObject("data") ?: throw PanException(g("B 站返回数据为空", "Bilibili returned empty data"))
        val bv = data.optString("bvid")
        // 支持 ?p=N 分 P：取对应分 P 的 cid，并在文件名后拼上「P数字 分P标题」
        val pages = data.optJSONArray("pages")
        val pageCount = pages?.length() ?: 0
        val pIndex = (Regex("[?&]p=(\\d+)").find(url)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1)
            .coerceIn(1, maxOf(1, pageCount))
        val pageObj = if (pages != null && pageCount > 0) pages.optJSONObject(pIndex - 1) else null
        val cid = pageObj?.optLong("cid")?.takeIf { it > 0 }
            ?: pages?.optJSONObject(0)?.optLong("cid")?.takeIf { it > 0 }
            ?: data.optLong("cid")
        if (bv.isBlank() || cid <= 0) throw PanException(g("B 站视频信息不完整", "Bilibili video info is incomplete"))
        val baseTitle = data.optString("title").ifBlank { "bilibili_$bv" }
        val partName = pageObj?.optString("part").orEmpty()
        val title = if (pageCount > 1) "$baseTitle - P$pIndex${if (partName.isNotBlank()) " $partName" else ""}" else baseTitle
        val fileName = fileBase(title, "bilibili_$bv") + ".mp4"

        // 1) 先试 DASH：音视频分轨、画质更高，由下载引擎分别下载两条流后在应用内合轨成 mp4
        val cookie = SessionStore.cookie(Platform.BILIBILI)
        val playHeaders = if (!cookie.isNullOrBlank()) headers + ("Cookie" to cookie) else headers
        // 登录后媒体流本身也要求带 Cookie 才会按账号清晰度放行（未登录只有低清）
        val mediaHeaders = playHeaders
        // qn=127（8K 档）表示「能给多高给多高」，实际返回哪几档由账号权限与版权决定（参考 YunX 用 120）
        val dashPlay = runCatching {
            JSONObject(
                get(
                    "https://api.bilibili.com/x/player/playurl?bvid=$bv&cid=$cid&qn=127&fnval=4048&fnver=0&fourk=1",
                    playHeaders,
                ).body
            )
        }.getOrNull()
        dashPlay?.optJSONObject("data")?.optJSONObject("dash")?.let { dash ->
            fun urlOf(o: JSONObject?): String? {
                if (o == null) return null
                o.optString("baseUrl").takeIf { it.isNotBlank() && it != "null" }?.let { return it }
                o.optString("base_url").takeIf { it.isNotBlank() && it != "null" }?.let { return it }
                val arr = o.optJSONArray("backupUrl") ?: o.optJSONArray("backup_url")
                if (arr != null && arr.length() > 0) return arr.optString(0).takeIf { it.isNotBlank() && it != "null" }
                return null
            }
            fun isAvc(o: JSONObject): Boolean =
                o.optInt("codecid", 0) == 7 || o.optString("codecs", "").startsWith("avc")

            fun pickAudio(arr: JSONArray?): JSONObject? {
                if (arr == null || arr.length() == 0) return null
                val list = (0 until arr.length()).mapNotNull { runCatching { arr.getJSONObject(it) }.getOrNull() }
                return list.maxByOrNull { it.optLong("bandwidth", 0L) }
            }
            val au = urlOf(pickAudio(dash.optJSONArray("audio")))?.let { if (it.startsWith("//")) "https:$it" else it }
            val videosArr = dash.optJSONArray("video")
            if (au.isNullOrBlank() || videosArr == null || videosArr.length() == 0) {
                // 缺音轨或视频轨：交给下面的 durl 回退
            } else {
                // 按清晰度档位（id）分组：排除 AV01（codecid=13，多数系统播放器不认），
                // 同档位优先 AVC（兼容性最好）再比码率；每档生成一个可选清晰度，降序排列
                val list = (0 until videosArr.length()).mapNotNull { runCatching { videosArr.getJSONObject(it) }.getOrNull() }
                val usable = list.filter {
                    it.optInt("codecid", 0) != 13 && !it.optString("codecs", "").startsWith("av01")
                }
                val pool = if (usable.isNotEmpty()) usable else list
                val options = pool
                    .groupBy { it.optInt("id", 0) }
                    .toSortedMap(compareByDescending { it })
                    .mapNotNull { (id, group) ->
                        val avc = group.filter { isAvc(it) }
                        val best = (if (avc.isNotEmpty()) avc else group).maxByOrNull { it.optLong("bandwidth", 0L) }
                        val u = urlOf(best)?.let { if (it.startsWith("//")) "https:$it" else it }
                        if (u.isNullOrBlank()) null else ParseResult.QualityOption(
                            label = biliQualityLabel(id),
                            url = u,
                            audioUrl = au,
                        )
                    }
                if (options.isNotEmpty()) {
                    val first = options.first()
                    return ParseResult.Ready(
                        url = first.url,
                        fileName = fileName,
                        size = -1L,
                        supportsRange = true,
                        headers = mediaHeaders,
                        audioUrl = first.audioUrl,
                        quality = first.label,
                        qualities = options,
                    )
                }
            }
        }

        // 2) 退回 durl 单流（html5 通道，一般 ≤720P）
        val play = runCatching {
            JSONObject(
                get(
                    "https://api.bilibili.com/x/player/playurl?bvid=$bv&cid=$cid&qn=80&fnval=1&fnver=0&fourk=1&platform=html5&high_quality=1",
                    playHeaders,
                ).body
            )
        }.getOrNull()
        val pd = play?.optJSONObject("data")
        val durl = pd?.optJSONArray("durl")?.optJSONObject(0)
        val vurl = durl?.optString("url").orEmpty()
        if (vurl.isBlank()) {
            throw PanException(g("B 站没有返回可下载的视频流（可能需要登录或该视频受版权限制）", "Bilibili returned no downloadable video stream (login may be required or the video is copyright restricted)"))
        }
        val finalUrl = if (vurl.startsWith("//")) "https:$vurl" else vurl
        val size = durl?.optLong("size", 0L) ?: 0L
        return ParseResult.Ready(
            url = finalUrl,
            fileName = fileName,
            size = if (size > 0) size else -1L,
            supportsRange = true,
            headers = mediaHeaders,
            quality = biliQualityLabel(pd?.optInt("quality", 0) ?: 0),
        )
    }

    /** B 站清晰度编号 → 展示文案（只列常见档位，其余原样显示编号） */
    private fun biliQualityLabel(qn: Int): String = when (qn) {
        6, 7 -> "240P"
        16 -> "360P"
        32 -> "480P"
        64 -> "720P"
        74 -> "720P60"
        80 -> "1080P"
        112 -> "1080P+"
        116 -> "1080P60"
        120 -> "4K"
        125 -> "HDR"
        126 -> g("杜比视界", "Dolby Vision")
        127 -> "8K"
        else -> if (qn > 0) "qn$qn" else ""
    }

    // ---------------- 微博 ----------------

    private fun weibo(urlIn: String, input: String): ParseResult {
        var url = urlIn
        if (url.contains("t.cn/")) {
            url = runCatching { expand(url, mapOf("User-Agent" to UA_IPHONE)) }.getOrDefault(url)
        }
        val id = Regex("""(?:weibo\.com|weibo\.cn)/(?:\d+|detail|status|tv/show)/([A-Za-z0-9]+)""").find(url)?.groupValues?.get(1)
            ?: Regex("""[?&](?:mid|id)=([A-Za-z0-9]+)""").find(input)?.groupValues?.get(1)
            ?: throw PanException(g("没有识别到微博内容 ID", "Could not find the Weibo post ID"))
        val apiHeaders = mapOf(
            "User-Agent" to UA_IPHONE,
            "Referer" to "https://m.weibo.cn/",
            "X-Requested-With" to "XMLHttpRequest",
        )
        val body = get("https://m.weibo.cn/statuses/show?id=$id", apiHeaders).body
        val data = runCatching { JSONObject(body) }.getOrNull()?.optJSONObject("data")
            ?: throw PanException(g("微博接口返回异常，内容可能已删除或需要登录", "Weibo API returned an error; the post may be deleted or require login"))
        val pageInfo = data.optJSONObject("page_info")
        val media = pageInfo?.optJSONObject("media_info")
        val urls = pageInfo?.optJSONObject("urls")
        val candidates = listOfNotNull(
            media?.optString("mp4_HD"), media?.optString("mp4_720p_mp4"), media?.optString("mp4_hd_url"),
            media?.optString("stream_url_hd"), media?.optString("stream_url"),
            pageInfo?.optString("stream_url_hd"), pageInfo?.optString("stream_url"),
            urls?.optString("mp4_HD"), urls?.optString("mp4_720p_mp4"), urls?.optString("mp4_ld_mp4"), urls?.optString("mp4_sd_url"),
        ).map { it.trim() }.filter { it.startsWith("http") && it != "null" }
        val vurl = candidates.firstOrNull() ?: throw PanException(g("这条微博没有可下载的视频（可能是图文或已被限制）", "This Weibo post has no downloadable video (it may be images or restricted)"))
        val rawTitle = data.optString("status_title")
            .ifBlank { data.optString("text").replace(Regex("<[^>]+>"), "").trim().take(40) }
            .ifBlank { "weibo_$id" }
        val isM3u8 = vurl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
        val size = media?.optLong("size", 0L)?.takeIf { it > 0 } ?: -1L
        val dlHeaders = mapOf("User-Agent" to UA_IPHONE, "Referer" to "https://m.weibo.cn/")
        return if (isM3u8) {
            ParseResult.Ready(
                url = vurl,
                fileName = fileBase(rawTitle, "weibo_$id") + ".ts",
                size = -1L,
                supportsRange = false,
                headers = dlHeaders,
                hls = true,
            )
        } else {
            ParseResult.Ready(
                url = vurl,
                fileName = fileBase(rawTitle, "weibo_$id") + ".mp4",
                size = size,
                supportsRange = true,
                headers = dlHeaders,
            )
        }
    }

    // ---------------- AcFun ----------------

    private fun acfun(url: String): ParseResult {
        val id = Regex("""acfun\.cn/v/ac(\d+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
            ?: throw PanException(g("没有识别到 AcFun 视频 ID", "Could not find the AcFun video ID"))
        val headers = mapOf("User-Agent" to UA_CHROME, "Referer" to "https://www.acfun.cn/")
        val page = get("https://www.acfun.cn/v/ac$id?quickViewId=videoInfo_new&ajaxpipe=1", headers).body
        val key = "window.videoInfo"
        val at = page.indexOf(key)
        if (at < 0) throw PanException(g("AcFun 页面里没有找到视频信息（可能需要验证）", "No video info found on the AcFun page (verification may be required)"))
        var raw = page.substring(at + key.length)
        raw = raw.substringAfter('=', "").trim()
        if (raw.contains("</script>")) raw = raw.substringBefore("</script>").trim()
        raw = raw.trimEnd(';').trim()
        // 内嵌 JSON 可能被转义两层：先 \" → "，再把 " → "
        var jsonText = raw.replace("\\\\\"", "\\\"").replace("\\\"", "\"")
        val info = runCatching { JSONObject(jsonText) }.getOrNull()
            ?: throw PanException(g("AcFun 视频信息解析失败", "Failed to parse AcFun video info"))
        val current = info.optJSONObject("currentVideoInfo")
        val ksPlay = current?.optJSONObject("ksPlayJson")
            ?: runCatching { JSONObject(current?.optString("ksPlayJson").orEmpty()) }.getOrNull()
            ?: throw PanException(g("AcFun 没有返回可用的播放列表", "AcFun returned no usable playlist"))
        val reps = ksPlay.optJSONArray("adaptationSet")?.optJSONObject(0)?.optJSONArray("representation")
            ?: throw PanException(g("AcFun 播放列表为空", "AcFun playlist is empty"))
        val urls = (0 until reps.length()).mapNotNull { i ->
            reps.optJSONObject(i)?.optString("url")?.takeIf { it.isNotBlank() && it.startsWith("http") }
        }
        if (urls.isEmpty()) throw PanException(g("AcFun 没有可下载的清晰度", "AcFun has no downloadable quality"))
        val m3u8 = urls.getOrNull(3) ?: urls.first()
        val title = info.optString("title").takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        return ParseResult.Ready(
            url = m3u8,
            fileName = fileBase(title, "acfun_$id") + ".ts",
            size = -1L,
            supportsRange = false,
            headers = headers,
            hls = true,
        )
    }

    // ---------------- 微信公众号文章 ----------------

    private fun wechat(url: String): ParseResult {
        val link = url.replace("&amp;", "&")
        val headers = mapOf("User-Agent" to UA_IPHONE, "Referer" to "https://mp.weixin.qq.com/")
        val html = get(link, headers).body
        val title = Regex("""var\s+msg_title\s*=\s*['"]([^'"]*)""").find(html)?.groupValues?.get(1)
            ?: Regex("""property="og:title"\s+content="([^"]*)"""").find(html)?.groupValues?.get(1)
            ?: "wechat"
        val videos = LinkedHashSet<String>()
        Regex("""<video[^>]+src="([^"]+)""").findAll(html).forEach {
            videos += it.groupValues[1].replace("&amp;", "&")
        }
        Regex("""(https?://mpvideo\.qpic\.cn/[^"'\\\s]+)""").findAll(html).forEach {
            videos += it.groupValues[1].replace("&amp;", "&")
        }
        val v = videos.firstOrNull { it.startsWith("http") }
            ?: throw PanException(g("这篇文章里没有找到可下载的视频（可能是纯图文，或视频地址已被加密）", "No downloadable video found in this article (it may be text only, or the video URL is encrypted)"))
        val dlHeaders = mapOf("User-Agent" to UA_IPHONE, "Referer" to "https://mp.weixin.qq.com/")
        val isM3u8 = v.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
        return ParseResult.Ready(
            url = v,
            fileName = fileBase(title, "wechat") + if (isM3u8) ".ts" else ".mp4",
            size = -1L,
            supportsRange = !isM3u8,
            headers = dlHeaders,
            hls = isM3u8,
        )
    }

    // ---------------- Pixiv 插画 ----------------

    private fun pixiv(url: String): ParseResult {
        val id = Regex("""artworks/(\d+)""").find(url)?.groupValues?.get(1)
            ?: Regex("""[?&]illust_id=(\d+)""").find(url)?.groupValues?.get(1)
            ?: throw PanException(g("没有识别到 Pixiv 作品 ID", "Could not find the Pixiv artwork ID"))
        val headers = mapOf(
            "User-Agent" to UA_CHROME,
            "Referer" to "https://www.pixiv.net/",
            "Accept" to "application/json",
        )
        val cookie = SessionStore.cookie(Platform.PIXIV)
        val reqHeaders = if (cookie.isNullOrBlank()) headers else headers + ("Cookie" to cookie)
        val root = runCatching { JSONObject(get("https://www.pixiv.net/ajax/illust/$id", reqHeaders).body) }
            .getOrNull()
        if (root == null || root.optBoolean("error", false)) {
            val msg = root?.optString("message")?.takeIf { it.isNotBlank() } ?: g("作品不存在、已删除或因年龄限制需要登录 Pixiv 账号", "Artwork does not exist, was deleted, or requires a Pixiv login due to age restrictions")
            throw PanException(g("Pixiv 返回：$msg", "Pixiv returned: $msg"))
        }
        val body = root.optJSONObject("body") ?: throw PanException(g("Pixiv 返回数据为空", "Pixiv returned empty data"))
        val urls = body.optJSONObject("urls")
        val pic = urls?.optString("original")?.takeIf { it.startsWith("http") }
            ?: throw PanException(g("Pixiv 没有返回原图地址", "Pixiv returned no original image URL"))
        val title = body.optString("illustTitle").ifBlank { "pixiv_$id" }
        val ext = pic.substringBefore('?').substringAfterLast('.', "jpg").lowercase()
            .takeIf { it in setOf("jpg", "jpeg", "png", "gif", "webp") } ?: "jpg"
        val dlHeaders = mapOf("User-Agent" to UA_CHROME, "Referer" to "https://www.pixiv.net/") +
            if (cookie.isNullOrBlank()) emptyMap() else mapOf("Cookie" to cookie)
        return ParseResult.Ready(
            url = pic,
            fileName = fileBase(title, "pixiv_$id") + ".$ext",
            size = -1L,
            supportsRange = true,
            headers = dlHeaders,
        )
    }

    // ---------------- 快手 ----------------

    private fun kuaishou(url: String): ParseResult {
        val headers = mapOf("User-Agent" to UA_IPHONE, "Referer" to "https://v.kuaishou.com/")
        val pageUrl = expand(url, headers).replace("/fw/long-video/", "/fw/photo/")
        val resp = get(pageUrl, headers)
        if (resp.code !in 200..299) throw PanException(g("快手页面访问失败（HTTP ${resp.code}）", "Kuaishou page request failed (HTTP ${resp.code})"))
        val initJson = extractInline(resp.body, "window.INIT_STATE")
            ?: throw PanException(g("快手页面改版或链接已失效（没有找到作品数据）", "Kuaishou page changed or the link has expired (no post data found)"))
        val init = runCatching { JSONObject(initJson) }.getOrElse { throw PanException(g("快手作品数据解析失败", "Failed to parse Kuaishou post data")) }
        var photo: JSONObject? = null
        for (k in init.keys()) {
            val p = init.optJSONObject(k)?.optJSONObject("photo")
            if (p != null) { photo = p; break }
        }
        val p = photo ?: throw PanException(g("快手作品不存在或已删除", "Kuaishou post does not exist or was deleted"))
        val title = if (p.isNull("caption")) "" else p.optString("caption")
        val videoUrl = p.optJSONArray("mainMvUrls")?.optJSONObject(0)?.optString("url").orEmpty()
        if (videoUrl.isBlank()) {
            throw PanException(g("该快手作品是图集或没有视频流，当前版本仅支持视频作品", "This Kuaishou post is an image set or has no video stream; only video posts are supported"))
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
            ?: throw PanException(g("没有识别到小红书笔记 ID", "Could not find the Xiaohongshu note ID"))
        val query = url.substringAfter('?', "").substringBefore('#')
        val target = "https://www.xiaohongshu.com/explore/$id" + if (query.isNotBlank()) "?$query" else ""
        val xhsCookie = SessionStore.cookie(Platform.XHS)
        val baseHeaders = mapOf(
            "User-Agent" to UA_CHROME,
            "Referer" to "https://www.xiaohongshu.com/",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        )
        val headers = if (!xhsCookie.isNullOrBlank()) baseHeaders + ("Cookie" to xhsCookie) else baseHeaders
        val resp = get(target, headers)
        if (resp.finalUrl.contains("/login") || resp.finalUrl.contains("website-login") || resp.finalUrl.contains("captcha")) {
            throw PanException(g("小红书要求登录校验：请先到「账号」页登录小红书账号，或稍后重试 / 粘贴完整分享链接", "Xiaohongshu requires login verification: sign in to Xiaohongshu on the Account tab, or try again later / paste the full share link"))
        }
        if (resp.code !in 200..299) throw PanException(g("小红书页面访问失败（HTTP ${resp.code}）", "Xiaohongshu page request failed (HTTP ${resp.code})"))
        val raw = extractInline(resp.body, "window.__INITIAL_STATE__")
            ?: throw PanException(g("小红书页面没有笔记数据（链接可能已失效或被风控）", "No note data on the Xiaohongshu page (the link may have expired or been flagged)"))
        val state = runCatching { JSONObject(raw.replace("undefined", "null")) }
            .getOrElse { throw PanException(g("小红书笔记数据解析失败", "Failed to parse Xiaohongshu note data")) }
        val note = state.optJSONObject("note")
            ?.optJSONObject("noteDetailMap")
            ?.optJSONObject(id)
            ?.optJSONObject("note")
            ?: throw PanException(g("小红书笔记不存在或已删除", "Xiaohongshu note does not exist or was deleted"))
        val title = note.optString("title").ifBlank { note.optString("desc").take(40) }
        val stream = note.optJSONObject("video")?.optJSONObject("media")?.optJSONObject("stream")
        if (stream == null) {
            // 图文笔记：取 imageList 的每张原图
            val list = note.optJSONArray("imageList")
            val items = ArrayList<ParseResult.Ready>()
            val imgHeaders = if (!xhsCookie.isNullOrBlank()) {
                mapOf("User-Agent" to UA_CHROME, "Referer" to "https://www.xiaohongshu.com/", "Cookie" to xhsCookie)
            } else {
                mapOf("User-Agent" to UA_CHROME, "Referer" to "https://www.xiaohongshu.com/")
            }
            if (list != null) {
                for (i in 0 until list.length()) {
                    val img = list.optJSONObject(i) ?: continue
                    var u = img.optString("urlDefault").takeIf { it.startsWith("http") }
                        ?: img.optString("urlPre").takeIf { it.startsWith("http") }
                    if (u == null) {
                        val info = img.optJSONArray("infoList")?.optJSONObject(0)
                        u = info?.optString("url")?.takeIf { it.startsWith("http") }
                    }
                    if (u == null) continue
                    if (u.startsWith("http://")) u = "https://" + u.removePrefix("http://")
                    val n = items.size + 1
                    items += ParseResult.Ready(
                        url = u,
                        fileName = fileBase(title, "xiaohongshu_$id") + "_$n.jpg",
                        size = -1L,
                        supportsRange = true,
                        headers = imgHeaders,
                    )
                }
            }
            if (items.isEmpty()) throw PanException(g("这条小红书笔记里没有可下载的图片或视频", "This Xiaohongshu note has no downloadable images or video"))
            return ParseResult.Images(title = title.ifBlank { g("小红书图文", "Xiaohongshu images") }, items = items)
        }
        var videoUrl = ""
        for (key in listOf("h265", "h264", "av1", "h266")) {
            val first = stream.optJSONArray(key)?.optJSONObject(0) ?: continue
            val u = first.optString("masterUrl").ifBlank { first.optString("master_url") }
            if (u.isNotBlank()) { videoUrl = u; break }
        }
        if (videoUrl.isBlank()) throw PanException(g("小红书没有返回可下载的视频流", "Xiaohongshu returned no downloadable video stream"))
        val fixed = if (videoUrl.startsWith("http://")) "https://" + videoUrl.removePrefix("http://") else videoUrl
        return ParseResult.Ready(
            url = fixed,
            fileName = fileBase(title, "xiaohongshu_$id") + ".mp4",
            size = -1L,
            supportsRange = true,
            headers = if (!xhsCookie.isNullOrBlank()) {
                mapOf(
                    "User-Agent" to UA_CHROME,
                    "Referer" to "https://www.xiaohongshu.com/",
                    "Cookie" to xhsCookie,
                )
            } else {
                mapOf("User-Agent" to UA_CHROME, "Referer" to "https://www.xiaohongshu.com/")
            },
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
            ?: throw PanException(g("没有识别到抖音作品 ID（请粘贴完整的视频分享链接）", "Could not find the Douyin post ID (please paste the full share link)"))
        val headers = mapOf("User-Agent" to UA_IPHONE, "Referer" to "https://www.iesdouyin.com/")
        val resp = runCatching { get("https://www.iesdouyin.com/share/video/$id/", headers) }.getOrNull()
            ?: throw PanException(g("抖音页面访问失败，请稍后再试", "Douyin page request failed, please try again later"))
        val html = resp.body
        val raw = extractInline(html, "window._ROUTER_DATA")
            ?: throw PanException(g("抖音触发了风控验证，暂时无法解析这个链接，请稍后再试", "Douyin triggered a risk-check verification; this link cannot be resolved right now, please try again later"))
        val router = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw PanException(g("抖音页面数据解析失败，请稍后再试", "Failed to parse Douyin page data, please try again later"))
        val loader = router.optJSONObject("loaderData") ?: throw PanException(g("抖音页面数据为空", "Douyin page data is empty"))
        var item: JSONObject? = null
        for (k in loader.keys()) {
            val v = loader.optJSONObject(k) ?: continue
            val list = v.optJSONObject("videoInfoRes")?.optJSONArray("item_list")
            if (list != null && list.length() > 0) { item = list.optJSONObject(0); break }
        }
        val it = item ?: throw PanException(g("抖音作品不存在、已删除或触发风控", "Douyin post does not exist, was deleted, or triggered risk control"))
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
            throw PanException(if (hasImages) g("该抖音作品是图文/图集，当前版本仅支持视频作品", "This Douyin post is an image/text post; only video posts are supported") else g("抖音没有返回可下载的视频流", "Douyin returned no downloadable video stream"))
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