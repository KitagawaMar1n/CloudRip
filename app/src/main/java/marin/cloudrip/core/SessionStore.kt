package marin.cloudrip.core

import marin.cloudrip.ui.g

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.Collections
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 网盘账号凭证（Cookie / JWT / Token）的本地存储。
 *
 * v0.8.0 起落盘前用 Android Keystore 的 AES-256-GCM 加密（密文格式 `enc1:<b64(iv)>:<b64(ct)>`）；
 * 旧版本留下的明文值在首次读取时自动重新加密写回，对调用方完全透明。
 *
 * 多账号（批39）：每个平台可以有多个账号。
 * - 默认账号（id = "default"）仍存在 `cookie_<PLATFORM>`，兼容旧数据；
 * - 额外账号存在 `accounts_<PLATFORM>`（JSON 数组：id / label / cookie（加密））；
 * - 当前选中的账号 id 存在 `current_<PLATFORM>`；
 * - `cookie(platform)` 始终返回「当前账号」的凭证，所以所有既有调用方（解析/下载/云盘）无需改动。
 * - `beginAddAccount(platform)` 之后的第一次 `setCookie` 会新建一个账号并切到它（取消登录时由界面调 cancelPendingAdd）。
 */
object SessionStore {

    private const val PREFS = "cloudrip_sessions"
    private const val KEY_ALIAS = "cloudrip_session_key"
    private const val PREFIX = "enc1:"
    const val DEFAULT_ID = "default"
    private var ctx: Context? = null
    private val _revision = MutableStateFlow(0)
    private val pendingAdd: MutableSet<String> = Collections.synchronizedSet(HashSet())

    /** 某平台的一个账号槽 */
    data class AccountSlot(val id: String, val label: String, val cookie: String) {
        val isDefault: Boolean get() = id == DEFAULT_ID
    }

    /** 每次凭证增删改 +1，账号页据此刷新登录态 */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    private fun bump() {
        _revision.value = _revision.value + 1
    }

    fun init(context: Context) {
        if (ctx == null) ctx = context.applicationContext
    }

    private fun prefs() = ctx!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun secretKey(): SecretKey? = runCatching {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey ?: run {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            gen.generateKey()
        }
    }.getOrNull()

