package marin.cloudrip.download

import marin.cloudrip.ui.g

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Environment
import android.util.Log
import marin.cloudrip.core.BaiduConstants
import marin.cloudrip.core.BaiduP2pSpec
import marin.cloudrip.core.DownloadTask
import marin.cloudrip.core.ParseResult
import marin.cloudrip.core.GuangYaApi
import marin.cloudrip.core.GuangYaSession
import marin.cloudrip.core.PublicStore
import marin.cloudrip.core.Parser
import marin.cloudrip.core.Segment
import marin.cloudrip.core.TaskStatus
import marin.cloudrip.core.db.AppDatabase
import marin.cloudrip.core.db.DownloadTaskEntity
import marin.cloudrip.core.db.DownloadTaskDao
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
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.net.URL
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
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
    @Volatile private var taskDao: DownloadTaskDao? = null
    private val dbScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    /** 通用下载引擎：内置 Range 分片下载器 / Gopeed 内核（普通 HTTP 直链与磁力/BT） */
    enum class Engine(val value: String) { BUILTIN("builtin"), GOPEED("gopeed") }

    @Volatile
    var engine: Engine = Engine.BUILTIN
        private set

    /** 切换通用下载引擎；Gopeed 需要先导入内核，未安装时返回 false 且不改设置 */
    fun setEngine(context: Context, value: Engine): Boolean {
        if (value == Engine.GOPEED && !GopeedEngine.isInstalled(context)) return false
        engine = value
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("download_engine", value.value).commit()
        return true
    }

    /** 保存单任务分片并发数（同步落盘，避免进程被杀来不及 apply） */
    fun setThreadsSetting(n: Int) {
        threadsPerTask = n.coerceIn(1, 16)
        persistPrefs()
    }

    /** 保存同时下载任务数 */
    fun setConcurrentSetting(n: Int) {
        maxConcurrent = n.coerceIn(1, 5)
        persistPrefs()
    }

    /** 同时进行的任务数（排队中的按加入顺序补位） */
    var maxConcurrent: Int = 2
        set(value) {
            field = value.coerceIn(1, 5)
            persistPrefs()
            schedule()
            // 磁力/BT 内核在跑时同步把并发上限下发过去（失败只记日志，下次启动会带上新值）
            if (GopeedEngine.state.value == GopeedEngine.State.RUNNING) {
                scope.launch {
                    runCatching { GopeedEngine.applyMaxRunning() }
                        .onFailure { Log.w("DownloadEngine", "下发引擎并发上限失败：${it.message}") }
                }
            }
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
        /** true = 磁力任务已在内核侧完成并结算过（runTask 收尾时不再按普通任务判定） */
        @Volatile var completed = false
        val calls: MutableSet<Call> = Collections.synchronizedSet(HashSet())
        var job: Job? = null
    }

    /** 仅 Wi-Fi（非计费网络）下载：开启后蜂窝网络下不会启动新任务，网络恢复自动继续 */
    @Volatile
    var wifiOnly: Boolean = false
        private set

    /** 百度网盘 P2P 加速（默认开启；失败自动回退 CDN） */
    @Volatile
    var baiduP2p: Boolean = true
        private set

    fun setBaiduP2p(context: Context, on: Boolean) {
        baiduP2p = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("baidu_p2p", on).apply()
    }

    fun setWifiOnly(context: Context, on: Boolean) {
        wifiOnly = on
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("wifi_only", on).apply()
        if (on) schedule()
    }

    private fun onUnmetered(): Boolean = runCatching {
        val cm = appCtx?.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }.getOrDefault(true)

    fun init(context: Context) {
        if (appCtx != null) return
        val app = context.applicationContext
        appCtx = app
        val base = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(app.filesDir, "downloads")
        dir = File(base, "CloudRip").apply { mkdirs() }
        tasksFile = File(app.filesDir, "tasks.json")
        val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        loadingPrefs = true
        maxConcurrent = sp.getInt("max_concurrent", 2)
        threadsPerTask = sp.getInt("threads", 8)
        engine = when (sp.getString("download_engine", Engine.BUILTIN.value)) {
            Engine.GOPEED.value -> Engine.GOPEED
            else -> Engine.BUILTIN
        }
        loadingPrefs = false
        wifiOnly = sp.getBoolean("wifi_only", false)
        baiduP2p = sp.getBoolean("baidu_p2p", true)
        GopeedEngine.syncInstalledState(app)
        if (engine == Engine.GOPEED && !GopeedEngine.isInstalled(app)) engine = Engine.BUILTIN
        taskDao = AppDatabase.get(app).downloadTaskDao()
        load()
        // 网络恢复（如从蜂窝切回 Wi-Fi）时自动调度排队的任务
        runCatching {
            val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            cm?.registerNetworkCallback(
                android.net.NetworkRequest.Builder()
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) { schedule() }
                    override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) {
                        if (caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) schedule()
                    }
                },
            )
        }
    }

    /** init 加载偏好期间不写回，避免默认值覆盖已保存的设置 */
    @Volatile
    private var loadingPrefs = false

    private fun persistPrefs() {
        if (loadingPrefs) return
        val c = appCtx ?: return
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("max_concurrent", maxConcurrent)
            .putInt("threads", threadsPerTask)
            .putString("download_engine", engine.value)
            .commit()
    }

    fun saveDirPath(): String = if (::dir.isInitialized) dir.absolutePath else ""

    // ------------------------------------------------------------------ 对外操作

    /** 把解析好的文件加入下载队列；groupId/groupName 非空时加入同一折叠分组（一次批量下载多个文件） */
    fun enqueue(r: ParseResult.Ready, groupId: String = "", groupName: String = ""): DownloadTask {
        val magnet = r.magnet || r.url.startsWith("magnet:", ignoreCase = true)
        val baiduP2p = BaiduP2pSpec.isP2p(r.url)
        val dash = !r.audioUrl.isNullOrBlank()
        val total = if (dash || magnet) -1L else r.size
        val segmented = !r.hls && !dash && !magnet && !baiduP2p && total > 0 && r.supportsRange
        val segments = if (segmented) planSegments(total, threadsPerTask) else emptyList()
        val task = DownloadTask(
            id = UUID.randomUUID().toString(),
            url = r.url,
            // 磁力任务的显示名是占位名（dn 或 hash），完成后会用内核给出的真实种子名覆盖，不与其它任务抢名
            fileName = if (magnet) r.fileName else uniqueName(r.fileName, excludeId = null),
            totalBytes = total,
            supportsRange = if (magnet || baiduP2p) false else r.supportsRange,
            headers = r.headers,
            status = TaskStatus.QUEUED,
            segments = segments,
            groupId = groupId,
            groupName = groupName,
            hls = r.hls,
            mergeAudioUrl = r.audioUrl.orEmpty(),
            magnet = magnet,
            cleanupFid = r.cleanupFid,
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
        // Gopeed 引擎任务（磁力/BT 或普通 HTTP 走 Gopeed）：同时通知内核删任务（未完成下载随之停止）
        if (task != null && task.engineId.isNotBlank()) {
            val engineId = task.engineId
            scope.launch {
                withContext(Dispatchers.IO) { runCatching { GopeedEngine.deleteTask(engineId) } }
                    .onFailure { Log.w("DownloadEngine", "内核删除任务失败：$engineId ${it.message}") }
            }
        }
        persist()
    }

    // ------------------------------------------------------------------ 调度

    private fun schedule() {
        if (wifiOnly && !onUnmetered()) return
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
            val ctx0 = appCtx
            val gopeedEligible = !task.hls && task.mergeAudioUrl.isBlank() && !BaiduP2pSpec.isP2p(task.url)
            val useGopeed = task.magnet || task.engineId.isNotBlank() ||
                (engine == Engine.GOPEED && gopeedEligible && ctx0 != null && GopeedEngine.isInstalled(ctx0))
            if (useGopeed) {
                runGopeed(id, rt, task)
            } else if (task.mergeAudioUrl.isNotBlank()) {
                runDashMerge(id, rt)
            } else if (task.hls) {
                runHls(id, rt)
            } else if (BaiduP2pSpec.isP2p(task.url)) {
                runBaiduP2p(id, rt, task)
            } else if (segmented) {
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
                rt.completed -> Unit
                rt.paused -> update(id) { it.copy(status = TaskStatus.PAUSED, speed = 0L) }
                else -> {
                    val done = if (after.totalBytes > 0) rt.downloaded.get() >= after.totalBytes
                    else partFile(id).length() > 0
                    if (done) completeTask(after, rt) else throw IOException(g("下载未完成", "Download incomplete"))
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

    /**
     * 百度网盘 P2P 下载：按 1 MiB 对齐切块 → BaiduP2pDownloader 走 Seed/POP/TPDATA（节点不足或失败自动用
     * locatedownload 明文 CDN 补齐同区间）→ 全部块校验大小后顺序合并到 partFile，交给 completeTask 导出。
     * 准备好会话都失败时整任务回退到快照里的 CDN 候选（singleStream 下载）。
     */
    private suspend fun runBaiduP2p(id: String, rt: Runtime, task: DownloadTask) {
        val spec = BaiduP2pSpec.decode(task.url) ?: throw IOException(g("百度 P2P 描述无效", "Invalid Baidu P2P descriptor"))
        val total = spec.fileSize
        if (total <= 0L) throw IOException(g("百度 P2P 文件大小非法：$total", "Invalid Baidu P2P file size: $total"))
        val range = BaiduConstants.P2P_RANGE_SIZE.toLong()
        val totalRanges = ((total + range - 1) / range).toInt().coerceAtLeast(1)
        val workers = threadsPerTask.coerceIn(1, totalRanges).coerceAtLeast(1)
        val rawChunk = (total + workers - 1) / workers
        val chunkSize = ((rawChunk + range - 1) / range) * range
        val chunkCount = ((total + chunkSize - 1) / chunkSize).toInt().coerceAtLeast(1)
        val chunkDir = File(dir, "p2p_$id").apply { mkdirs() }
        val plan = "p2p chunks=$chunkCount total=$total chunk=$chunkSize fgid=${spec.fgid.take(16)}"
        val planFile = File(chunkDir, "plan.txt")
        if (planFile.exists() && runCatching { planFile.readText() }.getOrDefault("") != plan) {
            chunkDir.deleteRecursively()
            chunkDir.mkdirs()
        }
        planFile.writeText(plan)
        val parts = (0 until chunkCount).map { i ->
            val start = i.toLong() * chunkSize
            val end = minOf(start + chunkSize, total) - 1
            val expected = end - start + 1
            File(chunkDir, "part_$i").also { part ->
                val len = part.length()
                if (len > expected) {
                    RandomAccessFile(part, "rw").use { it.setLength(expected) }
                } else if (len < expected && len % range != 0L) {
                    RandomAccessFile(part, "rw").use { it.setLength(len - len % range) }
                }
            }
        }
        var initial = 0L
        parts.forEachIndexed { i, part ->
            val start = i.toLong() * chunkSize
            val end = minOf(start + chunkSize, total) - 1
            initial += part.length().coerceIn(0L, end - start + 1)
        }
        initial = minOf(initial, total)
        rt.downloaded.set(initial)
        update(id) { it.copy(downloaded = initial) }
        Log.d("DownloadEngine", "百度 P2P 开始：task=$id chunks=$chunkCount chunkSize=$chunkSize total=$total 已有=$initial")

        val downloader = BaiduP2pDownloader()
        val cookie = task.headers.entries
            .firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value.orEmpty()
        val onBytes: suspend (Long) -> Unit = { delta ->
            if (rt.paused || rt.cancelled) throw CancellationException("paused")
            rt.downloaded.addAndGet(delta)
        }
        try {
            val session = downloader.prepare(spec, cookie)
            coroutineScope {
                parts.mapIndexed { index, part ->
                    launch {
                        val start = index.toLong() * chunkSize
                        val end = minOf(start + chunkSize, total) - 1
                        downloader.downloadRange(
                            spec = spec,
                            session = session,
                            start = start,
                            endInclusive = end,
                            partFile = part,
                            onBytes = onBytes,
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (rt.paused || rt.cancelled) throw CancellationException("paused")
            val cdn = spec.cdnUrls.firstOrNull()
            Log.w("DownloadEngine", "百度 P2P 失败，回退 CDN：${e.message}")
            if (cdn.isNullOrBlank()) throw e
            chunkDir.deleteRecursively()
            rt.downloaded.set(0)
            update(id) { it.copy(url = cdn, supportsRange = false, error = null) }
            persist()
            singleStream(id, rt)
            return
        }
        if (rt.paused || rt.cancelled) throw CancellationException("paused")
        parts.forEachIndexed { index, part ->
            val start = index.toLong() * chunkSize
            val end = minOf(start + chunkSize, total) - 1
            val expected = end - start + 1
            if (part.length() != expected) {
                throw IOException(g("百度 P2P 分片 ${index + 1}/$chunkCount 大小不符（期望 $expected，实际 ${part.length()}）", "Baidu P2P chunk ${index + 1}/$chunkCount size mismatch (expected $expected, got ${part.length()})"))
            }
        }
        val out = partFile(id)
        runCatching { out.delete() }
        parts.forEach { part ->
            part.inputStream().use { inp -> java.io.FileOutputStream(out, true).use { inp.copyTo(it) } }
            runCatching { part.delete() }
        }
        runCatching { chunkDir.deleteRecursively() }
        rt.downloaded.set(total)
        update(id) { it.copy(downloaded = total) }
        Log.d("DownloadEngine", "百度 P2P 合并完成：task=$id size=$total")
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
                    val input = resp.body?.byteStream() ?: throw IOException(g("响应为空", "Empty response"))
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
                    throw IOException(g("分片 ${idx + 1} 下载失败：${e.message ?: e.javaClass.simpleName}", "Chunk ${idx + 1} download failed: ${e.message ?: e.javaClass.simpleName}"))
                }
                delay(1500L * fails)
                continue
            } finally {
                rt.calls.remove(call)
            }
            if (rt.segDone[idx] >= len) return
            fails++
            if (fails >= MAX_RETRY) throw IOException(g("分片 ${idx + 1} 多次未读完", "Chunk ${idx + 1} could not be fully read after retries"))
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
                    val input = resp.body?.byteStream() ?: throw IOException(g("响应为空", "Empty response"))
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
                if (fails >= MAX_RETRY) throw IOException(g("下载失败：${e.message ?: e.javaClass.simpleName}", "Download failed: ${e.message ?: e.javaClass.simpleName}"))
                delay(1500L * fails)
            } finally {
                rt.calls.remove(call)
            }
        }
    }

    // ------------------------------------------------------------------ DASH 音视频分轨合轨

    /**
     * 视频轨 + 音频轨分两次顺序下载（各自支持 Range 断点续传），
     * 完成后用 MediaExtractor + MediaMuxer 逐样本重封装成 mp4（不重编码）。
     */
    private suspend fun runDashMerge(id: String, rt: Runtime) {
        val task = get(id) ?: return
        val videoFile = File(dir, "$id.video.part")
        val audioFile = File(dir, "$id.audio.part")
        runCatching { dir.mkdirs() }

        // 视频轨（续传从已有长度继续）
        val vLen = downloadSequential(task.url, task.headers, videoFile, rt)
        rt.downloaded.set(vLen)
        update(id) { it.copy(downloaded = vLen) }

        // 音频轨
        val a0 = if (audioFile.exists()) audioFile.length() else 0L
        rt.downloaded.set(vLen + a0)
        val aLen = downloadSequential(task.mergeAudioUrl, task.headers, audioFile, rt)
        if (rt.paused || rt.cancelled) return

        val total = vLen + aLen
        update(id) { it.copy(totalBytes = total, downloaded = total) }

        val out = partFile(id)
        runCatching { out.delete() }
        try {
            muxToMp4(videoFile, audioFile, out)
        } catch (e: Exception) {
            runCatching { out.delete() }
            throw IOException(g("合轨失败：${e.message ?: e.javaClass.simpleName}", "Muxing failed: ${e.message ?: e.javaClass.simpleName}"))
        }
        runCatching { videoFile.delete() }
        runCatching { audioFile.delete() }
    }

    /** 单流顺序下载（支持 Range 续传），返回最终文件长度；进度累加到 rt.downloaded */
    private suspend fun downloadSequential(
        url: String,
        headers: Map<String, String>,
        file: File,
        rt: Runtime,
    ): Long {
        var fails = 0
        while (true) {
            if (rt.paused || rt.cancelled) throw CancellationException("paused")
            val have = if (file.exists()) file.length() else 0L
            val req = Request.Builder().url(url)
                .header("User-Agent", Parser.UA)
                .header("Accept-Encoding", "identity")
            if (have > 0) req.header("Range", "bytes=$have-")
            for ((k, v) in headers) req.header(k, v)
            val call = http.newCall(req.build())
            rt.calls.add(call)
            try {
                call.execute().use { resp ->
                    if (resp.code == 416 && have > 0) return file.length()
                    if (resp.code != 200 && resp.code != 206) throw IOException("HTTP ${resp.code}")
                    val input = resp.body?.byteStream() ?: throw IOException(g("响应为空", "Empty response"))
                    RandomAccessFile(file, "rw").use { raf ->
                        val start = if (resp.code == 206) have else 0L
                        if (resp.code != 206 && have > 0) {
                            // 服务器忽略了 Range：整段重下，扣掉之前计入的这部分进度
                            rt.downloaded.addAndGet(-have)
                        }
                        raf.setLength(start)
                        raf.seek(start)
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (rt.paused || rt.cancelled) throw CancellationException("paused")
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            raf.write(buf, 0, n)
                            rt.downloaded.addAndGet(n.toLong())
                        }
                    }
                    return file.length()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (rt.paused || rt.cancelled) throw CancellationException("paused")
                fails++
                if (fails >= MAX_RETRY) throw IOException(g("下载失败：${e.message ?: e.javaClass.simpleName}", "Download failed: ${e.message ?: e.javaClass.simpleName}"))
                delay(1500L * fails)
            } finally {
                rt.calls.remove(call)
            }
        }
    }

    /** 把独立的视频轨 / 音频轨文件重封装进一个 mp4 容器（MediaExtractor + MediaMuxer，逐样本拷贝不重编码） */
    private fun muxToMp4(videoFile: File, audioFile: File, outFile: File) {
        if (!videoFile.exists() || videoFile.length() == 0L) throw IOException(g("视频轨为空", "Video track is empty"))
        if (!audioFile.exists() || audioFile.length() == 0L) throw IOException(g("音频轨为空", "Audio track is empty"))
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val vEx = MediaExtractor()
        val aEx = MediaExtractor()
        try {
            vEx.setDataSource(videoFile.absolutePath)
            aEx.setDataSource(audioFile.absolutePath)
            var vTrack = -1
            for (i in 0 until vEx.trackCount) {
                val mime = runCatching { vEx.getTrackFormat(i).getString(MediaFormat.KEY_MIME) }.getOrNull().orEmpty()
                if (mime.startsWith("video/")) { vTrack = i; break }
            }
            var aTrack = -1
            for (i in 0 until aEx.trackCount) {
                val mime = runCatching { aEx.getTrackFormat(i).getString(MediaFormat.KEY_MIME) }.getOrNull().orEmpty()
                if (mime.startsWith("audio/")) { aTrack = i; break }
            }
            if (vTrack < 0) throw IOException(g("视频轨里没有视频流", "No video stream in video track"))
            if (aTrack < 0) throw IOException(g("音频轨里没有音频流", "No audio stream in audio track"))
            val vFmt = vEx.getTrackFormat(vTrack)
            val aFmt = aEx.getTrackFormat(aTrack)
            vEx.selectTrack(vTrack)
            aEx.selectTrack(aTrack)
            val outV = muxer.addTrack(vFmt)
            val outA = muxer.addTrack(aFmt)
            muxer.start()
            copySamples(vEx, outV, muxer)
            copySamples(aEx, outA, muxer)
            muxer.stop()
        } finally {
            runCatching { vEx.release() }
            runCatching { aEx.release() }
            runCatching { muxer.release() }
        }
    }

    private fun copySamples(ex: MediaExtractor, outTrack: Int, muxer: MediaMuxer) {
        val buf = ByteBuffer.allocate(2 * 1024 * 1024)
        val info = MediaCodec.BufferInfo()
        while (true) {
            val size = ex.readSampleData(buf, 0)
            if (size < 0) break
            info.offset = 0
            info.size = size
            info.presentationTimeUs = ex.sampleTime
            info.flags = ex.sampleFlags
            muxer.writeSampleData(outTrack, buf, info)
            if (!ex.advance()) break
        }
    }

    // ------------------------------------------------------------------ HLS（m3u8）

    private data class HlsSegment(
        val url: String,
        val keyMethod: String,
        val keyUri: String?,
        val iv: ByteArray?,
    )

    private data class HlsMedia(val mapUrl: String?, val segments: List<HlsSegment>)

    /** m3u8 分片下载：master 选最高码率 → 逐片拉取（支持 AES-128 解密与 fMP4 init 段）→ 顺序写入 .ts/.mp4 */
    private suspend fun runHls(id: String, rt: Runtime) {
        val task = get(id) ?: return
        val headers = task.headers
        var playlistUrl = task.url
        var text = fetchText(playlistUrl, headers)
        if (text.contains("#EXT-X-STREAM-INF")) {
            val best = pickBestVariant(text, playlistUrl)
                ?: throw IOException(g("m3u8 主列表里没有可用的清晰度", "No usable quality in m3u8 master playlist"))
            playlistUrl = best
            text = fetchText(playlistUrl, headers)
            if (text.contains("#EXT-X-STREAM-INF")) {
                val again = pickBestVariant(text, playlistUrl) ?: throw IOException(g("m3u8 列表解析失败", "Failed to parse m3u8 playlist"))
                playlistUrl = again
                text = fetchText(playlistUrl, headers)
            }
        }
        if (!text.contains("#EXTINF") && !text.contains("#EXT-X-MAP")) {
            throw IOException(g("不是有效的 m3u8 媒体列表", "Not a valid m3u8 media playlist"))
        }
        val media = parseMedia(text, playlistUrl)
        if (media.segments.isEmpty()) throw IOException(g("m3u8 里没有分片", "No segments in m3u8"))

        // 有 EXT-X-MAP（fMP4 分片）→ 产出 .mp4；否则 .ts
        if (media.mapUrl != null && !task.fileName.endsWith(".mp4", ignoreCase = true)) {
            val newName = task.fileName.substringBeforeLast('.', task.fileName) + ".mp4"
            update(id) { it.copy(fileName = newName) }
        }

        val out = RandomAccessFile(partFile(id), "rw")
        out.setLength(0)
        out.seek(0)
        var written = 0L
        rt.downloaded.set(0)
        try {
            media.mapUrl?.let { mu ->
                val bytes = fetchBytes(mu, headers, rt)
                out.write(bytes)
                written += bytes.size
                rt.downloaded.set(written)
            }
            var key: SecretKeySpec? = null
            var ivAttr: ByteArray? = null
            var method = "NONE"
            val total = media.segments.size.toLong()
            for ((idx, seg) in media.segments.withIndex()) {
                if (rt.paused || rt.cancelled) break
                if (seg.keyMethod != method) {
                    method = seg.keyMethod
                    if (method == "AES-128") {
                        val ku = seg.keyUri ?: throw IOException(g("AES-128 缺少密钥地址", "AES-128 key URI missing"))
                        val kb = fetchBytes(ku, headers, rt)
                        if (kb.size < 16) throw IOException(g("AES-128 密钥长度异常", "AES-128 key length invalid"))
                        key = SecretKeySpec(kb.copyOf(16), "AES")
                        ivAttr = seg.iv
                    } else {
                        key = null
                        ivAttr = null
                    }
                } else if (method == "AES-128" && seg.iv != null) {
                    ivAttr = seg.iv
                }
                val data = fetchBytes(seg.url, headers, rt)
                val plain = if (method == "AES-128" && key != null) {
                    val iv = ivAttr ?: defaultIv(idx.toLong())
                    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                    cipher.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(iv))
                    cipher.doFinal(data)
                } else data
                out.write(plain)
                written += plain.size
                rt.downloaded.set(written)
                update(id) {
                    it.copy(
                        downloaded = written,
                        segments = listOf(Segment(0L, total, (idx + 1).toLong().coerceAtMost(total))),
                    )
                }
            }
            if (rt.paused || rt.cancelled) return
        } finally {
            runCatching { out.close() }
        }
    }

    private suspend fun fetchText(url: String, headers: Map<String, String>): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", Parser.UA)
            .header("Accept", "*/*")
        for ((k, v) in headers) req.header(k, v)
        http.newCall(req.build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException(g("播放列表 HTTP ${r.code}", "Playlist HTTP ${r.code}"))
            val body = r.body?.string() ?: throw IOException(g("播放列表为空", "Playlist is empty"))
            if (body.length > 4 * 1024 * 1024) throw IOException(g("播放列表过大", "Playlist too large"))
            return body
        }
    }

    /** master 列表里选 BANDWIDTH 最高的 variant */
    private fun pickBestVariant(text: String, base: String): String? {
        val lines = text.lines()
        val bwRe = Regex("BANDWIDTH=(\\d+)")
        var bestBandwidth = -1L
        var bestUrl: String? = null
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                val bw = bwRe.find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                var j = i + 1
                while (j < lines.size && (lines[j].isBlank() || lines[j].trim().startsWith("#"))) j++
                if (j < lines.size) {
                    val uri = resolveUrl(base, lines[j].trim())
                    if (bw > bestBandwidth) {
                        bestBandwidth = bw
                        bestUrl = uri
                    }
                }
                i = j + 1
            } else i++
        }
        return bestUrl
    }

    private fun resolveUrl(base: String, ref: String): String {
        if (ref.startsWith("http://") || ref.startsWith("https://")) return ref
        base.toHttpUrlOrNull()?.resolve(ref)?.toString()?.let { return it }
        return runCatching { URL(URL(base), ref).toString() }.getOrElse { ref }
    }

    private fun parseHexBytes(hex: String): ByteArray? {
        val h = hex.removePrefix("0x").removePrefix("0X")
        if (h.isEmpty() || h.length % 2 != 0) return null
        return runCatching {
            ByteArray(h.length / 2) { i -> h.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }

    private fun defaultIv(seq: Long): ByteArray {
        val iv = ByteArray(16)
        var v = seq
        for (i in 15 downTo 8) {
            iv[i] = (v and 0xFF).toByte()
            v = v shr 8
        }
        return iv
    }

    private fun parseMedia(text: String, base: String): HlsMedia {
        var mapUrl: String? = null
        var curMethod = "NONE"
        var curKeyUri: String? = null
        var curIv: ByteArray? = null
        val segs = ArrayList<HlsSegment>()
        val methodRe = Regex("METHOD=([A-Za-z0-9\\-]+)")
        val uriRe = Regex("URI=\"([^\"]+)\"")
        val ivRe = Regex("IV=0[xX]([0-9a-fA-F]+)")
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                when {
                    line.startsWith("#EXT-X-KEY") -> {
                        val method = methodRe.find(line)?.groupValues?.getOrNull(1) ?: "NONE"
                        val uri = uriRe.find(line)?.groupValues?.getOrNull(1)
                        val ivHex = ivRe.find(line)?.groupValues?.getOrNull(1)
                        curMethod = method
                        curKeyUri = uri?.let { resolveUrl(base, it) }
                        curIv = ivHex?.let { parseHexBytes(it) }
                    }
                    line.startsWith("#EXT-X-MAP") -> {
                        val uri = uriRe.find(line)?.groupValues?.getOrNull(1)
                        if (uri != null) mapUrl = resolveUrl(base, uri)
                    }
                }
            } else {
                segs.add(HlsSegment(url = resolveUrl(base, line), keyMethod = curMethod, keyUri = curKeyUri, iv = curIv))
            }
        }
        return HlsMedia(mapUrl, segs)
    }

    private suspend fun fetchBytes(url: String, headers: Map<String, String>, rt: Runtime): ByteArray {
        var fails = 0
        while (true) {
            if (rt.paused || rt.cancelled) throw CancellationException("paused")
            val req = Request.Builder().url(url)
                .header("User-Agent", Parser.UA)
                .header("Accept-Encoding", "identity")
            for ((k, v) in headers) req.header(k, v)
            val call = http.newCall(req.build())
            rt.calls.add(call)
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    return resp.body?.bytes() ?: throw IOException(g("响应为空", "Empty response"))
                }
            } catch (e: Exception) {
                if (rt.paused || rt.cancelled) throw CancellationException("paused")
                fails++
                if (fails >= MAX_RETRY) throw IOException(g("分片下载失败：${e.message ?: e.javaClass.simpleName}", "Chunk download failed: ${e.message ?: e.javaClass.simpleName}"))
                delay(1200L * fails)
            } finally {
                rt.calls.remove(call)
            }
        }
    }

    // ------------------------------------------------------------------ Gopeed 内核（磁力 / BT 与通用 HTTP）

    /**
     * Gopeed 任务主循环（磁力/BT 与普通 HTTP 直链共用）：确保内核已启动 → 建任务（或续传已有任务）→
     * 每 700ms 轮询运行态回写进度 → 完成后读任务详情拿真实名字并导出成品。
     * 暂停/删除由 [pause]/[remove] 置位，循环里转发给内核。
     */
    private suspend fun runGopeed(id: String, rt: Runtime, task: DownloadTask) {
        val ctx = appCtx ?: throw IOException(g("应用上下文不可用", "App context unavailable"))
        if (!GopeedEngine.isInstalled(ctx)) {
            throw IOException(
                if (task.magnet) g("未安装磁力/BT 内核，请先到「设置 → 磁力 / BT 引擎」安装内核", "Magnet / BT core is not installed. Install it in Settings → Magnet / BT engine first")
                else g("未安装 Gopeed 内核，请先到「设置 → 磁力 / BT 引擎」导入内核，或切回内置下载器", "Gopeed core is not installed. Import it in Settings → Magnet / BT engine, or switch back to the built-in downloader")
            )
        }
        val engineDir = dir
        engineDir.mkdirs()
        var engineId = task.engineId
        if (engineId.isBlank()) {
            engineId = withContext(Dispatchers.IO) {
                if (GopeedEngine.state.value != GopeedEngine.State.RUNNING) {
                    GopeedEngine.start(ctx, engineDir)
                }
                GopeedEngine.createTask(
                    url = task.url,
                    saveDir = engineDir,
                    headers = task.headers,
                    connections = if (task.magnet) 0 else threadsPerTask.coerceIn(1, 16),
                    name = if (task.magnet) "" else task.fileName,
                    labels = mapOf("cloudripTaskId" to id),
                )
            }
            Log.d("DownloadEngine", "Gopeed 任务已在内核创建：task=$id engineId=$engineId magnet=${task.magnet}")
            update(id) { it.copy(engineId = engineId) }
            persist()
        } else {
            // 续传：先确保内核已启动（冷启动后引擎状态是 INSTALLED），再让内核继续该任务
            withContext(Dispatchers.IO) {
                if (GopeedEngine.state.value != GopeedEngine.State.RUNNING) {
                    GopeedEngine.start(ctx, engineDir)
                }
                runCatching { GopeedEngine.continueTask(engineId) }
            }
        }

        var misses = 0
        while (true) {
            if (rt.cancelled) {
                withContext(Dispatchers.IO) { runCatching { GopeedEngine.deleteTask(engineId) } }
                return
            }
            if (rt.paused) {
                withContext(Dispatchers.IO) { runCatching { GopeedEngine.pauseTask(engineId) } }
                return
            }
            val status = withContext(Dispatchers.IO) {
                runCatching { GopeedEngine.taskStatus(engineId) }.getOrNull()
            }
            if (status == null) {
                misses++
                if (misses >= 5) {
                    if (rt.paused) return
                    throw IOException(g("内核里找不到这个任务（可能内核数据被清理），请删除后重新添加", "Task not found in the core (its data may have been cleared). Delete it and add it again"))
                }
                delay(700)
                continue
            }
            misses = 0
            when (status.status) {
                "done" -> {
                    completeGopeed(id, rt, engineId, status.total)
                    return
                }
                "error" -> throw IOException(
                    if (task.magnet) g("内核下载失败（磁力任务）", "Core download failed (magnet task)")
                    else g("Gopeed 内核下载失败", "Gopeed core download failed")
                )
                "pause" -> {
                    rt.paused = true
                    return
                }
                else -> {
                    val total = status.total
                    rt.downloaded.set(status.downloaded)
                    update(id) { t ->
                        t.copy(
                            downloaded = status.downloaded,
                            totalBytes = if (total > 0L) total else t.totalBytes,
                        )
                    }
                }
            }
            delay(700)
        }
    }

    /** Gopeed 任务完成：读内核详情拿真实名字 → 落盘核对 → 单个文件导出到公共下载目录 / 文件夹按目录树导出 */
    private suspend fun completeGopeed(id: String, rt: Runtime, engineId: String, total: Long) {
        val ctx = appCtx ?: return
        val task = get(id) ?: return
        val detail = withContext(Dispatchers.IO) {
            runCatching { GopeedEngine.taskDetail(engineId) }.getOrNull()
        }
        val rawName = detail?.name?.takeIf { it.isNotBlank() } ?: task.fileName
        val realName = Parser.sanitizeFileName(rawName)
        val local = File(dir, rawName).takeIf { it.exists() }
            ?: File(dir, task.fileName).takeIf { it.exists() }
            ?: File(dir, rawName)
        var saved = local.absolutePath
        var exportedFiles = 0
        if (local.exists()) {
            if (local.isDirectory) {
                exportedFiles = withContext(Dispatchers.IO) {
                    runCatching { PublicStore.exportFolderToDownloads(ctx, local, realName) }.getOrDefault(0)
                }
            } else {
                val exported = withContext(Dispatchers.IO) {
                    runCatching { PublicStore.exportToDownloads(ctx, local, realName) }.getOrNull()
                }
                if (exported != null) saved = exported
            }
        }
        val size = when {
            total > 0L -> total
            local.isDirectory -> dirSize(local)
            local.isFile -> local.length()
            else -> rt.downloaded.get()
        }
        Log.d("DownloadEngine", "Gopeed 任务完成：task=$id name=$realName size=$size folder=${local.isDirectory} exported=$exportedFiles magnet=${task.magnet}")
        update(id) {
            it.copy(
                status = TaskStatus.DONE,
                downloaded = size,
                totalBytes = if (size > 0L) size else it.totalBytes,
                speed = 0L,
                error = null,
                fileName = realName,
                savedPath = saved,
            )
        }
        rt.completed = true
    }

    private fun dirSize(f: File): Long {
        if (!f.exists()) return 0L
        if (f.isFile) return f.length()
        var sum = 0L
        runCatching { f.walkTopDown().forEach { if (it.isFile) sum += it.length() } }
        return sum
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
        // 导出到公共 Download/CloudRip（系统文件管理器可见）；失败则保留应用私有目录里的文件
        val local = File(dir, target)
        val ctx = appCtx
        val exported = if (ctx != null) PublicStore.exportToDownloads(ctx, local, target) else null
        val saved = exported ?: local.absolutePath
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
        cleanupCloudTemp(task.cleanupFid)
    }

    /** 光鸭受限分享：下载完成后删除转存用的个人盘临时目录（失败静默，下次进账号页可手动清理） */
    private fun cleanupCloudTemp(fid: String) {
        if (fid.isBlank()) return
        scope.launch {
            val token = runCatching { GuangYaSession.accessToken() }.getOrNull() ?: return@launch
            runCatching { GuangYaApi.deleteFiles(token, listOf(fid)) }
                .onFailure { Log.w("DownloadEngine", "清理光鸭临时目录失败：$fid ${it.message}") }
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
        val dao = taskDao ?: return
        val snapshot = _tasks.value
        dbScope.launch {
            runCatching { dao.replaceAll(snapshot.map { it.toEntity() }) }
        }
    }

    private fun load() {
        val dao = taskDao ?: return
        val f = tasksFile
        dbScope.launch {
            runCatching {
                val rows = dao.all()
                if (rows.isNotEmpty()) {
                    val loaded = rows.map { it.toTask() }
                    val loadedIds = loaded.map { it.id }.toSet()
                    // 合并加载期间新入队的任务（避免覆盖用户刚发起的新下载）
                    _tasks.value = loaded + _tasks.value.filter { it.id !in loadedIds }
                } else {
                    val legacy = readLegacyTasks(f)
                    if (legacy.isNotEmpty()) {
                        dao.replaceAll(legacy.map { it.toEntity() })
                        f.renameTo(File(f.parentFile, "tasks.json.migrated"))
                        val loadedIds = legacy.map { it.id }.toSet()
                        _tasks.value = legacy + _tasks.value.filter { it.id !in loadedIds }
                    }
                }
            }
        }
    }

    private fun readLegacyTasks(f: File): List<DownloadTask> {
        if (!f.exists()) return emptyList()
        return runCatching {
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
                        groupId = o.optString("groupId", ""),
                        groupName = o.optString("groupName", ""),
                        hls = o.optBoolean("hls", false),
                        mergeAudioUrl = o.optString("mergeAudioUrl", ""),
                        engineId = o.optString("engineId", ""),
                        magnet = o.optBoolean("magnet", false),
                        cleanupFid = o.optString("cleanupFid", ""),
                    )
                )
            }
            list
        }.getOrDefault(emptyList())
    }

    private fun DownloadTask.toEntity(): DownloadTaskEntity {
        val hd = JSONObject()
        for ((k, v) in headers) hd.put(k, v)
        val segs = JSONArray()
        for (sg in segments) {
            segs.put(JSONObject().put("start", sg.start).put("end", sg.endInclusive).put("done", sg.done))
        }
        return DownloadTaskEntity(
            id = id, url = url, fileName = fileName, totalBytes = totalBytes,
            supportsRange = supportsRange, headersJson = hd.toString(), status = status.name,
            downloaded = downloaded, segmentsJson = segs.toString(), error = error, savedPath = savedPath,
            createdAt = createdAt, groupId = groupId, groupName = groupName, hls = hls,
            mergeAudioUrl = mergeAudioUrl, engineId = engineId, magnet = magnet, cleanupFid = cleanupFid,
        )
    }

    private fun DownloadTaskEntity.toTask(): DownloadTask {
        val segs = ArrayList<Segment>()
        runCatching {
            val sa = JSONArray(segmentsJson)
            for (j in 0 until sa.length()) {
                val so = sa.getJSONObject(j)
                segs.add(Segment(so.getLong("start"), so.getLong("end"), so.optLong("done", 0)))
            }
        }
        val hd = HashMap<String, String>()
        runCatching {
            val h = JSONObject(headersJson)
            for (k in h.keys()) hd[k] = h.getString(k)
        }
        val st = runCatching { TaskStatus.valueOf(status) }.getOrElse { TaskStatus.PAUSED }
        return DownloadTask(
            id = id, url = url, fileName = fileName, totalBytes = totalBytes, supportsRange = supportsRange,
            headers = hd,
            status = if (st == TaskStatus.RUNNING || st == TaskStatus.QUEUED) TaskStatus.PAUSED else st,
            downloaded = downloaded, segments = segs, error = error, savedPath = savedPath,
            createdAt = createdAt, groupId = groupId, groupName = groupName, hls = hls,
            mergeAudioUrl = mergeAudioUrl, engineId = engineId, magnet = magnet, cleanupFid = cleanupFid,
        )
    }
}
