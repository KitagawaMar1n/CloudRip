package marin.cloudrip.core

/**
 * 链接识别：从粘贴的整段分享文案里抽出 URL 并判断平台。
 * 纯本地正则，不联网。
 */
object LinkDetector {

    private val URL_RE = Regex("""https?://[^\s，。；、"'<>（）()【】]+""", RegexOption.IGNORE_CASE)
    private val MAGNET_RE = Regex("""magnet:\?xt=urn:btih:[a-zA-Z0-9]+[^\s]*""", RegexOption.IGNORE_CASE)
    private val THUNDER_RE = Regex("""thunder://[A-Za-z0-9+/=]+""")

    private val rules: List<Pair<Regex, Platform>> = listOf(
        Regex("""pan\.quark\.cn/s/""") to Platform.QUARK,
        Regex("""drive\.uc\.cn/s/""") to Platform.UC,
        Regex("""pan\.baidu\.com/s/""") to Platform.BAIDU,
        Regex("""pan\.xunlei\.com/s/""") to Platform.XUNLEI,
        Regex("""(123pan\.(com|cn)|123(865|684|912)\.com)/s/|share\.123pan\.cn/""") to Platform.PAN123,
        Regex("""115(?:cdn|rc)?\.com/(?:s/|sw[A-Za-z0-9]{6,}-)""") to Platform.PAN115,
        Regex("""yun\.139\.com/""") to Platform.C139,
        // 蓝奏优享版必须排在蓝奏云前面，否则 ilanzou.com 会被蓝奏域名族吃掉
        Regex("""ilanzou\.(?:com|net|org|cn)/s/""") to Platform.ILANZOU,
        Regex("""guangyapan\.com/s/""") to Platform.GUANGYA,
        Regex("""(?:lanzou[a-z0-9-]*|lan[zs]o[ux]|lanzn)\.(?:com|net|org|cn)/""") to Platform.LANZOU,
        Regex("""(v\.douyin\.com|douyin\.com/)""") to Platform.DOUYIN,
        Regex("""(v\.kuaishou\.com|chenzhongtech\.com)""") to Platform.KUAISHOU,
        Regex("""(xhslink\.com|xiaohongshu\.com)""") to Platform.XHS,
        Regex("""(weibo\.(cn|com)|t\.cn)""") to Platform.WEIBO,
        Regex("""acfun\.cn/v/ac\d+""") to Platform.ACFUN,
        Regex("""mp\.weixin\.qq\.com/s""") to Platform.WECHAT,
        Regex("""pixiv\.net/(?:[a-z]{2}/)?artworks/\d+|pixiv\.net/member_illust\.php\?.*illust_id=\d+""") to Platform.PIXIV,
        Regex("""(b23\.tv|bilibili\.com)""") to Platform.BILIBILI,
    )

    fun detect(input: String): DetectedLink {
        val text = input.trim()
        if (text.isEmpty()) return DetectedLink(Platform.EMPTY, null, "")

        MAGNET_RE.find(text)?.let {
            return DetectedLink(Platform.MAGNET, it.value, text)
        }
        // 迅雷专链 thunder://<base64>：解出真实地址后按普通链接/magnet 继续识别
        THUNDER_RE.find(text)?.let { m ->
            val inner = MagnetLink.decodeThunder(m.value)
            if (inner != null) {
                val d = detect(inner)
                if (d.platform != Platform.UNKNOWN && d.platform != Platform.EMPTY && d.url != null) {
                    return DetectedLink(d.platform, d.url, text)
                }
            }
            return DetectedLink(Platform.UNKNOWN, null, text)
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