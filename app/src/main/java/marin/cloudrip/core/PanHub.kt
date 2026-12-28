package marin.cloudrip.core

/**
 * 网盘解析中枢：除夸克/UC 外的平台（迅雷、百度、123、139）统一在这里分派。
 * ShareBrowserScreen 只调这几个函数，不关心各平台协议差异。
 */
object PanHub {

    /** 四个新平台的分享 ID 提取 */
    fun pwdIdOf(platform: Platform, url: String): String? = when (platform) {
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
        else -> null
    }

    /** 各平台「根目录」的 fid 表示 */
    fun rootFid(platform: Platform): String = when (platform) {
        Platform.PAN123 -> "0"
        Platform.C139 -> "root"
        Platform.BAIDU -> "/"
        else -> ""
    }

    /** 取下载直链是否需要登录（四个平台现已全部支持取链） */
    fun supportsDownload(platform: Platform): Boolean =
        platform == Platform.PAN123 || platform == Platform.C139 ||
            platform == Platform.XUNLEI || platform == Platform.BAIDU

    /** 解析根目录：返回 stoken/title/文件列表 */
    suspend fun resolve(platform: Platform, pwdId: String, passcode: String): PanApi.ShareData =
        when (platform) {
            Platform.XUNLEI -> XunleiApi.resolve(pwdId, passcode)
            Platform.BAIDU -> BaiduApi.resolve(pwdId, passcode, SessionStore.cookie(Platform.BAIDU).orEmpty())
            Platform.PAN123 -> Pan123Api.resolve(pwdId, passcode)
            Platform.C139 -> Pan139Api.resolve(pwdId, passcode)
            else -> throw PanException("不支持的平台：${platform.label}")
        }

    /** 列目录（fid 传 rootFid 表示回到根目录） */
    suspend fun listAll(
        platform: Platform,
        pwdId: String,
        stoken: String,
        passcode: String,
        fid: String,
    ): Pair<List<PanFile>, Int> = when (platform) {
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
        else -> throw PanException("不支持的平台：${platform.label}")
    }

    /** 取单个文件的下载直链 */
    suspend fun getDownloadUrl(
        platform: Platform,
        pwdId: String,
        stoken: String,
        passcode: String,
        file: PanFile,
    ): PanApi.DownloadLink = when (platform) {
        Platform.PAN123 -> {
            val token = SessionStore.cookie(Platform.PAN123).orEmpty()
            Pan123Api.downloadUrl(pwdId, file, token)
        }
        Platform.C139 -> {
            val cookie = SessionStore.cookie(Platform.C139).orEmpty()
            if (cookie.isBlank()) throw PanException("需要登录 139 云盘账号后才能取直链（到「账号」页粘贴 Cookie）")
            Pan139Api.downloadUrl(pwdId, file, cookie)
        }
        Platform.XUNLEI -> {
            val tokenStr = SessionStore.cookie(Platform.XUNLEI).orEmpty()
            if (tokenStr.isBlank()) throw PanException("需要登录迅雷云盘账号后才能取直链（到「账号」页登录）")
            XunleiApi.downloadUrl(pwdId, stoken, file, tokenStr)
        }
        Platform.BAIDU -> {
            val cookie = SessionStore.cookie(Platform.BAIDU).orEmpty()
            if (cookie.isBlank()) throw PanException("需要登录百度网盘账号后才能取直链（到「账号」页登录）")
            BaiduApi.downloadUrl(pwdId, stoken, file, cookie)
        }
        else -> throw PanException("不支持的平台：${platform.label}")
    }
}