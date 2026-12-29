package marin.cloudrip.core

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import marin.cloudrip.core.db.AppDatabase
import marin.cloudrip.core.db.HistoryDao
import marin.cloudrip.core.db.HistoryEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 一条解析记录 */
data class HistoryEntry(
    val url: String,
    val title: String,
    val platform: String,
    val time: Long,
    val bookmarked: Boolean = false,
)

/**
 * 解析历史 + 书签收藏（同一个列表，bookmarked=true 的置顶展示）。
 * 批43 起持久化迁移到 Room（`cloudrip.db` / 表 `history`）；启动时若库为空且存在旧版 `filesDir/history.json`，
 * 会自动导入旧数据并把旧文件改名为 `history.json.migrated`。最多保留 200 条。
 * 对外 API 与 StateFlow 保持不变，界面层无需改动；内存列表仍是即时可读的数据源，磁盘写入在 IO 线程异步完成。
 */
object HistoryStore {

    private const val MAX = 200
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var dao: HistoryDao? = null
    @Volatile private var legacyFile: File? = null
    private val _items = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val items: StateFlow<List<HistoryEntry>> = _items.asStateFlow()

    fun init(context: Context) {
        if (dao != null) return
        val app = context.applicationContext
        val d = AppDatabase.get(app).historyDao()
        dao = d
        val legacy = File(app.filesDir, "history.json")
        legacyFile = legacy
        scope.launch {
            runCatching {
                val rows = d.all()
                if (rows.isNotEmpty()) {
                    _items.value = rows.map { it.toEntry() }
                } else {
                    val old = readLegacy(legacy)
                    if (old.isNotEmpty()) {
                        d.replaceAll(old.map { it.toEntity() })
                        legacy.renameTo(File(app.filesDir, "history.json.migrated"))
                        _items.value = old.sortedByDescending { it.time }
                    }
                }
            }
        }
    }

    /** 记录一次解析；已存在的同一链接会被提到最前并保留书签标记，标题更新为最新 */
    fun record(url: String, title: String, platform: String) {
        val key = url.trim()
        if (key.isEmpty()) return
        val old = _items.value.firstOrNull { it.url == key }
        val entry = HistoryEntry(
            url = key,
            title = title.ifBlank { old?.title ?: key },
            platform = platform,
            time = System.currentTimeMillis(),
            bookmarked = old?.bookmarked ?: false,
        )
        val out = (listOf(entry) + _items.value.filterNot { it.url == key }).take(MAX)
        _items.value = out
        save()
    }

    fun toggleBookmark(url: String) {
        _items.value = _items.value.map { if (it.url == url) it.copy(bookmarked = !it.bookmarked) else it }
        save()
    }

    fun remove(url: String) {
        _items.value = _items.value.filterNot { it.url == url }
        save()
    }

    fun clear(keepBookmarks: Boolean) {
        _items.value = if (keepBookmarks) _items.value.filter { it.bookmarked } else emptyList()
        save()
    }

    private fun save() {
        val d = dao ?: return
        val snapshot = _items.value
        scope.launch {
            runCatching { d.replaceAll(snapshot.map { it.toEntity() }) }
        }
    }

    private fun readLegacy(f: File): List<HistoryEntry> {
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            val list = ArrayList<HistoryEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val url = o.optString("url", "")
                if (url.isEmpty()) continue
                list.add(
                    HistoryEntry(
                        url = url,
                        title = o.optString("title", url),
                        platform = o.optString("platform", ""),
                        time = o.optLong("time", 0),
                        bookmarked = o.optBoolean("bookmarked", false),
                    )
                )
            }
            list
        }.getOrDefault(emptyList())
    }

    private fun HistoryEntry.toEntity() = HistoryEntity(url, title, platform, time, bookmarked)
    private fun HistoryEntity.toEntry() = HistoryEntry(url, title, platform, time, bookmarked)
}
