package marin.cloudrip.core

import android.content.Context
import java.security.MessageDigest
import kotlin.random.Random

/**
 * 迅雷设备指纹（持久化，每台设备唯一）：
 * deviceId / peerID 随机 32 位 hex，devicesign = `div101.<deviceId><md5(sha1(deviceId+package+appid+appkey))>`。
 * 账号密码/短信登录的请求体必须带同一套指纹，否则迅雷会判成异常设备（userinfo_expired）。
 */
object XunleiDevice {

    private const val PREFS = "xunlei_device_fp"
    private const val PACKAGE_NAME = "com.xunlei.downloadprovider"
    private const val APPID = "40"
    private const val APP_KEY = "34a062aaa22f906fca4fefe9fb3a3021"
    private const val HEX = "0123456789abcdef"

    @Volatile
    private var ctx: Context? = null

    // 未初始化时的兜底（与 XunleiApi 内默认设备号一致）
    @Volatile
    private var deviceId = "78a70629a2b17d0b4302317ffa94807a"

    @Volatile
    private var peerId = "92df4c42e0926ff55f1c605ebe4c3754"

    @Volatile
    private var deviceSign = "div101.78a70629a2b17d0b4302317ffa94807a31491e163e795b39e798ed33ae58858b"

    fun init(context: Context) {
        if (ctx != null) return
        synchronized(this) {
            if (ctx != null) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val saved = prefs.getString("device_id", null)
            if (!saved.isNullOrBlank()) {
                deviceId = saved
                peerId = prefs.getString("peer_id", peerId) ?: peerId
                deviceSign = prefs.getString("device_sign", deviceSign) ?: deviceSign
            } else {
                val id = randomHex(32)
                val peer = randomHex(32)
                val sign = buildSign(id)
                prefs.edit()
                    .putString("device_id", id)
                    .putString("peer_id", peer)
                    .putString("device_sign", sign)
                    .apply()
                deviceId = id
                peerId = peer
                deviceSign = sign
            }
            ctx = context.applicationContext
        }
    }

    fun deviceId(): String = deviceId

    fun peerId(): String = peerId

    fun deviceSign(): String = deviceSign

    private fun buildSign(id: String): String {
        val base = id + PACKAGE_NAME + APPID + APP_KEY
        val sha1 = MessageDigest.getInstance("SHA-1").digest(base.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val md5 = MessageDigest.getInstance("MD5").digest(sha1.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "div101.$id$md5"
    }

    private fun randomHex(len: Int): String = buildString {
        repeat(len) { append(HEX[Random.nextInt(16)]) }
    }
}