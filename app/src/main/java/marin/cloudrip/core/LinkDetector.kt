package marin.cloudrip.core

/**
 * 链接识别：从粘贴的整段分享文案里抽出 URL 并判断平台。
 * 纯本地正则，不联网。
 */
object LinkDetector {

    private val URL_RE = Regex("""https?://[^\s，。；、"'<>（）()【】]+""", RegexOption.IGNORE_CASE)
    private val MAGNET_RE = Regex("""magnet:\?xt=urn:btih:[a-zA-Z0-9]+[^\s]*""", RegexOption.IGNORE_CASE)

    private val rules: List<Pair<Regex, Platform>> = listOf(
        Regex("""pan\.quark\.cn/s/""") to Platform.QUARK,
        Regex("""drive\.uc\.cn/s/""") to Platform.UC,
        Regex("""pan\.baidu\.com/s/""") to Platform.BAIDU,
        Regex("""pan\.xunlei\.com/s/""") to Platform.XUNLEI,
        Regex("""(123pan\.(com|cn)|123(865|684|912)\.com)/s/|share\.123pan\.cn/""") to Platform.PAN123,
        Regex("""115\.com/s/""") to Platform.PAN115,
        Regex("""yun\.139\.com/""") to Platform.C139,
        Regex("""lanzou[a-z]?\.com/|lanzn\.com/|lanzouw\.com/""") to Platform.LANZOU,
        Regex("""(v\.douyin\.com|douyin\.com/)""") to Platform.DOUYIN,
        Regex("""(v\.kuaishou\.com|chenzhongtech\.com)""") to Platform.KUAISHOU,
        Regex("""(xhslink\.com|xiaohongshu\.com)""") to Platform.XHS,
        Regex("""(weibo\.(cn|com)|t\.cn)""") to Platform.WEIBO,
        Regex("""(b23\.tv|bilibili\.com)""") to Platform.BILIBILI,
    )

    fun detect(input: String): DetectedLink {
        val text = input.trim()
        if (text.isEmpty()) return DetectedLink(Platform.EMPTY, null, "")

        MAGNET_RE.find(text)?.let {
            return DetectedLink(Platform.MAGNET, it.value, text)
        }
        URL_RE.find(text)?.let { m ->
            val url = m.value
            for ((re, platform) in rules) {
                if (re.containsMatchIn(url)) return DetectedLink(platform, url, text)
            }
            return DetectedLink(Platform.DIRECT, url, text)
        }
        return DetectedLink(Platform.UNKNOWN, null, text)
    }

    /** 从分享文案中抽取 4 位提取码（"提取码: abcd" / "?pwd=abcd"），没有则 null */
    fun extractPasscode(input: String): String? {
        val m = Regex("""(?:提取码|密码|口令|pwd|code)\s*[:：=]?\s*([a-zA-Z0-9]{4}(?![a-zA-Z0-9]))""").find(input)
            ?: Regex("""[?&#]pwd=([a-zA-Z0-9]+)""").find(input)
        return m?.groupValues?.getOrNull(1)
    }
}