package marin.cloudrip.download

import marin.cloudrip.ui.g

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.util.Log
import com.gopeed.libgopeed.InvokeResultListener
import com.gopeed.libgopeed.Libgopeed
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream

/**
 * Gopeed 内置下载内核（进程内嵌 gomobile 编译出的 libgojni.so）。
 *
 * 这里不是 Kotlin 实现的下载器，而是 Gopeed 的 Go 核心（BT / 磁力 / HTTP / HLS 等协议），
 * 通过 gomobile 生成的 Java 桥接类直接调用；所有 REST 路由都在本进程内分发（apiEnable=false，
 * 不监听任何 TCP 端口）。
 *
 * 内核文件来源：用户在设置页「在线获取」或「导入本地 AAR」（libgopeed-<abi>.aar），
 * 本类负责把包内 jni/<abi>/libgojni.so 解到 filesDir/gopeed/lib/ 后 System.load。
 * 不把它打进 APK 是因为 .so 有 50+ MB（静态链接了整个 Go 运行时），而 Java 桥接类只有 12 KB
 * （已作为 app/libs/gopeed-classes.jar 编译进 APK；该 jar 是打过补丁的版本，见 loadLibrary 注释）。
 *
 * 调用约定：本类所有方法都会阻塞（invoke 内部等引擎回调），必须在 IO 线程调用，不要在 UI 线程直接调。
 */
object GopeedEngine {

    /** 引擎状态：未导入 / 已导入未启动 / 运行中 */
    enum class State { NOT_INSTALLED, INSTALLED, RUNNING }

    private const val DIR_NAME = "gopeed"
    private const val SO_NAME = "libgojni.so"
    private const val TAG = "GopeedEngine"

    /** AAR 内可能存在的 ABI 目录名（按 Build.SUPPORTED_ABIS 顺序挑第一个命中的） */
    private val KNOWN_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

    /** 进程内调用请求号（引擎按此号回调结果，只用于配对，单调递增即可） */
    private val requestId = AtomicLong(1L)

    private val _state = MutableStateFlow(State.NOT_INSTALLED)
    val state: StateFlow<State> = _state.asStateFlow()

    /** 最近一次失败原因（原样保留引擎/系统给的错误文本，便于真机排查） */
    @Volatile
    var lastError: String? = null
        private set

    /**
     * 「刚导入的新内核要重启应用才生效」：本进程已经 System.load 过旧库（dlopen 进来的库卸载不掉），
     * 导入只是把文件换掉，真正加载要等下一次冷启动。
     */
    @Volatile
    var pendingRestartForNewKernel: Boolean = false
        private set

    /** 引擎 API 端口；apiEnable=false 时无监听器，为 0 */
    @Volatile
    var port: Int = 0
        private set

    /** 本进程是否已经 System.load 过引擎库 */
    @Volatile
    private var loaded = false

    /** 引擎库文件（导入后才有） */
    fun soFile(context: Context): File = File(File(context.filesDir, "$DIR_NAME/lib"), SO_NAME)

    fun isInstalled(context: Context): Boolean = soFile(context).isFile

    fun soSize(context: Context): Long = soFile(context).let { if (it.isFile) it.length() else 0L }

    /** 内核临时包目录（应用私有目录，导入完就删，不进公共 Download） */
    fun tempDir(context: Context): File = File(context.filesDir, "$DIR_NAME/kernel")

    /** 本机首选 ABI（下载哪个包与导入时解哪个目录必须同一个口径） */
    fun preferredAbi(): String =
        Build.SUPPORTED_ABIS.firstOrNull { it in KNOWN_ABIS } ?: "arm64-v8a"

    /** 本机首选 ABI 对应的内核包名：`libgopeed-<abi>.aar` */
    fun kernelAssetName(): String = "libgopeed-${preferredAbi()}.aar"

    private const val PREFS = "cloudrip_settings"
    private const val KEY_SUBDIR = "gopeed_subdir"
    const val DEFAULT_SUBDIR = "CloudRip"

