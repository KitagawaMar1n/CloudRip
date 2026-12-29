package marin.cloudrip.core

/** CloudRip 用到的百度常量（仅 P2P / locatedownload 相关，来自 YunX BaiduConstants 精简） */
object BaiduConstants {
    const val APP_ID = "250528"
    const val UA_WEB =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    const val UA_NETDISK = "netdisk;12.24.6;piano;android-android;16;JSbridge4.4.0;jointBridge;1.1.0"

    const val DOWNLOAD_MODE_CDN = "cdn"
    const val DOWNLOAD_MODE_P2P = "p2p"

    const val UA_P2SP =
        "netdisk;P2SP;3.0.20.242;netdisk;8.9.7.101;PC;PC-Windows;10.0.19045;WindowsBaiduYunGuanJia"

    /** Seed 查询接口（明文 HTTP，仅该域放行 cleartext，节点地址必须经 BaiduP2pAddressPolicy 过滤） */
    const val P2P_SEED_URL = "http://nj.t.bcsp2p.baidu.com/seed"
    const val P2P_SDK_VERSION = "3.0.20.242"
    const val P2P_RANGE_SIZE = 1024 * 1024
    const val P2P_ENCRYPT_SLICE_SIZE = 8192
    const val P2P_CLIENT_TYPE = 9
    const val P2P_SCENE = "personal"
    const val P2P_USER_LEVEL = 1
}