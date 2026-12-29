package marin.cloudrip.core

import java.net.URLEncoder
import java.security.MessageDigest

/**
 * `.torrent` 种子文件 → magnet 链接（纯 Kotlin 的 bencode 解析，不依赖外部库）。
 *
 * 只做导入磁力所需的最小集合：
 * - 精确定位顶层 `info` 字典的原始字节区间，SHA-1 得到 BTIH（v1 info-hash）；
 * - 读取 `info.name` / `info.name.utf-8` 作为显示名（优先 utf-8）；
 * - 收集 `announce` 与 `announce-list` 里的所有 tracker 作为 `tr=`；
 * - 生成 `magnet:?xt=urn:btih:<hex>&dn=...&tr=...`，下载仍由 Gopeed 内核执行。
 */
object TorrentFile {

    private const val MAX_TORRENT_BYTES = 8 * 1024 * 1024

    fun isTorrent(mime: String?, displayName: String?): Boolean {
        val m = mime.orEmpty().lowercase()
        if (m == "application/x-bittorrent" || m == "application/bittorrent" || m.contains("torrent")) return true
        return displayName.orEmpty().lowercase().endsWith(".torrent")
    }

    /** 解析种子文件字节为 magnet 链接；格式不对返回 null */
    fun toMagnet(bytes: ByteArray, fallbackName: String = ""): String? {
        if (bytes.isEmpty() || bytes.size > MAX_TORRENT_BYTES) return null
        val top = runCatching { Reader(bytes).parseTop() }.getOrNull() ?: return null
        val infoRaw = top.infoRaw ?: return null
        val info = top.info as? Map<*, *> ?: return null
        val sha1 = MessageDigest.getInstance("SHA-1").digest(infoRaw)
        val hash = sha1.joinToString("") { "%02x".format(it) }
        val name = (info["name.utf-8"] as? String)?.takeIf { it.isNotBlank() }
            ?: (info["name"] as? String)?.takeIf { it.isNotBlank() }
            ?: fallbackName.substringBeforeLast('.')
        val trackers = LinkedHashSet<String>()
        (top.root["announce"] as? String)?.takeIf { it.startsWith("http") || it.startsWith("udp") }?.let { trackers.add(it) }
        (top.root["announce-list"] as? List<*>)?.forEach { tier ->
            when (tier) {
                is List<*> -> tier.forEach { t ->
                    (t as? String)?.takeIf { it.startsWith("http") || it.startsWith("udp") }?.let { trackers.add(it) }
                }
                is String -> if (tier.startsWith("http") || tier.startsWith("udp")) trackers.add(tier)
            }
        }
        val sb = StringBuilder("magnet:?xt=urn:btih:").append(hash)
        if (name.isNotBlank()) sb.append("&dn=").append(enc(name))
        for (tr in trackers) sb.append("&tr=").append(enc(tr))
        return sb.toString()
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8").replace("+", "%20")

    private data class Top(val root: Map<String, Any?>, val info: Any?, val infoRaw: ByteArray?)

    private class Reader(private val bytes: ByteArray) {
        private var pos = 0

        fun parseTop(): Top {
            if (pos >= bytes.size || bytes[pos] != 'd'.code.toByte()) error("not a dict")
            pos++
            val root = LinkedHashMap<String, Any?>()
            var info: Any? = null
            var infoRaw: ByteArray? = null
            while (pos < bytes.size && bytes[pos] != 'e'.code.toByte()) {
                val key = parseString()
                val start = pos
                val value = parseValue()
                if (key == "info") {
                    info = value
                    infoRaw = bytes.copyOfRange(start, pos)
                }
                root[key] = value
            }
            if (info == null) error("no info")
            return Top(root, info, infoRaw)
        }

        private fun parseValue(): Any? = when (val c = bytes[pos].toInt().toChar()) {
            'i' -> {
                pos++
                val end = indexOf('e'.code.toByte(), pos)
                val v = String(bytes, pos, end - pos).toLong()
                pos = end + 1
                v
            }
            'l' -> {
                pos++
                val list = ArrayList<Any?>()
                while (pos < bytes.size && bytes[pos] != 'e'.code.toByte()) list.add(parseValue())
                pos++
                list
            }
            'd' -> {
                pos++
                val map = LinkedHashMap<String, Any?>()
                while (pos < bytes.size && bytes[pos] != 'e'.code.toByte()) {
                    val k = parseString()
                    map[k] = parseValue()
                }
                pos++
                map
            }
            in '0'..'9' -> parseString()
            else -> error("unexpected token $c")
        }

        private fun parseString(): String {
            val colon = indexOf(':'.code.toByte(), pos)
            val len = String(bytes, pos, colon - pos).toInt()
            pos = colon + 1
            if (len < 0 || pos + len > bytes.size) error("bad string length")
            val s = String(bytes, pos, len, Charsets.UTF_8)
            pos += len
            return s
        }

        private fun indexOf(target: Byte, from: Int): Int {
            var i = from
            while (i < bytes.size) {
                if (bytes[i] == target) return i
                i++
            }
            error("unterminated")
        }
    }
}