package marin.cloudrip.download

import android.content.Context
import android.os.Environment
import marin.cloudrip.core.DownloadTask
import marin.cloudrip.core.ParseResult
import marin.cloudrip.core.Parser
import marin.cloudrip.core.Segment
import marin.cloudrip.core.TaskStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Collections
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 下载引擎：Range 分片并发 + 断点续传 + 简单失败重试。
 *
 * 文件保存在应用专属外部目录（Android/data/marin.cloudrip/files/Download/CloudRip），
 * 不需要任何存储权限；卸载应用时会被系统一并清除。
 */
object DownloadEngine {

    private const val PREFS = "cloudrip_settings"

    /** 单个分片最小 1MB，文件更小就自动减少分片数 */
    private const val MIN_CHUNK = 1L * 1024 * 1024

    private const val MAX_RETRY = 5

    private var appCtx: Context? = null
    private lateinit var dir: File
    private lateinit var tasksFile: File

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    /** 同时进行的任务数（排队中的按加入顺序补位） */
    var maxConcurrent: Int = 2
        set(value) {
            field = value.coerceIn(1, 5)
            persistPrefs()
            schedule()
        }

    /** 单个任务的分片并发数 */
    var threadsPerTask: Int = 8
        set(value) {
            field = value.coerceIn(1, 16)
            persistPrefs()
        }

    private val active = HashMap<String, Runtime>()

    private class Runtime(
        val id: String,
        val segDone: LongArray,
        val downloaded: AtomicLong,
    ) {
        @Volatile var paused = false
        @Volatile var cancelled = false
        val calls: MutableSet<Call> = Collections.synchronizedSet(HashSet())
        var job: Job? = null
    }

    fun init(context: Context) {
        if (appCtx != null) return
        val app = context.applicationContext
        appCtx = app
        val base = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(app.filesDir, "downloads")
        dir = File(base, "CloudRip").apply { mkdirs() }
        tasksFile = File(app.filesDir, "tasks.json")
        val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        maxConcurrent = sp.getInt("max_concurrent", 2)
        threadsPerTask = sp.getInt("threads", 8)
        load()
    }

    private fun persistPrefs() {
        val c = appCtx ?: return
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("max_concurrent", maxConcurrent)
            .putInt("threads", threadsPerTask)
            .apply()
    }

    fun saveDirPath(): String = if (::dir.isInitialized) dir.absolutePath else ""

    // ------------------------------------------------------------------ 对外操作

    /** 把解析好的文件加入下载队列 */
    fun enqueue(r: ParseResult.Ready): DownloadTask {
        val total = r.size
        val segmented = total > 0 && r.supportsRange
        val segments = if (segmented) planSegments(total, threadsPerTask) else emptyList()
        val task = DownloadTask(
            id = UUID.randomUUID().toString(),
            url = r.url,
            fileName = uniqueName(r.fileName, excludeId = null),
            totalBytes = total,
            supportsRange = r.supportsRange,
            headers = r.headers,
            status = TaskStatus.QUEUED,
            segments = segments,
        )
        _tasks.update { listOf(task) + it }
        persist()
        schedule()
        ensureService()
        return task
    }

    /** 暂停全部进行中 / 排队中的任务（通知栏「暂停全部」用） */
    fun pauseAll() {
        for (t in _tasks.value) {
            if (t.status == TaskStatus.RUNNING || t.status == TaskStatus.QUEUED) pause(t.id)
        }
    }

    /**
     * 有活动任务时拉起下载前台服务（持续刷新进度通知 + 完成/失败提醒）。
     * 服务在全部任务结束/暂停后会自己退出。
     */
    private fun ensureService() {
        val ctx = appCtx ?: return
        DownloadNotifier.ensureChannel(ctx)
        val active = _tasks.value.any {
            it.status == TaskStatus.RUNNING || it.status == TaskStatus.QUEUED
        }
        if (!active) return
        runCatching {
            androidx.core.content.ContextCompat.startForegroundService(
                ctx,
                android.content.Intent(ctx, DownloadService::class.java),
            )
        }
    }

    fun pause(id: String) {
        val rt = synchronized(lock) { active[id] }
        if (rt != null) {
            rt.paused = true
            rt.calls.toList().forEach { runCatching { it.cancel() } }
            update(id) { t ->
                t.copy(
                    status = TaskStatus.PAUSED,
                    speed = 0L,
                    downloaded = rt.downloaded.get(),
                    segments = syncSegments(t, rt),
                )
            }
            persist()
        } else {
            update(id) { if (it.status == TaskStatus.QUEUED) it.copy(status = TaskStatus.PAUSED) else it }
            persist()
        }
    }

