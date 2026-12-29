package marin.cloudrip.ui

import androidx.compose.runtime.compositionLocalOf

/** 当前界面是否使用简体中文（由 MainActivity 根据 LangPrefs 提供） */
val LocalAppZh = compositionLocalOf { true }

/** 轻量双语：中文环境返回 zh，其余返回 en（批46 多语言第一批） */
@androidx.compose.runtime.Composable
fun tr(zh: String, en: String): String = if (LocalAppZh.current) zh else en

/** 平台名称的中英双语文案（账号页先接入，其他页面后续替换 platform.label） */
@androidx.compose.runtime.Composable
fun platformName(p: marin.cloudrip.core.Platform): String = when (p) {
    marin.cloudrip.core.Platform.DIRECT -> tr("直链", "Direct link")
    marin.cloudrip.core.Platform.QUARK -> tr("夸克网盘", "Quark Drive")
    marin.cloudrip.core.Platform.UC -> tr("UC 网盘", "UC Drive")
    marin.cloudrip.core.Platform.BAIDU -> tr("百度网盘", "Baidu Netdisk")
    marin.cloudrip.core.Platform.XUNLEI -> tr("迅雷云盘", "Xunlei Drive")
    marin.cloudrip.core.Platform.PAN123 -> tr("123 云盘", "123 Pan")
    marin.cloudrip.core.Platform.PAN115 -> tr("115 网盘", "115 Drive")
    marin.cloudrip.core.Platform.C139 -> tr("139 网盘", "139 Drive")
    marin.cloudrip.core.Platform.LANZOU -> tr("蓝奏云", "Lanzou Cloud")
    marin.cloudrip.core.Platform.ILANZOU -> tr("蓝奏优享", "Lanzou Pro")
    marin.cloudrip.core.Platform.GUANGYA -> tr("光鸭云盘", "GuangYa Drive")
    marin.cloudrip.core.Platform.BILIBILI -> tr("哔哩哔哩", "Bilibili")
    marin.cloudrip.core.Platform.XHS -> tr("小红书", "Xiaohongshu")
    marin.cloudrip.core.Platform.DOUYIN -> tr("抖音", "Douyin")
    marin.cloudrip.core.Platform.KUAISHOU -> tr("快手", "Kuaishou")
    marin.cloudrip.core.Platform.WEIBO -> tr("微博", "Weibo")
    marin.cloudrip.core.Platform.ACFUN -> tr("AcFun", "AcFun")
    marin.cloudrip.core.Platform.WECHAT -> tr("微信公众号", "WeChat Official Account")
    marin.cloudrip.core.Platform.PIXIV -> tr("Pixiv", "Pixiv")
    marin.cloudrip.core.Platform.MAGNET -> tr("磁力链接", "Magnet link")
    else -> p.label
}


/** 非组合上下文（Toast / 纯函数 / 数据整理）用的全局双语：由 LangPrefs 当前语言决定 */
fun g(zh: String, en: String): String = if (marin.cloudrip.core.LangPrefs.currentIsZh) zh else en


/** 非组合上下文用的平台名称（读全局语言） */
fun platformNamePlain(p: marin.cloudrip.core.Platform): String = when (p) {
    marin.cloudrip.core.Platform.QUARK -> g("夸克网盘", "Quark Drive")
    marin.cloudrip.core.Platform.UC -> g("UC 网盘", "UC Drive")
    marin.cloudrip.core.Platform.BAIDU -> g("百度网盘", "Baidu Netdisk")
    marin.cloudrip.core.Platform.XUNLEI -> g("迅雷云盘", "Xunlei Drive")
    marin.cloudrip.core.Platform.PAN123 -> g("123 云盘", "123 Pan")
    marin.cloudrip.core.Platform.PAN115 -> g("115 网盘", "115 Drive")
    marin.cloudrip.core.Platform.C139 -> g("139 网盘", "139 Drive")
    marin.cloudrip.core.Platform.LANZOU -> g("蓝奏云", "Lanzou Cloud")
    marin.cloudrip.core.Platform.ILANZOU -> g("蓝奏优享", "Lanzou Pro")
    marin.cloudrip.core.Platform.GUANGYA -> g("光鸭云盘", "GuangYa Drive")
    marin.cloudrip.core.Platform.BILIBILI -> g("哔哩哔哩", "Bilibili")
    marin.cloudrip.core.Platform.XHS -> g("小红书", "Xiaohongshu")
    marin.cloudrip.core.Platform.DIRECT -> g("直链", "Direct link")
    marin.cloudrip.core.Platform.DOUYIN -> g("抖音", "Douyin")
    marin.cloudrip.core.Platform.KUAISHOU -> g("快手", "Kuaishou")
    marin.cloudrip.core.Platform.WEIBO -> g("微博", "Weibo")
    marin.cloudrip.core.Platform.ACFUN -> g("AcFun", "AcFun")
    marin.cloudrip.core.Platform.WECHAT -> g("微信公众号", "WeChat Official Account")
    marin.cloudrip.core.Platform.PIXIV -> g("Pixiv", "Pixiv")
    marin.cloudrip.core.Platform.MAGNET -> g("磁力链接", "Magnet link")
    marin.cloudrip.core.Platform.UNKNOWN -> g("未知链接", "Unknown link")
    marin.cloudrip.core.Platform.EMPTY -> g("空", "Empty")
    else -> p.label
}
