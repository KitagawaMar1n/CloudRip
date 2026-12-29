package marin.cloudrip.core

import marin.cloudrip.ui.g

import android.util.Base64
import java.math.BigInteger
import java.security.SecureRandom

/**
 * 115「电脑端」下载接口（proapi.115.com/app/chrome/downurl）的请求/响应加解密。
 * 参考 YunX 的 Pan115Crypto（与 115drive-webdav / 115-minus 两份参考实现逐字节一致）。
 *
 * 协议结构：
 * - 请求：data = base64( RSA( 16字节随机key || XOR(明文payload, key) ) )，RSA 1024 位、e=65537、128 字节分块；
 * - 响应：base64( RSA密文 ) → 前 16 字节是服务端 salt，剩余部分按 12/4 两段 XOR 解出明文 JSON。
 * 这里的「RSA 解密」只是公钥 modPow（服务端用私钥“加密”，本质是签名）。
 */
internal object Pan115Crypto {

    /** XOR 密钥表（144 字节，与参考实现逐字节一致，不要改） */
    private val KEY_TABLE = intArrayOf(
        0xf0, 0xe5, 0x69, 0xae, 0xbf, 0xdc, 0xbf, 0x8a,
        0x1a, 0x45, 0xe8, 0xbe, 0x7d, 0xa6, 0x73, 0xb8,
        0xde, 0x8f, 0xe7, 0xc4, 0x45, 0xda, 0x86, 0xc4,
        0x9b, 0x64, 0x8b, 0x14, 0x6a, 0xb4, 0xf1, 0xaa,
        0x38, 0x01, 0x35, 0x9e, 0x26, 0x69, 0x2c, 0x86,
        0x00, 0x6b, 0x4f, 0xa5, 0x36, 0x34, 0x62, 0xa6,
        0x2a, 0x96, 0x68, 0x18, 0xf2, 0x4a, 0xfd, 0xbd,
        0x6b, 0x97, 0x8f, 0x4d, 0x8f, 0x89, 0x13, 0xb7,
        0x6c, 0x8e, 0x93, 0xed, 0x0e, 0x0d, 0x48, 0x3e,
        0xd7, 0x2f, 0x88, 0xd8, 0xfe, 0xfe, 0x7e, 0x86,
        0x50, 0x95, 0x4f, 0xd1, 0xeb, 0x83, 0x26, 0x34,
        0xdb, 0x66, 0x7b, 0x9c, 0x7e, 0x9d, 0x7a, 0x81,
        0x32, 0xea, 0xb6, 0x33, 0xde, 0x3a, 0xa9, 0x59,
        0x34, 0x66, 0x3b, 0xaa, 0xba, 0x81, 0x60, 0x48,
        0xb9, 0xd5, 0x81, 0x9c, 0xf8, 0x6c, 0x84, 0x77,
        0xff, 0x54, 0x78, 0x26, 0x5f, 0xbe, 0xe8, 0x1e,
        0x36, 0x9f, 0x34, 0x80, 0x5c, 0x45, 0x2c, 0x9b,
        0x76, 0xd5, 0x1b, 0x8f, 0xcc, 0xc3, 0xb8, 0xf5,
    )

    private val LONG_KEY = intArrayOf(
        0x78, 0x06, 0xad, 0x4c, 0x33, 0x86, 0x5d, 0x18, 0x4c, 0x01, 0x3f, 0x46,
    )

    /** 1024 位 RSA 公钥模数（115 电脑端内置公钥） */
    private val MODULUS = BigInteger(
        "8686980c0f5a24c4b9d43020cd2c22703ff3f450756529058b1cf88f09b86021" +
            "36477198a6e2683149659bd122c33592fdb5ad47944ad1ea4d36c6b172aad633" +
            "8c3bb6ac6227502d010993ac967d1aef00f0c8e038de2e4d3bc2ec368af2e9f1" +
            "0a6f1eda4f7262f136420c07c331b871bf139f74f3010e3c4fe57df3afb71683",
        16,
    )

    private val EXPONENT = BigInteger.valueOf(0x10001L)

    private const val RSA_ENCODE_BLOCK = 117
    private const val RSA_BLOCK = 128

