package marin.cloudrip.core

import marin.cloudrip.ui.g
import marin.cloudrip.ui.platformNamePlain

/**
 * 网盘解析中枢：夸克/UC（委托 PanApi）与迅雷、百度、123、139、115、蓝奏云、蓝奏优享、光鸭云盘统一在这里分派。
 * ShareBrowserScreen 只调这几个函数，不关心各平台协议差异。
 */
object PanHub {

    /** 各平台的分享 ID 提取（蓝奏云比较特殊：整个规范化 URL 当 pwdId，页面解析需要它） */
    fun pwdIdOf(platform: Platform, url: String): String? = when (platform) {
        Platform.QUARK, Platform.UC -> PanApi.pwdIdOf(platform, url)
        Platform.XUNLEI ->
            Regex("pan\\.xunlei\\.com/s/([A-Za-z0-9_-]+)").find(url)?.groupValues?.get(1)
        Platform.BAIDU ->
            Regex("pan\\.baidu\\.com/s/(1[A-Za-z0-9_-]+)").find(url)?.groupValues?.get(1)
        Platform.PAN123 ->
            (Regex("123(?:865|pan|684)\\.(?:com|cn)/s/([A-Za-z0-9]+-[A-Za-z0-9]+)").find(url)
                ?: Regex("share\\.123pan\\.cn/123pan/([A-Za-z0-9-]+)").find(url)
                ?: Regex("api/srr\\?sk=([A-Za-z0-9-]+)").find(url))?.groupValues?.get(1)
        Platform.C139 ->
            (Regex("shareweb/.*?/w/i/([A-Za-z0-9_-]+)").find(url)
                ?: Regex("/w/i/([A-Za-z0-9_-]+)").find(url))?.groupValues?.get(1)
        Platform.PAN115 ->
            (Regex("115(?:cdn|rc)?\\.com/s/(sw[A-Za-z0-9]+)", RegexOption.IGNORE_CASE).find(url)
                ?: Regex("115(?:cdn|rc)?\\.com/(sw[A-Za-z0-9]{8,})-([A-Za-z0-9]{4,8})", RegexOption.IGNORE_CASE).find(url))
                ?.groupValues?.get(1)
        Platform.LANZOU -> LanzouApi.normalizeShareUrl(url).takeIf { it.startsWith("http") }
        Platform.ILANZOU -> PanILanzouApi.shareIdOf(url)
        Platform.GUANGYA -> GuangYaApi.shareIdOf(url)
        else -> null
    }