    internal fun encrypt(plain: String): String? {
        val key = secretKey() ?: return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            PREFIX + Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(ct, Base64.NO_WRAP)
        }.getOrNull()
    }

    internal fun decrypt(stored: String): String? {
        if (!stored.startsWith(PREFIX)) return stored // 旧版明文，调用方会触发迁移
        return runCatching {
            val body = stored.removePrefix(PREFIX)
            val iv = Base64.decode(body.substringBefore(':'), Base64.NO_WRAP)
            val ct = Base64.decode(body.substringAfter(':'), Base64.NO_WRAP)
            val key = secretKey() ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun decodeStored(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        if (!raw.startsWith(PREFIX)) return raw
        return decrypt(raw)
    }

    private fun encodeForStore(cookie: String): String =
        if (cookie.startsWith(PREFIX)) cookie else (encrypt(cookie) ?: cookie)

    // ---------- 默认（主）账号：兼容旧版 cookie_<PLATFORM> ----------

    private fun primaryCookie(platform: Platform): String? {
        val c = ctx ?: return null
        val p = prefs()
        val key = "cookie_${platform.name}"
        val raw = p.getString(key, null)?.takeIf { it.isNotBlank() } ?: return null
        if (!raw.startsWith(PREFIX)) {
            // 旧版明文 → 立即加密迁移
            encrypt(raw)?.let { enc -> p.edit().putString(key, enc).apply() }
            return raw
        }
        return decrypt(raw)
    }

    // ---------- 额外账号 ----------

    private fun readExtras(p: SharedPreferences, platform: Platform): MutableList<JSONObject> {
        val raw = p.getString("accounts_${platform.name}", null) ?: return ArrayList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return ArrayList()
        val out = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
        return out
    }

    private fun writeExtras(p: SharedPreferences, platform: Platform, list: List<JSONObject>) {
        p.edit().putString("accounts_${platform.name}", JSONArray(list).toString()).apply()
    }

    /** 该平台全部有凭证的账号（主账号在前） */
    @Synchronized
    fun accounts(platform: Platform): List<AccountSlot> {
        if (ctx == null) return emptyList()
        val p = prefs()
        val out = ArrayList<AccountSlot>()
        primaryCookie(platform)?.let { out.add(AccountSlot(DEFAULT_ID, g("主账号", "Primary"), it)) }
        for (o in readExtras(p, platform)) {
            val id = o.optString("id")
            if (id.isBlank() || id == DEFAULT_ID) continue
            val cookie = decodeStored(o.optString("cookie")) ?: continue
            out.add(AccountSlot(id, o.optString("label").ifBlank { g("账号", "Account") }, cookie))
        }
        return out
    }

    fun currentAccountId(platform: Platform): String {
        val c = ctx ?: return DEFAULT_ID
        return prefs().getString("current_${platform.name}", DEFAULT_ID) ?: DEFAULT_ID
    }

    /** 当前账号（当前 id 失效时回退到第一个可用账号） */
    fun currentAccount(platform: Platform): AccountSlot? {
        val all = accounts(platform)
        if (all.isEmpty()) return null
        val cur = currentAccountId(platform)
        return all.firstOrNull { it.id == cur } ?: all.first()
    }

    fun cookie(platform: Platform): String? = currentAccount(platform)?.cookie

    /** 登录成功写凭证：若在「添加账号」流程中则新建账号并切过去，否则覆盖当前账号 */
    @Synchronized
    fun setCookie(platform: Platform, cookie: String) {
        if (ctx == null) return
        val p = prefs()
        val enc = encodeForStore(cookie)
        if (pendingAdd.remove(platform.name)) {
            val extras = readExtras(p, platform)
            val id = UUID.randomUUID().toString().replace("-", "").take(8)
            extras.add(
                JSONObject()
                    .put("id", id)
                    .put("label", g("账号 ${extras.size + 2}", "Account ${extras.size + 2}"))
                    .put("cookie", enc)
            )
            writeExtras(p, platform, extras)
            p.edit().putString("current_${platform.name}", id).apply()
        } else {
            val cur = currentAccountId(platform)
            val extras = readExtras(p, platform)
            val idx = if (cur == DEFAULT_ID) -1 else extras.indexOfFirst { it.optString("id") == cur }
            if (idx >= 0) {
                extras[idx].put("cookie", enc)
                writeExtras(p, platform, extras)
            } else {
                p.edit()
                    .putString("cookie_${platform.name}", enc)
                    .putString("current_${platform.name}", DEFAULT_ID)
                    .apply()
            }
        }
        bump()
    }

    /** 按旧凭证定位账号槽并原地替换（用于 token 自动续期），不改变当前选中账号 */
    @Synchronized
    fun replaceMatchingCookie(platform: Platform, oldCookie: String, newCookie: String) {
        if (ctx == null) return
        val p = prefs()
        val enc = encodeForStore(newCookie)
        if (primaryCookie(platform) == oldCookie) {
            p.edit().putString("cookie_${platform.name}", enc).apply()
            bump()
            return
        }
        val extras = readExtras(p, platform)
        val idx = extras.indexOfFirst { decodeStored(it.optString("cookie")) == oldCookie }
        if (idx >= 0) {
            extras[idx].put("cookie", enc)
            writeExtras(p, platform, extras)
            bump()
        }
    }

    @Synchronized
    fun switchAccount(platform: Platform, id: String) {
        if (ctx == null) return
        if (accounts(platform).none { it.id == id }) return
        prefs().edit().putString("current_${platform.name}", id).apply()
        bump()
    }

    @Synchronized
    fun renameAccount(platform: Platform, id: String, label: String) {
        if (ctx == null || id == DEFAULT_ID) return
        val p = prefs()
        val extras = readExtras(p, platform)
        val idx = extras.indexOfFirst { it.optString("id") == id }
        if (idx < 0) return
        val name = label.trim().take(24)
        if (name.isNotBlank()) extras[idx].put("label", name)
        writeExtras(p, platform, extras)
        bump()
    }

    /** 删除单个账号：当前账号被删时自动切到剩余第一个 */
    @Synchronized
    fun removeAccount(platform: Platform, id: String) {
        if (ctx == null) return
        val p = prefs()
        if (id == DEFAULT_ID) {
            p.edit().remove("cookie_${platform.name}").apply()
        } else {
            val extras = readExtras(p, platform)
            writeExtras(p, platform, extras.filter { it.optString("id") != id })
        }
        if (currentAccountId(platform) == id) {
            p.edit().putString("current_${platform.name}", DEFAULT_ID).apply()
        }
        val all = accounts(platform)
        if (all.isNotEmpty() && all.none { it.id == currentAccountId(platform) }) {
            p.edit().putString("current_${platform.name}", all.first().id).apply()
        }
        bump()
    }

    /** 供账号页「退出」：清空该平台全部账号 */
    @Synchronized
    fun clear(platform: Platform) {
        if (ctx == null) return
        prefs().edit()
            .remove("cookie_${platform.name}")
            .remove("accounts_${platform.name}")
            .remove("current_${platform.name}")
            .apply()
        pendingAdd.remove(platform.name)
        bump()
    }

    fun isLoggedIn(platform: Platform): Boolean = cookie(platform) != null

    /** 标记「下一次登录写入为新账号」（云盘页「添加新账号」） */
    fun beginAddAccount(platform: Platform) {
        pendingAdd.add(platform.name)
    }

    /** 取消「添加新账号」标记（登录页关闭时调用，已成功写入时无副作用） */
    fun cancelPendingAdd(platform: Platform) {
        pendingAdd.remove(platform.name)
    }

    /** 备份恢复：写入一个指定 id 的额外账号 */
    @Synchronized
    fun importExtraAccount(platform: Platform, id: String, cookie: String) {
        if (ctx == null || id.isBlank() || id == DEFAULT_ID) return
        val p = prefs()
        val extras = readExtras(p, platform)
        val idx = extras.indexOfFirst { it.optString("id") == id }
        val label = if (idx >= 0) extras[idx].optString("label") else g("账号 ${extras.size + 2}", "Account ${extras.size + 2}")
        val obj = JSONObject().put("id", id).put("label", label).put("cookie", encodeForStore(cookie))
        if (idx >= 0) extras[idx] = obj else extras.add(obj)
        writeExtras(p, platform, extras)
        if (currentAccount(platform) == null) {
            p.edit().putString("current_${platform.name}", id).apply()
        }
        bump()
    }

    /** 导出全部平台当前账号 + 额外账号（明文，仅供 AuthBackup 加密后写入备份文件，不落盘） */
    @Synchronized
    fun exportAll(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (p in Platform.entries) {
            val cur = currentAccount(p) ?: continue
            out[p.name] = cur.cookie
            for (a in accounts(p)) {
                if (a.id == cur.id) continue
                out["${p.name}#${a.id}"] = a.cookie
            }
        }
        return out
    }

    /** 清空全部凭证（导入备份前用） */
    @Synchronized
    fun clearAll() {
        val c = ctx ?: return
        val ed = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        for (p in Platform.entries) {
            ed.remove("cookie_${p.name}")
            ed.remove("accounts_${p.name}")
            ed.remove("current_${p.name}")
        }
        ed.apply()
        pendingAdd.clear()
        bump()
    }
}