    private val random = SecureRandom()

    fun newKey(): ByteArray = ByteArray(16).also { random.nextBytes(it) }

    fun encode(payload: String, key: ByteArray): String {
        require(key.size == 16) { g("115 下载协议 key 必须是 16 字节", "115 download protocol key must be 16 bytes") }
        val body = payload.toByteArray(Charsets.UTF_8)
        symmetricEncode(body, key)
        val plain = ByteArray(16 + body.size)
        System.arraycopy(key, 0, plain, 0, 16)
        System.arraycopy(body, 0, plain, 16, body.size)
        return Base64.encodeToString(rsaEncrypt(plain), Base64.NO_WRAP)
    }

    fun decode(data: String, key: ByteArray): String {
        require(key.size == 16) { g("115 下载协议 key 必须是 16 字节", "115 download protocol key must be 16 bytes") }
        val decrypted = rsaDecrypt(Base64.decode(data, Base64.DEFAULT))
        check(decrypted.size > 16) { g("115 下载响应长度异常", "Abnormal 115 download response length") }
        val salt = decrypted.copyOfRange(0, 16)
        val body = decrypted.copyOfRange(16, decrypted.size)
        symmetricDecode(body, key, salt)
        return String(body, Charsets.UTF_8)
    }

    private fun symmetricEncode(data: ByteArray, key: ByteArray) {
        xorTransform(data, deriveKey(key, 4))
        data.reverse()
        xorTransform(data, ByteArray(LONG_KEY.size) { LONG_KEY[it].toByte() })
    }

    private fun symmetricDecode(data: ByteArray, key: ByteArray, salt: ByteArray) {
        xorTransform(data, deriveKey(salt, 12))
        data.reverse()
        xorTransform(data, deriveKey(key, 4))
    }

    private fun deriveKey(seed: ByteArray, size: Int): ByteArray {
        val out = ByteArray(size)
        for (i in 0 until size) {
            val left = KEY_TABLE[size * i]
            val right = KEY_TABLE[size * (size - 1 - i)]
            out[i] = (((seed[i % seed.size].toInt() and 0xff) + left) and 0xff xor right).toByte()
        }
        return out
    }

    private fun xorTransform(data: ByteArray, key: ByteArray) {
        val offset = data.size % 4
        for (i in 0 until offset) {
            data[i] = (data[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        for (i in offset until data.size) {
            data[i] = (data[i].toInt() xor key[(i - offset) % key.size].toInt()).toByte()
        }
    }

    private fun rsaEncrypt(input: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var offset = 0
        while (offset < input.size) {
            val size = minOf(RSA_ENCODE_BLOCK, input.size - offset)
            val block = ByteArray(RSA_BLOCK) { 0xff.toByte() }
            block[0] = 0
            block[1] = 2
            val separator = RSA_BLOCK - size - 1
            block[separator] = 0
            System.arraycopy(input, offset, block, separator + 1, size)
            out.write(toFixedLength(BigInteger(1, block).modPow(EXPONENT, MODULUS)))
            offset += size
        }
        return out.toByteArray()
    }

    private fun rsaDecrypt(input: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var offset = 0
        while (offset < input.size) {
            val size = minOf(RSA_BLOCK, input.size - offset)
            val block = input.copyOfRange(offset, offset + size)
            val plain = toFixedLength(BigInteger(1, block).modPow(EXPONENT, MODULUS))
            var start = -1
            for (i in 2 until plain.size) {
                if (plain[i] == 0.toByte()) {
                    start = i + 1
                    break
                }
            }
            check(start in 1 until plain.size) { g("115 下载响应缺少 RSA 分隔符", "115 download response is missing the RSA separator") }
            out.write(plain, start, plain.size - start)
            offset += size
        }
        return out.toByteArray()
    }

    private fun toFixedLength(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        if (raw.size == RSA_BLOCK) return raw
        val out = ByteArray(RSA_BLOCK)
        if (raw.size > RSA_BLOCK) {
            System.arraycopy(raw, raw.size - RSA_BLOCK, out, 0, RSA_BLOCK)
        } else {
            System.arraycopy(raw, 0, out, RSA_BLOCK - raw.size, raw.size)
        }
        return out
    }
}