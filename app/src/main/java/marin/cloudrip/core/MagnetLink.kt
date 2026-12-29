package marin.cloudrip.core

import marin.cloudrip.ui.g

import java.net.URLDecoder

/**
 * 磁力链接（`magnet:?xt=urn:btih:...`）的识别与信息提取。
 *
 * 磁力链接不是标准 URL（没有 authority，`?` 后面是 `&` 连接的参数，`dn` 里还可能带空格），
 * 所以这里只做够用的纯字符串解析：识别 scheme、取 `dn`（显示名）、取 `xt=urn:btih:` 的 info hash。
 * 真正的种子名与文件列表由 Gopeed 内核解析出元数据后给出，不在这里猜。
 */
object MagnetLink {

    private const val SCHEME = "magnet:"

    /** 磁力的 info hash：`xt=urn:btih:<40 位 hex 或 32 位 base32>` */
    private val BTIH = Regex("(?i)xt=urn:btih:([A-Za-z0-9]+)")

    /** `dn` 里的换行/制表符：显示名要进通知栏与列表，先压成空格 */
    private val BLANK_CHARS = Regex("[\\r\\n\\t]+")

    /** 显示名上限：`dn` 可能很长，截断后 UI 与通知栏才不会被撑爆 */
    private const val MAX_NAME_CHARS = 80

    /** 是不是磁力链接（大小写不敏感，允许前后空白；只有 `magnet:` 光杆不算） */
    fun isMagnet(url: String): Boolean {
        val text = url.trim()
        return text.length > SCHEME.length && text.regionMatches(0, SCHEME, 0, SCHEME.length, ignoreCase = true)
    }

    /**
     * 任务的显示名：优先 `dn=`（磁力自带的显示名），没有就用 info hash 前 8 位占位。
     * 只用于元数据到手前的界面/通知显示；下载完成后会用内核给出的真实种子名覆盖。
     */
    fun displayName(url: String): String {
        val dn = param(url, "dn").replace(BLANK_CHARS, " ").trim()
        if (dn.isNotEmpty()) return dn.take(MAX_NAME_CHARS)
        val prefix = infoHash(url).takeIf { it.length >= 8 }?.take(8).orEmpty()
        return if (prefix.isNotEmpty()) g("磁力任务 $prefix", "Magnet task $prefix") else g("磁力任务", "Magnet task")
    }

    /** info hash（统一大写，取不到返回空串）；仅用于显示与日志，不参与去重 */
    fun infoHash(url: String): String =
        BTIH.find(url)?.groupValues?.get(1)?.uppercase().orEmpty()

    /**
     * 迅雷专链 `thunder://<base64>`：解码后是 `AA<真实地址>ZZ`，返回里面的真实地址（magnet / http）。
     * 解不出来或不是标准格式时返回 null。
     */
    fun decodeThunder(raw: String): String? {
        val s = raw.trim()
        if (!s.startsWith("thunder://", ignoreCase = true)) return null
        val body = s.substringAfter("://").trim().trimEnd('/')
        if (body.isEmpty()) return null
        val decoded = runCatching {
            android.util.Base64.decode(body, android.util.Base64.DEFAULT).toString(Charsets.UTF_8)
        }.getOrNull() ?: return null
        val inner = decoded.trim()
            .removePrefix("AA").removePrefix("aa")
            .removeSuffix("ZZ").removeSuffix("zz")
            .trim()
        return inner.takeIf { it.startsWith("magnet:", ignoreCase = true) || it.startsWith("http://", true) || it.startsWith("https://", true) }
    }

    /** 取第一个 `key=value` 参数的值（`dn` 理论上唯一，出现多次也只认第一个） */
    private fun param(url: String, key: String): String {
        val query = url.substringAfter('?', "")
        if (query.isBlank()) return ""
        for (part in query.split('&')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            if (!part.substring(0, eq).equals(key, ignoreCase = true)) continue
            return decode(part.substring(eq + 1)).trim()
        }
        return ""
    }

    /** 磁力参数是 percent-encoding：把 `+` 按字面处理，文件名里真正的 `+` 才不会被当空格吃掉 */
    private fun decode(value: String): String = runCatching {
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")
    }.getOrDefault(value)
}