    fun resume(id: String) {
        val t = get(id) ?: return
        if (t.status != TaskStatus.PAUSED && t.status != TaskStatus.FAILED) return
        update(id) { it.copy(status = TaskStatus.QUEUED, error = null) }
        persist()
        schedule()
        ensureService()
    }

    /** 取消并删除任务：正在下载的会中止并删除分片文件；已完成的只删记录，保留已下载文件 */
    fun remove(id: String) {
        val rt = synchronized(lock) { active[id] }
        val task = get(id)
        if (rt != null) {
            rt.cancelled = true
            rt.calls.toList().forEach { runCatching { it.cancel() } }
            // 收尾在 runTask 的 finally 里做
            return
        }
        _tasks.update { list -> list.filterNot { it.id == id } }
        runCatching { partFile(id).delete() }
        if (task != null && task.status != TaskStatus.DONE) {
            // 未完成的任务没有成品文件，无需处理
        }
        persist()
    }

    // ------------------------------------------------------------------ 调度

    private fun schedule() {
        synchronized(lock) {
            var slots = maxConcurrent - active.size
            if (slots <= 0) return
            val queued = _tasks.value.filter { it.status == TaskStatus.QUEUED }.sortedBy { it.createdAt }
            for (t in queued) {
                if (slots <= 0) break
                if (active.containsKey(t.id)) continue
                startLocked(t)
                slots--
            }
        }
    }

    private fun startLocked(task: DownloadTask) {
        val segDone = LongArray(maxOf(1, task.segments.size))
        task.segments.forEachIndexed { i, s -> segDone[i] = s.done }
        val rt = Runtime(task.id, segDone, AtomicLong(task.downloaded))
        active[task.id] = rt
        rt.job = scope.launch { runTask(task.id, rt) }
    }

    // ------------------------------------------------------------------ 任务主流程

    private suspend fun runTask(id: String, rt: Runtime) = coroutineScope {
        var ticker: Job? = null
        try {
            update(id) { it.copy(status = TaskStatus.RUNNING, error = null, speed = 0L) }
            val task = get(id) ?: return@coroutineScope
            dir.mkdirs()
            ticker = launch { tickerLoop(id, rt) }

            val segmented = task.totalBytes > 0 && task.supportsRange && task.segments.isNotEmpty()
            if (segmented) {
                val sem = Semaphore(threadsPerTask)
                coroutineScope {
                    for (i in task.segments.indices) {
                        launch { sem.withPermit { segmentWorker(id, rt, i) } }
                    }
                }
            } else {
                singleStream(id, rt)
            }

            val after = get(id) ?: return@coroutineScope
            when {
                rt.cancelled -> Unit
                rt.paused -> update(id) { it.copy(status = TaskStatus.PAUSED, speed = 0L) }
                else -> {
                    val done = if (after.totalBytes > 0) rt.downloaded.get() >= after.totalBytes
                    else partFile(id).length() > 0
                    if (done) completeTask(after, rt) else throw IOException("下载未完成")
                }
            }
        } catch (e: CancellationException) {
            if (get(id) != null && !rt.cancelled) {
                update(id) { it.copy(status = TaskStatus.PAUSED, speed = 0L) }
            }
            throw e
        } catch (e: Exception) {
            if (rt.paused) {
                update(id) { it.copy(status = TaskStatus.PAUSED, speed = 0L) }
            } else if (!rt.cancelled) {
                update(id) {
                    it.copy(status = TaskStatus.FAILED, error = e.message ?: e.javaClass.simpleName, speed = 0L)
                }
            }
        } finally {
            ticker?.cancel()
            synchronized(lock) { if (active[id] === rt) active.remove(id) }
            if (rt.cancelled) {
                _tasks.update { list -> list.filterNot { it.id == id } }
                runCatching { partFile(id).delete() }
            }
            persist()
            schedule()
        }
    }