    /** 磁力/BT 下载子目录名（应用专属外部下载目录下的一级子文件夹，默认 CloudRip） */
    fun subdirName(context: Context): String {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SUBDIR, DEFAULT_SUBDIR).orEmpty()
        return sanitizeSubdir(raw)
    }

    fun sanitizeSubdir(raw: String): String {
        val cleaned = raw.trim().trim('.', '/', '\\').replace(Regex("""[\\/:*?"<>|\x00-\x1f]"""), "")
            .take(40).trim()
        return cleaned.ifBlank { DEFAULT_SUBDIR }
    }

    /** 保存子目录偏好；返回实际生效的名字。内核运行中需重启应用后生效（Gopeed 启动时固定下载目录） */
    fun setSubdir(context: Context, raw: String): String {
        val name = sanitizeSubdir(raw)
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_SUBDIR, name).apply()
        return name
    }

    /** 引擎的下载目录（真实文件系统路径；与内置下载器同一个应用专属外部目录，免存储权限） */
    fun downloadDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.filesDir, "downloads")
        return File(base, subdirName(context)).apply { mkdirs() }
    }

    /** 把内存里的状态与真实文件对齐一次（进程重启后一律是 NOT_INSTALLED，需要手动同步） */
    fun syncInstalledState(context: Context) {
        if (_state.value == State.RUNNING) return
        val next = if (isInstalled(context)) State.INSTALLED else State.NOT_INSTALLED
        if (_state.value != next) {
            Log.d(TAG, "状态同步：${_state.value} → $next")
            _state.value = next
        }
    }

    /**
     * 导入 AAR：从 Uri 流式解出本机 ABI 的 libgojni.so，只写出解压后的 .so。
     * @return 解出的字节数
     */
    fun installFromAar(context: Context, uri: Uri): Long {
        if (_state.value == State.RUNNING) {
            throw IllegalStateException(g("请先停止引擎，再导入新的内核文件", "Stop the engine before importing a new core file"))
        }
        val abi = preferredAbi()
        val so = soFile(context)
        val dir = so.parentFile ?: throw IllegalStateException(g("内核目录不可用", "Core directory unavailable"))
        Log.d(TAG, "导入开始：abi=$abi supportedAbis=${Build.SUPPORTED_ABIS.joinToString()} → ${so.absolutePath}")
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IllegalStateException(g("无法创建内核目录：${dir.absolutePath}", "Failed to create core directory: ${dir.absolutePath}"))
        }

        val tmp = File(dir, "$SO_NAME.tmp")
        var written = 0L
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException(g("无法读取所选文件", "Failed to read the selected file"))
        input.use { raw ->
            ZipInputStream(BufferedInputStream(raw)).use { zip ->
                var entry = zip.nextEntry
                var found = false
                val entries = ArrayList<String>()
                while (entry != null) {
                    if (entries.size < 24) entries.add(entry.name)
                    // 精确匹配 jni/<abi>/libgojni.so（AAR 里只有这一个 .so）
                    if (!entry.isDirectory && entry.name == "jni/$abi/$SO_NAME") {
                        FileOutputStream(tmp).use { out -> written = zip.copyTo(out) }
                        found = true
                        break
                    }
                    entry = zip.nextEntry
                }
                if (!found) {
                    throw IllegalStateException(
                        g("这个 AAR 里没有 jni/$abi/$SO_NAME（本机首选 ABI：$abi；包内条目：${entries.joinToString("、").ifBlank { "空" }}）", "This AAR has no jni/$abi/$SO_NAME (preferred ABI: $abi; entries in package: ${entries.joinToString(", ").ifBlank { "empty" }})")
                    )
                }
            }
        }
        if (written <= 0L) {
            runCatching { tmp.delete() }
            throw IllegalStateException(g("解出的内核文件是空的", "Extracted core file is empty"))
        }
        if (so.exists() && !so.delete()) {
            runCatching { tmp.delete() }
            throw IllegalStateException(g("无法覆盖旧的内核文件：${so.absolutePath}", "Failed to overwrite the old core file: ${so.absolutePath}"))
        }
        if (!tmp.renameTo(so)) {
            runCatching { tmp.delete() }
            throw IllegalStateException(g("无法写入内核文件：${so.absolutePath}", "Failed to write core file: ${so.absolutePath}"))
        }
        // 尽量以只读文件加载：Android 10+ 对「由可写 fd 映射出的可执行代码」有额外限制
        so.setReadable(true, true)
        so.setWritable(false, false)

        if (loaded) {
            lastError = g("内核已在本进程中加载过，新文件需重启应用后才会生效", "The core was already loaded in this process; restart the app for the new file to take effect")
            pendingRestartForNewKernel = true
        } else {
            lastError = null
            pendingRestartForNewKernel = false
        }
        _state.value = State.INSTALLED
        Log.d(TAG, "导入完成：写出 $written 字节 → ${so.absolutePath}")
        return written
    }

    /** 删除导入的内核文件（本进程已加载的库仍然有效，直至进程结束） */
    fun uninstall(context: Context) {
        if (_state.value == State.RUNNING) throw IllegalStateException(g("请先停止引擎", "Stop the engine first"))
        val so = soFile(context)
        if (so.exists() && !so.delete()) {
            throw IllegalStateException(g("删除失败：${so.absolutePath}", "Delete failed: ${so.absolutePath}"))
        }
        _state.value = State.NOT_INSTALLED
        pendingRestartForNewKernel = loaded
    }

    /**
     * 启动引擎（幂等：已在运行直接返回）。
     * @param downloadDir 下载保存目录，必须是真实文件系统路径（Gopeed 写不了 SAF 的 content:// 目录）
     */
    fun start(context: Context, downloadDir: File): Int {
        if (_state.value == State.RUNNING) return port
        val so = soFile(context)
        Log.d(TAG, "启动引擎：${describe(so)} loaded=$loaded 下载目录=${downloadDir.absolutePath}")
        if (!so.isFile) {
            throw IllegalStateException(g("还没有导入 Gopeed 内核（缺少 ${so.absolutePath}）", "Gopeed core not imported yet (missing ${so.absolutePath})"))
        }
        lastError = null
        try {
            if (!loaded) {
                loadLibrary(so)
                loaded = true
            }
            val cfg = buildConfig(context, downloadDir).toString()
            Log.d(TAG, "调用 Libgopeed.start")
            port = Libgopeed.start(cfg).toInt()
            _state.value = State.RUNNING
            Log.d(TAG, "引擎已启动：port=$port")
            // 并发上限与不做种：失败只记日志，绝不让引擎启动失败
            runCatching { applyRuntimeConfig() }
                .onFailure { Log.w(TAG, "下发引擎运行配置失败：${it.message}") }
            return port
        } catch (e: Throwable) {
            lastError = e.message ?: e.toString()
            Log.e(TAG, "启动引擎失败：${e.javaClass.name}: ${e.message}\n$LOAD_HINT", e)
            throw e
        }
    }

    /** 停止引擎（Go 侧内部上限 3 秒，超时未完成的任务会以错误回调收尾） */
    fun stop() {
        if (_state.value != State.RUNNING) return
        Log.d(TAG, "停止引擎")
        try {
            Libgopeed.stop()
        } catch (e: Throwable) {
            lastError = e.message ?: e.toString()
            Log.e(TAG, "停止引擎失败：${e.javaClass.name}: ${e.message}", e)
        }
        _state.value = State.INSTALLED
        port = 0
    }

    /**
     * 进程内 REST 调用（等价于 Gopeed 的 HTTP API，但不走 TCP、不需要 apiToken）。
     * @return 响应信封 JSON（{code,msg,data}）；code != 0 时抛异常并带上服务端的 msg。
     */
    fun invoke(method: String, path: String, query: String? = null, body: String? = null): JSONObject {
        if (_state.value != State.RUNNING) throw IllegalStateException(g("引擎未启动", "Engine is not running"))
        val id = requestId.incrementAndGet()
        val latch = CountDownLatch(1)
        var ok = false
        var payload: String? = null
        val listener = object : InvokeResultListener {
            override fun onResult(id: Long, success: Boolean, data: String?) {
                ok = success
                payload = data
                latch.countDown()
            }
        }
        Log.d(TAG, "调用引擎：$method $path body=${(body ?: "").take(180)} id=$id")
        Libgopeed.invokeAsync(method, path, query ?: "", body ?: "", id, listener)
        if (!latch.await(60, TimeUnit.SECONDS)) {
            throw IllegalStateException(g("引擎调用超时（60 秒）：$method $path", "Engine call timed out (60s): $method $path"))
        }
        if (!ok) {
            throw IllegalStateException(
                payload?.takeIf { it.isNotBlank() } ?: g("引擎调用失败：$method $path", "Engine call failed: $method $path")
            )
        }
        val text = payload ?: ""
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw IllegalStateException(g("引擎返回内容无法解析：${text.take(200)}", "Failed to parse engine response: ${text.take(200)}"))
        }
        val code = json.optInt("code", 0)
        if (code != 0) {
            val msg = json.optString("msg").ifBlank { g("引擎返回错误码 $code", "Engine returned error code $code") }
            Log.e(TAG, "引擎返回错误：$method $path code=$code msg=$msg")
            throw IllegalStateException(msg)
        }
        return json
    }

    /**
     * 把「引擎运行期由 App 决定的配置」下发进引擎：并发上限 + BT 不做种。
     * 启动配置里的 downloadConfig 只在空库首次生效，之后必须走 REST 写回。
     *
     * BT 不做种：seedRatio=0 && seedTime=0 && seedKeep=false 在 Gopeed 里不是「关」而是永远做种，
     * 真正能立刻停的是 seedTime=1（秒）。
     */
    fun applyRuntimeConfig() {
        val cfg = invoke("GET", "/api/v1/config").optJSONObject("data")
            ?: throw IllegalStateException(g("引擎没有返回配置", "Engine did not return config"))
        val maxRunning = maxRunningOf()
        cfg.put("maxRunning", maxRunning)
        val protocols = cfg.optJSONObject("protocolConfig") ?: JSONObject()
        val bt = protocols.optJSONObject("bt") ?: JSONObject()
        bt.put("seedKeep", false)
        bt.put("seedRatio", 0)
        bt.put("seedTime", 1)
        protocols.put("bt", bt)
        cfg.put("protocolConfig", protocols)
        invoke("PUT", "/api/v1/config", null, cfg.toString())
        Log.d(TAG, "已下发引擎运行配置：maxRunning=$maxRunning BT不做种")
    }

    /**
     * 「最大同时下载任务数」改完后立刻生效（引擎没在跑则忽略，下次 start 会带上新值）。
     * 上限调大时按空位数唤醒排队中的任务。
     */
    fun applyMaxRunning(): Int? {
        if (_state.value != State.RUNNING) return null
        val value = maxRunningOf()
        val cfg = invoke("GET", "/api/v1/config").optJSONObject("data")
            ?: throw IllegalStateException(g("引擎没有返回配置", "Engine did not return config"))
        cfg.put("maxRunning", value)
        invoke("PUT", "/api/v1/config", null, cfg.toString())

        val tasks = invoke("GET", "/api/v1/tasks").optJSONArray("data")
        var running = 0
        val waiting = ArrayList<String>()
        for (i in 0 until (tasks?.length() ?: 0)) {
            val t = tasks?.optJSONObject(i) ?: continue
            when (t.optString("status")) {
                "running" -> running++
                "wait" -> t.optString("id").takeIf { it.isNotBlank() }?.let { waiting.add(it) }
            }
        }
        var free = value - running
        var woken = 0
        for (id in waiting) {
            if (free <= 0) break
            runCatching { invoke("PUT", "/api/v1/tasks/$id/continue") }
                .onFailure { Log.w(TAG, "唤醒排队任务失败：engineId=$id ${it.message}") }
            free--
            woken++
        }
        Log.d(TAG, "并发上限已更新：maxRunning=$value 在跑=$running 排队=${waiting.size} 唤醒=$woken")
        return value
    }

    private fun maxRunningOf(): Int = DownloadEngine.maxConcurrent.coerceAtLeast(1)

    /** 列表/详情里的任务运行态（字段名对照 Gopeed 的 TaskRuntimeStatus） */
    data class TaskView(
        val id: String,
        val status: String,
        val downloaded: Long,
        val total: Long,
        val speed: Long,
    )

    /** 取单个任务的运行态（GET /api/v1/tasks/{id}/status） */
    fun taskStatus(id: String): TaskView {
        val data = invoke("GET", "/api/v1/tasks/$id/status").optJSONObject("data")
            ?: throw IllegalStateException(g("引擎没有返回任务状态", "Engine did not return task status"))
        return TaskView(
            id = id,
            status = data.optString("status"),
            downloaded = data.optLong("downloaded"),
            total = data.optLong("total"),
            speed = data.optLong("speed"),
        )
    }

    /**
     * 引擎任务详情（GET /api/v1/tasks/{id} → meta.res）。
     * 磁力（BT）任务的真实名字是内核解析出元数据之后才有的，所以完成时必须补读一次详情。
     */
    data class TaskDetail(
        val name: String,
        val fileCount: Int,
        /** true = 落盘是目录（多文件种子 <下载目录>/<种子名>/...）；false = 单个文件 */
        val folder: Boolean,
    )

    fun taskDetail(id: String): TaskDetail {
        val data = invoke("GET", "/api/v1/tasks/$id").optJSONObject("data")
            ?: throw IllegalStateException(g("引擎没有返回任务详情", "Engine did not return task details"))
        val res = data.optJSONObject("meta")?.optJSONObject("res")
        val files = res?.optJSONArray("files")
        val count = files?.length() ?: 0
        val hasSubPath = (0 until count).any {
            files?.optJSONObject(it)?.optString("path").orEmpty().isNotBlank()
        }
        return TaskDetail(
            name = res?.optString("name").orEmpty().ifBlank { data.optString("name") },
            fileCount = count,
            folder = hasSubPath || count > 1,
        )
    }

    /**
     * 建任务（POST /api/v1/tasks），返回引擎任务 ID。
     * @param name 文件名（Options.name）；磁力任务元数据到手前没有名字，传空由内核自己命名
     * @param labels 自定义标签，可塞本地任务 id 做反查
     */
    fun createTask(
        url: String,
        saveDir: File,
        headers: Map<String, String> = emptyMap(),
        connections: Int = 0,
        name: String = "",
        labels: Map<String, String> = emptyMap(),
    ): String {
        val req = JSONObject().apply {
            put("url", url)
            if (headers.isNotEmpty()) {
                put("extra", JSONObject().apply { put("header", JSONObject(headers)) })
            }
            if (labels.isNotEmpty()) put("labels", JSONObject(labels))
        }
        val opts = JSONObject().apply {
            put("path", saveDir.absolutePath)
            if (name.isNotBlank()) put("name", name)
            if (connections > 0) {
                put("extra", JSONObject().apply { put("connections", connections) })
            }
        }
        val body = JSONObject().apply {
            put("req", req)
            put("opts", opts)
        }
        val resp = invoke("POST", "/api/v1/tasks", null, body.toString())
        val id = when (val data = resp.opt("data")) {
            is JSONObject -> data.optString("id")
            is String -> data
            else -> ""
        }
        if (id.isBlank()) throw IllegalStateException(g("引擎没有返回任务 ID", "Engine did not return a task ID"))
        return id
    }

    /** 暂停 / 继续 / 删除任务 */
    fun pauseTask(id: String) {
        invoke("PUT", "/api/v1/tasks/$id/pause")
    }

    fun continueTask(id: String) {
        invoke("PUT", "/api/v1/tasks/$id/continue")
    }

    fun deleteTask(id: String) {
        invoke("DELETE", "/api/v1/tasks/$id")
    }

    /** 引擎版本（GET /api/v1/info → data.version） */
    fun engineVersion(): String =
        invoke("GET", "/api/v1/info").optJSONObject("data")?.optString("version") ?: ""

    // ---------- 内部实现 ----------

    private const val LOAD_HINT =
        "排查提示：① couldn't find \"libgojni.so\" ⇒ app/libs/gopeed-classes.jar 不是打过补丁的版本；" +
            "② NoClassDefFoundError ⇒ 桥接类在本进程里已初始化失败，必须杀掉应用重开后再试。"

    private fun describe(so: File): String =
        "path=${so.absolutePath} isFile=${so.isFile} size=${if (so.isFile) so.length() else -1L}"

    /**
     * 加载引擎动态库。调用前绝不能触碰任何 go.* / com.gopeed.* 类：桥接类的静态初始化一旦抛错，
     * JVM 会把该类的初始化失败永久记住（同一进程内无法再重试），所以顺序必须是「先 load 成功，再用桥接类」。
     */
    private fun loadLibrary(so: File) {
        var directError = ""
        Log.d(TAG, "加载引擎动态库：${describe(so)}")
        try {
            System.load(so.absolutePath)
            Log.d(TAG, "System.load 成功：${so.absolutePath}")
            return
        } catch (e: UnsatisfiedLinkError) {
            directError = e.message ?: e.toString()
            Log.e(TAG, "System.load 失败：$directError", e)
        }
        try {
            System.loadLibrary("gojni")
            Log.d(TAG, "System.loadLibrary(\"gojni\") 成功（回退路径）")
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "System.loadLibrary(\"gojni\") 失败：${e.message}", e)
            throw IllegalStateException(
                g("引擎动态库加载失败（两种方式都失败）\n① System.load(${so.absolutePath})：$directError\n② System.loadLibrary(\"gojni\")：${e.message ?: "-"}", "Failed to load engine native library (both methods failed)\n① System.load(${so.absolutePath}): $directError\n② System.loadLibrary(\"gojni\"): ${e.message ?: "-"}")
            )
        }
    }

    /** 组装 Gopeed 启动配置（字段名对照 pkg/rest/model/server.go 的 StartConfig） */
    private fun buildConfig(context: Context, downloadDir: File): JSONObject {
        val root = File(context.filesDir, DIR_NAME)
        val store = File(root, "store").apply { mkdirs() }
        val temp = File(root, "tmp").apply { mkdirs() }
        downloadDir.mkdirs()
        return JSONObject().apply {
            put("storage", "bolt")
            put("storageDir", store.absolutePath + File.separator)
            put("tempDir", temp.absolutePath + File.separator)
            // 只走进程内分发：不开监听端口，也就不需要 apiToken
            put("apiEnable", false)
            put("refreshInterval", 500)
            put("downloadConfig", JSONObject().apply {
                put("downloadDir", downloadDir.absolutePath)
                put("maxRunning", maxRunningOf())
                put("autoStartTasks", false)
                put("protocolConfig", JSONObject())
            })
        }
    }
}