    /** 提取码也可能藏在 URL 里：115 的 `?password=` / 口令链接 `swxxxx-提取码`、蓝奏的 `?pwd=` */
    fun passcodeFromUrl(platform: Platform, url: String): String? = when (platform) {
        Platform.PAN115 ->
            Regex("""[?&]password=([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
                ?: Regex("""115(?:cdn|rc)?\.com/sw[A-Za-z0-9]{8,}-([A-Za-z0-9]{4,8})""", RegexOption.IGNORE_CASE)
                    .find(url)?.groupValues?.get(1)
        Platform.GUANGYA ->
            Regex("""[?&](?:pwd|code)=([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
        else -> null
    }

    /** 各平台「根目录」的 fid 表示 */
    fun rootFid(platform: Platform): String = when (platform) {
        Platform.QUARK, Platform.UC -> "0"
        Platform.PAN123 -> "0"
        Platform.C139 -> "root"
        Platform.BAIDU -> "/"
        Platform.PAN115 -> "0"
        else -> ""
    }

    /** 取下载直链：当前已接入的平台全部支持取链 */
    fun supportsDownload(platform: Platform): Boolean = when (platform) {
        Platform.QUARK, Platform.UC, Platform.PAN123, Platform.C139, Platform.XUNLEI, Platform.BAIDU,
        Platform.PAN115, Platform.LANZOU, Platform.ILANZOU, Platform.GUANGYA -> true
        else -> false
    }

    /** 匿名即可取链、不需要登录的平台（浏览页不显示未登录提示） */
    fun anonymousDownload(platform: Platform): Boolean =
        platform == Platform.LANZOU || platform == Platform.ILANZOU

    /** 解析根目录：返回 stoken/title/文件列表 */
    suspend fun resolve(platform: Platform, pwdId: String, passcode: String): PanApi.ShareData =
        when (platform) {
            Platform.QUARK, Platform.UC -> PanApi.resolveShare(platform, pwdId, passcode)
            Platform.XUNLEI -> XunleiApi.resolve(pwdId, passcode)
            Platform.BAIDU -> BaiduApi.resolve(pwdId, passcode, SessionStore.cookie(Platform.BAIDU).orEmpty())
            Platform.PAN123 -> Pan123Api.resolve(pwdId, passcode)
            Platform.C139 -> Pan139Api.resolve(pwdId, passcode)
            Platform.PAN115 -> Pan115Api.resolveShare(pwdId, passcode, SessionStore.cookie(Platform.PAN115).orEmpty())
            Platform.LANZOU -> LanzouApi.resolve(pwdId, passcode.ifBlank { null })
            Platform.ILANZOU -> PanILanzouApi.resolveShare(pwdId)
            Platform.GUANGYA -> GuangYaApi.resolve(pwdId, passcode)
            else -> throw PanException(g("不支持的平台：${platformNamePlain(platform)}", "Unsupported platform: ${platformNamePlain(platform)}"))
        }

    /** 列目录（fid 传 rootFid 表示回到根目录） */
    suspend fun listAll(
        platform: Platform,
        pwdId: String,
        stoken: String,
        passcode: String,
        fid: String,
    ): Pair<List<PanFile>, Int> = when (platform) {
        Platform.QUARK, Platform.UC -> PanApi.listAll(platform, pwdId, stoken, fid.ifBlank { "0" })
        Platform.PAN123 -> Pan123Api.listAll(pwdId, passcode, fid.ifBlank { "0" })
        Platform.C139 -> Pan139Api.listAll(pwdId, passcode, fid.ifBlank { "root" })
        Platform.XUNLEI -> {
            if (fid.isBlank()) {
                val s = XunleiApi.resolve(pwdId, passcode)
                s.files to s.total
            } else {
                val files = XunleiApi.listDir(pwdId, stoken, fid)
                files to files.size
            }
        }
        Platform.BAIDU -> {
            val dir = fid.ifBlank { "/" }
            val (files, total) = BaiduApi.listDir(pwdId, stoken, dir, SessionStore.cookie(Platform.BAIDU).orEmpty())
            files to total
        }
        Platform.PAN115 -> {
            val cookie = SessionStore.cookie(Platform.PAN115).orEmpty()
            val receiveCode = Pan115Api.decodeToken(stoken).first.ifBlank { passcode }
            Pan115Api.listAll(pwdId, receiveCode, fid.ifBlank { "0" }, cookie)
        }
        Platform.LANZOU -> LanzouApi.listAll(pwdId, passcode.ifBlank { null }, fid)
        Platform.ILANZOU -> PanILanzouApi.listAll(pwdId, fid)
        Platform.GUANGYA -> {
            val token = runCatching { GuangYaApi.getShareAccessToken(pwdId, passcode) }.getOrDefault(stoken)
            val files = GuangYaApi.listAll(token, fid)
            files to files.size
        }
        else -> throw PanException(g("不支持的平台：${platformNamePlain(platform)}", "Unsupported platform: ${platformNamePlain(platform)}"))
    }

    /** 取单个文件的下载直链（含下载该直链必须携带的请求头） */
    suspend fun getDownloadUrl(
        platform: Platform,
        pwdId: String,
        stoken: String,
        passcode: String,
        file: PanFile,
    ): PanApi.DownloadLink = when (platform) {
        Platform.QUARK, Platform.UC -> PanApi.getDownloadUrl(platform, pwdId, stoken, file)
        Platform.PAN123 -> {
            val token = SessionStore.cookie(Platform.PAN123).orEmpty()
            Pan123Api.downloadUrl(pwdId, file, token)
        }
        Platform.C139 -> {
            val cookie = SessionStore.cookie(Platform.C139).orEmpty()
            if (cookie.isBlank()) throw PanException(g("需要登录 139 云盘账号后才能取直链（到「账号」页粘贴 Cookie）", "Sign in to your 139 Drive account to get a direct link (paste the Cookie on the Account tab)"))
            Pan139Api.downloadUrl(pwdId, file, cookie)
        }
        Platform.XUNLEI -> {
            val tokenStr = SessionStore.cookie(Platform.XUNLEI).orEmpty()
            if (tokenStr.isBlank()) throw PanException(g("需要登录迅雷云盘账号后才能取直链（到「账号」页登录）", "Sign in to your Xunlei Drive account to get a direct link (on the Account tab)"))
            XunleiApi.downloadUrl(pwdId, stoken, file, tokenStr)
        }
        Platform.BAIDU -> {
            val cookie = SessionStore.cookie(Platform.BAIDU).orEmpty()
            if (cookie.isBlank()) throw PanException(g("需要登录百度网盘账号后才能取直链（到「账号」页登录）", "Sign in to your Baidu Netdisk account to get a direct link (on the Account tab)"))
            BaiduApi.downloadUrl(pwdId, stoken, file, cookie)
        }
        Platform.PAN115 -> {
            val cookie = SessionStore.cookie(Platform.PAN115).orEmpty()
            val (receiveCode, sharerUid) = Pan115Api.decodeToken(stoken).let { (c, u) ->
                (c.ifBlank { passcode }) to u
            }
            val link = Pan115Api.downloadShareFile(pwdId, receiveCode, sharerUid, file, cookie)
            // 115 直链必须带：登录 Cookie + 取链响应下发的 900 秒 CDN Cookie（缺一即 403 no cookie value）、
            // 客户端 UA（与取链一致）、Referer
            PanApi.DownloadLink(
                url = link.url,
                headers = mapOf(
                    "Cookie" to Pan115Api.mergeCookies(cookie, link.cdnCookie),
                    "User-Agent" to Pan115Api.CLIENT_UA,
                    "Referer" to Pan115Api.DOWNLOAD_REFERER,
                ).filterValues { it.isNotBlank() },
            )
        }
        Platform.LANZOU -> {
            val link = LanzouApi.downloadUrl(pwdId, passcode.ifBlank { null }, file)
            val nodeOrigin = runCatching { java.net.URI(link.url) }.getOrNull()
                ?.let { "${it.scheme}://${it.host}" } ?: "https://pan.lanzoui.com"
            PanApi.DownloadLink(
                url = link.url,
                headers = mapOf(
                    "User-Agent" to LanzouApi.WEB_UA,
                    "Referer" to "$nodeOrigin/",
                    "Cookie" to "down_ip=1",
                ),
            )
        }
        Platform.ILANZOU -> {
            val url = PanILanzouApi.downloadUrl(pwdId, file)
            PanApi.DownloadLink(
                url = url,
                headers = mapOf(
                    "User-Agent" to PanILanzouApi.WEB_UA,
                    "Referer" to PanILanzouApi.DOWNLOAD_REFERER,
                    "Origin" to "https://www.ilanzou.com",
                ),
            )
        }
        Platform.GUANGYA -> {
            val token = runCatching { GuangYaApi.getShareAccessToken(pwdId, passcode) }.getOrDefault(stoken)
            val (link, cleanupFid) = try {
                GuangYaApi.getShareDownloadUrl(file, token) to ""
            } catch (e: GuangYaShareRestrictedException) {
                // 分享者未开启免登录下载：登录光鸭后转存到个人盘临时目录，再从个人盘取链
                val accountToken = GuangYaSession.accessToken()
                    ?: throw PanException(g("光鸭的这个分享需要登录后才能下载（分享者未开启免登录下载），请先到「账号」页登录光鸭云盘", "This GuangYa share requires login to download (the sharer disabled guest downloads). Sign in to GuangYa Drive on the Account tab first"))
                val freshToken = runCatching { GuangYaApi.getShareAccessToken(pwdId, passcode) }.getOrDefault(token)
                val (transferred, folderId) = GuangYaApi.transferAndGetLink(pwdId, passcode, freshToken, file, accountToken)
                transferred to folderId
            }
            PanApi.DownloadLink(
                url = link.url,
                headers = mapOf(
                    "User-Agent" to GuangYaApi.WEB_UA,
                    "Referer" to GuangYaApi.DOWNLOAD_REFERER,
                ),
                cleanupFid = cleanupFid,
            )
        }
        else -> throw PanException(g("不支持的平台：${platformNamePlain(platform)}", "Unsupported platform: ${platformNamePlain(platform)}"))
    }
}