    private suspend fun segmentWorker(id: String, rt: Runtime, idx: Int) {
        val file = partFile(id)
        var fails = 0
        while (true) {
            if (rt.paused || rt.cancelled) return
            val task = get(id) ?: return
            if (idx !in task.segments.indices) return
            val seg = task.segments[idx]
            val len = seg.length
            val done = rt.segDone[idx]
            if (done >= len) return
            val from = seg.start + done

            val req = Request.Builder().url(task.url)
                .header("User-Agent", Parser.UA)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=$from-${seg.endInclusive}")
            for ((k, v) in task.headers) req.header(k, v)
            val call = http.newCall(req.build())
            rt.calls.add(call)
            try {
                call.execute().use { resp ->
                    if (resp.code != 206 && resp.code != 200) throw IOException("HTTP ${resp.code}")
                    val input = resp.body?.byteStream() ?: throw IOException("响应为空")
                    RandomAccessFile(file, "rw").use { raf ->
                        raf.seek(from)
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (rt.paused || rt.cancelled) return
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            raf.write(buf, 0, n)
                            rt.segDone[idx] += n
                            rt.downloaded.addAndGet(n.toLong())
                        }
                    }
                }
            } catch (e: Exception) {
                if (rt.paused || rt.cancelled) return
                fails++
                if (fails >= MAX_RETRY) {
                    throw IOException("分片 ${idx + 1} 下载失败：${e.message ?: e.javaClass.simpleName}")
                }
                delay(1500L * fails)
                continue
            } finally {
                rt.calls.remove(call)
            }
            if (rt.segDone[idx] >= len) return
            fails++
            if (fails >= MAX_RETRY) throw IOException("分片 ${idx + 1} 多次未读完")
            delay(1000L)
        }
    }

    private suspend fun singleStream(id: String, rt: Runtime) {
        var fails = 0
        while (true) {
            if (rt.paused || rt.cancelled) return
            val task = get(id) ?: return
            val resumeFrom = if (task.supportsRange) rt.downloaded.get() else 0L
            if (!task.supportsRange && rt.downloaded.get() > 0) rt.downloaded.set(0)

            val req = Request.Builder().url(task.url)
                .header("User-Agent", Parser.UA)
                .header("Accept-Encoding", "identity")
            if (task.supportsRange && resumeFrom > 0) req.header("Range", "bytes=$resumeFrom-")
            for ((k, v) in task.headers) req.header(k, v)
            val call = http.newCall(req.build())
            rt.calls.add(call)
            try {
                call.execute().use { resp ->
                    if (resp.code != 200 && resp.code != 206) throw IOException("HTTP ${resp.code}")
                    val input = resp.body?.byteStream() ?: throw IOException("响应为空")
                    RandomAccessFile(partFile(id), "rw").use { raf ->
                        raf.setLength(resumeFrom)
                        raf.seek(resumeFrom)
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (rt.paused || rt.cancelled) return
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            raf.write(buf, 0, n)
                            rt.downloaded.addAndGet(n.toLong())
                        }
                    }
                }
                return
            } catch (e: Exception) {
                if (rt.paused || rt.cancelled) return
                fails++
                if (fails >= MAX_RETRY) throw IOException("下载失败：${e.message ?: e.javaClass.simpleName}")
                delay(1500L * fails)
            } finally {
                rt.calls.remove(call)
            }
        }
    }

    private suspend fun tickerLoop(id: String, rt: Runtime) {
        var lastTime = System.nanoTime()
        var lastBytes = rt.downloaded.get()
        var ticks = 0
        while (currentCoroutineContext().isActive) {
            delay(500)
            if (rt.paused || rt.cancelled) break
            val now = System.nanoTime()
            val bytes = rt.downloaded.get()
            val dt = (now - lastTime) / 1_000_000_000.0
            val speed = if (dt > 0) ((bytes - lastBytes) / dt).toLong().coerceAtLeast(0) else 0L
            lastTime = now
            lastBytes = bytes
            update(id) { t ->
                t.copy(downloaded = bytes, speed = speed, segments = syncSegments(t, rt))
            }
            ticks++
            if (ticks % 4 == 0) persist()
        }
    }

    private fun syncSegments(t: DownloadTask, rt: Runtime): List<Segment> =
        if (t.segments.isNotEmpty() && t.segments.size == rt.segDone.size) {
            t.segments.mapIndexed { i, s -> s.copy(done = rt.segDone[i]) }
        } else t.segments

    private fun completeTask(task: DownloadTask, rt: Runtime) {
        val part = partFile(task.id)
        val target = uniqueName(task.fileName, excludeId = task.id)
        if (part.exists()) {
            val dest = File(dir, target)
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) {
                runCatching {
                    part.copyTo(dest, overwrite = true)
                    part.delete()
                }
            }
        }
        val total = if (task.totalBytes > 0) task.totalBytes else rt.downloaded.get()
        val saved = File(dir, target).absolutePath
        update(task.id) {
            it.copy(
                status = TaskStatus.DONE,
                downloaded = total,
                speed = 0L,
                error = null,
                savedPath = saved,
                fileName = target,
            )
        }
    }

    // ------------------------------------------------------------------ 状态读写

    private fun get(id: String): DownloadTask? = _tasks.value.firstOrNull { it.id == id }

    private fun update(id: String, f: (DownloadTask) -> DownloadTask) {
        _tasks.update { list ->
            var changed = false
            val out = list.map { if (it.id == id) { changed = true; f(it) } else it }
            if (changed) out else list
        }
    }

    private fun partFile(id: String): File = File(dir, "$id.part")

    private fun planSegments(total: Long, threads: Int): List<Segment> {
        val n = minOf(threads.toLong(), maxOf(1L, total / MIN_CHUNK), total).toInt().coerceAtLeast(1)
        val out = ArrayList<Segment>(n)
        for (i in 0 until n) {
            val start = total * i / n
            val end = total * (i + 1) / n - 1
            out.add(Segment(start, end))
        }
        return out
    }

    private fun uniqueName(name: String, excludeId: String?): String {
        val takenByTask = _tasks.value.any {
            it.id != excludeId && it.fileName == name && (it.status == TaskStatus.QUEUED || it.status == TaskStatus.RUNNING || it.status == TaskStatus.PAUSED)
        }
        if (!File(dir, name).exists() && !takenByTask) return name
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var i = 1
        while (i < 5000) {
            val cand = "$base ($i)$ext"
            val taken = _tasks.value.any {
                it.id != excludeId && it.fileName == cand && (it.status == TaskStatus.QUEUED || it.status == TaskStatus.RUNNING || it.status == TaskStatus.PAUSED)
            }
            if (!File(dir, cand).exists() && !taken) return cand
            i++
        }
        return "$base-${System.currentTimeMillis()}$ext"
    }

    // ------------------------------------------------------------------ 持久化

    private fun persist() {
        if (!::tasksFile.isInitialized) return
        runCatching {
            val arr = JSONArray()
            for (t in _tasks.value) {
                val o = JSONObject()
                o.put("id", t.id)
                o.put("url", t.url)
                o.put("fileName", t.fileName)
                o.put("totalBytes", t.totalBytes)
                o.put("supportsRange", t.supportsRange)
                o.put("status", t.status.name)
                o.put("downloaded", t.downloaded)
                o.put("createdAt", t.createdAt)
                if (t.savedPath != null) o.put("savedPath", t.savedPath) else o.put("savedPath", JSONObject.NULL)
                if (t.error != null) o.put("error", t.error) else o.put("error", JSONObject.NULL)
                val hd = JSONObject()
                for ((k, v) in t.headers) hd.put(k, v)
                o.put("headers", hd)
                val segs = JSONArray()
                for (s in t.segments) {
                    segs.put(JSONObject().put("start", s.start).put("end", s.endInclusive).put("done", s.done))
                }
                o.put("segments", segs)
                arr.put(o)
            }
            val text = arr.toString()
            val tmp = File(tasksFile.parentFile, "tasks.json.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(tasksFile)) {
                tasksFile.writeText(text)
                tmp.delete()
            }
        }
    }

    private fun load() {
        val f = tasksFile
        if (!f.exists()) return
        runCatching {
            val arr = JSONArray(f.readText())
            val list = ArrayList<DownloadTask>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val segs = ArrayList<Segment>()
                val sa = o.optJSONArray("segments")
                if (sa != null) {
                    for (j in 0 until sa.length()) {
                        val so = sa.getJSONObject(j)
                        segs.add(Segment(so.getLong("start"), so.getLong("end"), so.optLong("done", 0)))
                    }
                }
                val st = runCatching { TaskStatus.valueOf(o.getString("status")) }.getOrElse { TaskStatus.PAUSED }
                val hd = HashMap<String, String>()
                o.optJSONObject("headers")?.let { h -> for (k in h.keys()) hd[k] = h.getString(k) }
                val saved = o.optString("savedPath", "").takeIf { it.isNotEmpty() && it != "null" }
                val err = o.optString("error", "").takeIf { it.isNotEmpty() && it != "null" }
                list.add(
                    DownloadTask(
                        id = o.getString("id"),
                        url = o.getString("url"),
                        fileName = o.getString("fileName"),
                        totalBytes = o.optLong("totalBytes", -1),
                        supportsRange = o.optBoolean("supportsRange", false),
                        headers = hd,
                        status = if (st == TaskStatus.RUNNING || st == TaskStatus.QUEUED) TaskStatus.PAUSED else st,
                        downloaded = o.optLong("downloaded", 0),
                        segments = segs,
                        error = err,
                        savedPath = saved,
                        createdAt = o.optLong("createdAt", 0),
                    )
                )
            }
            _tasks.value = list
        }
    }
}