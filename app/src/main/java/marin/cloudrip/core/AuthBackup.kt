package marin.cloudrip.core

import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 认证备份：把全部平台凭证打包成 JSON，再用「用户口令」派生的密钥做 AES-256-GCM 加密。
 *
 * 文件格式：magic(4B "CRBK") + salt(16B) + iv(12B) + 密文+tag。
 * 口令经 PBKDF2-HMAC-SHA256 迭代 120000 次派生 256 位密钥；口令错了 GCM 校验会失败返回 null。
 */
object AuthBackup {

    private val MAGIC = byteArrayOf('C'.code.toByte(), 'R'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte())
    private const val ITER = 120_000
    private const val SALT_LEN = 16
    private const val IV_LEN = 12

    private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }

    private fun derive(pass: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(pass.toCharArray(), salt, ITER, 256)
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(key, "AES")
    }

    /** 组装明文载荷：{version:1, exportedAt, sessions:{PLATFORM:cookie}} */
    fun buildPayload(): Pair<String, Int> {
        val sessions = SessionStore.exportAll()
        val o = JSONObject()
            .put("version", 1)
            .put("exportedAt", System.currentTimeMillis())
            .put("sessions", JSONObject(sessions))
        return o.toString() to sessions.size
    }

    fun encrypt(payload: String, passphrase: String): ByteArray {
        val salt = randomBytes(SALT_LEN)
        val iv = randomBytes(IV_LEN)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, derive(passphrase, salt), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(payload.toByteArray(Charsets.UTF_8))
        return MAGIC + salt + iv + ct
    }

    /** 口令错误 / 文件损坏返回 null */
    fun decrypt(bytes: ByteArray, passphrase: String): String? = runCatching {
        if (bytes.size < MAGIC.size + SALT_LEN + IV_LEN + 16) return null
        for (i in MAGIC.indices) if (bytes[i] != MAGIC[i]) return null
        val salt = bytes.copyOfRange(4, 4 + SALT_LEN)
        val iv = bytes.copyOfRange(4 + SALT_LEN, 4 + SALT_LEN + IV_LEN)
        val ct = bytes.copyOfRange(4 + SALT_LEN + IV_LEN, bytes.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, derive(passphrase, salt), GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()

    /**
     * 应用备份载荷：返回恢复的平台数。
     * @param merge true = 保留本机已有账号并覆盖同名平台；false = 先清空本机再导入
     */
    fun applyPayload(payload: String, merge: Boolean): Int {
        val o = JSONObject(payload)
        val sessions = o.optJSONObject("sessions") ?: return 0
        if (!merge) SessionStore.clearAll()
        var n = 0
        for (key in sessions.keys()) {
            // 多账号：key 形如 "QUARK"（当前账号）或 "QUARK#<id>"（额外账号）
            val platformKey = key.substringBefore('#')
            val extraId = key.substringAfter('#', "")
            val platform = runCatching { Platform.valueOf(platformKey) }.getOrNull() ?: continue
            val value = sessions.optString(key, "")
            if (value.isBlank()) continue
            if (extraId.isNotBlank()) {
                SessionStore.importExtraAccount(platform, extraId, value)
            } else {
                SessionStore.setCookie(platform, value)
            }
            n++
        }
        return n
    }
}