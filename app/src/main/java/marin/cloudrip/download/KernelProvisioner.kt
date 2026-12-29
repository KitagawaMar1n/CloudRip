package marin.cloudrip.download

import marin.cloudrip.ui.g

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Gopeed 内核（libgojni.so）的获取链路：**取 Release → 下载 AAR → 解包导入**。
 *
 * 内核仓库：CYQawa/yunx_gopeed_build（按 CPU 架构分包 `libgopeed-<abi>.aar`）。
 * 下载走应用私有目录（导入完就删，不进公共 Download、不需要存储权限）；
 * 界面只暴露 [phase] 一个状态流，设置页弹一个进度弹窗。
 */
object KernelProvisioner {

    const val KERNEL_REPO = "CYQawa/yunx_gopeed_build"
    private const val TAG = "KernelProvisioner"
    private const val PROGRESS_INTERVAL_MS = 200L

    /** 下载阶段（设置页的进度弹窗按它渲染） */
    sealed interface Phase {
        object Idle : Phase
        object FetchingRelease : Phase
        /** total <= 0 表示大小未知 */
        data class Downloading(val downloaded: Long, val total: Long, val speedBps: Long) : Phase
        object Importing : Phase
        data class Done(val fileName: String, val bytes: Long) : Phase
        data class Failed(val message: String) : Phase
    }

    /** 按本机 ABI 挑好的内核 Release */
    data class KernelRelease(
        val tagName: String,
        val assetName: String,
        val assetSize: Long,
        val directUrl: String,
        val digest: String,
    )

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _phase = MutableStateFlow<Phase>(Phase.Idle)
    val phase: StateFlow<Phase> = _phase.asStateFlow()

    private var job: Job? = null
    @Volatile
    private var call: Call? = null

    fun isRunning(): Boolean = job?.isActive == true

    fun reset() {
        if (isRunning()) return
        _phase.value = Phase.Idle
    }

    fun cancel() {
        val j = job ?: return
        runCatching { call?.cancel() }
        j.cancel()
        job = null
        _phase.value = Phase.Idle
    }

    /** 取内核仓库最新 Release，并按本机首选 ABI 挑出对应的 AAR */
    suspend fun fetchRelease(): Result<KernelRelease> = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("https://api.github.com/repos/$KERNEL_REPO/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "CloudRip-Android")
                .build()
            http.newCall(req).execute().use { resp ->
                when (resp.code) {
                    404 -> throw IOException(g("内核仓库 $KERNEL_REPO 还没有 Release（404）", "Kernel repo $KERNEL_REPO has no release yet (404)"))
                    403 -> throw IOException(g("GitHub API 限流（403），请稍后再试，或改用「导入本地 AAR」", "GitHub API rate limited (403), please try again later or use \"Import local AAR\""))
                }
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val body = resp.body?.string() ?: throw IOException(g("响应为空", "Empty response"))
                val o = JSONObject(body)
                val tag = o.optString("tag_name", "").trim().ifBlank { "unknown" }
                val want = GopeedEngine.kernelAssetName()
                val assets = o.optJSONArray("assets")
                var matched: JSONObject? = null
                val names = ArrayList<String>()
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        val n = a.optString("name", "")
                        names.add(n)
                        if (matched == null && n.equals(want, ignoreCase = true)) matched = a
                    }
                }
                val a = matched ?: throw IOException(
                    g(
                        "这个版本（$tag）里没有 $want（本机 ABI：${GopeedEngine.preferredAbi()}）；现有包：${names.joinToString("、").ifBlank { "无" }}",
                        "Release $tag has no $want (device ABI: ${GopeedEngine.preferredAbi()}); available: ${names.joinToString(", ").ifBlank { "none" }}"
                    )
                )
                val url = a.optString("browser_download_url", "")
                if (url.isBlank()) throw IOException(g("内核资产缺少下载地址", "Kernel asset is missing its download URL"))
                KernelRelease(
                    tagName = tag,
                    assetName = a.optString("name", want),
                    assetSize = a.optLong("size", 0L),
                    directUrl = url,
                    digest = a.optString("digest", ""),
                )
            }
        }
    }

    /** 在线获取并自动导入 */
    fun startOnline(context: Context) {
        if (isRunning()) return
        val app = context.applicationContext
        job = scope.launch {
            try {
                _phase.value = Phase.FetchingRelease
                val release = fetchRelease().getOrElse { throw IOException(g("获取内核版本失败：${it.message}", "Failed to get kernel release: ${it.message}")) }
                val dir = GopeedEngine.tempDir(app).apply { mkdirs() }
                val target = File(dir, release.assetName)
                runCatching { target.delete() }
                _phase.value = Phase.Downloading(0L, release.assetSize, 0L)
                downloadFile(release.directUrl, target, release.assetSize)
                verifyDigest(target, release.digest)
                importFromFile(app, target, cleanupSource = true)
            } catch (e: CancellationException) {
                Log.d(TAG, "内核下载已取消")
                _phase.value = Phase.Idle
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "内核下载失败：${e.message}", e)
                _phase.value = Phase.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** 从本地 SAF 选的 AAR 导入 */
    fun importLocal(context: Context, uri: Uri) {
        if (isRunning()) return
        val app = context.applicationContext
        job = scope.launch {
            try {
                _phase.value = Phase.Importing
                val wasRunning = GopeedEngine.state.value == GopeedEngine.State.RUNNING
                val outDir = GopeedEngine.downloadDir(app)
                if (wasRunning) withContext(Dispatchers.IO) { GopeedEngine.stop() }
                val bytes = try {
                    withContext(Dispatchers.IO) { GopeedEngine.installFromAar(app, uri) }
                } finally {
                    if (wasRunning) {
                        runCatching { withContext(Dispatchers.IO) { GopeedEngine.start(app, outDir) } }
                    }
                }
                _phase.value = Phase.Done(g("本地 AAR", "Local AAR"), bytes)
                Log.d(TAG, "本地 AAR 导入完成：libgojni.so $bytes 字节")
            } catch (e: CancellationException) {
                _phase.value = Phase.Idle
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "本地 AAR 导入失败：${e.message}", e)
                _phase.value = Phase.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private suspend fun importFromFile(app: Context, target: File, cleanupSource: Boolean) {
        _phase.value = Phase.Importing
        // 导入前必须先停引擎：installFromAar 不允许在 RUNNING 时覆盖 .so（Go 侧还占着它）
        val wasRunning = GopeedEngine.state.value == GopeedEngine.State.RUNNING
        val outDir = GopeedEngine.downloadDir(app)
        if (wasRunning) withContext(Dispatchers.IO) { GopeedEngine.stop() }
        val bytes = try {
            withContext(Dispatchers.IO) { GopeedEngine.installFromAar(app, Uri.fromFile(target)) }
        } finally {
            // 之前就在跑就把引擎拉回来（新 .so 需重启进程才生效，见 pendingRestartForNewKernel）
            if (wasRunning) {
                runCatching {
                    withContext(Dispatchers.IO) { GopeedEngine.start(app, outDir) }
                }.onFailure { Log.w(TAG, "导入后重启引擎失败：${it.message}") }
            }
        }
        if (cleanupSource) runCatching { target.delete() }
        _phase.value = Phase.Done(target.name, bytes)
        Log.d(TAG, "内核已导入：${target.name} → libgojni.so $bytes 字节")
    }

    private suspend fun downloadFile(url: String, target: File, knownSize: Long) {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "CloudRip-Android")
            .header("Accept", "application/octet-stream")
            .build()
        val c = http.newCall(req)
        call = c
        c.execute().use { resp ->
            if (!resp.isSuccessful) throw IOException(g("下载内核失败：HTTP ${resp.code}", "Failed to download kernel: HTTP ${resp.code}"))
            val body = resp.body ?: throw IOException(g("下载内核失败：响应为空", "Failed to download kernel: empty response"))
            val total = if (knownSize > 0L) knownSize else body.contentLength()
            var done = 0L
            var lastAt = 0L
            var lastBytes = 0L
            var speed = 0L
            body.byteStream().use { input ->
                FileOutputStream(target).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        out.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastAt >= PROGRESS_INTERVAL_MS) {
                            if (lastAt > 0L && done > lastBytes) {
                                speed = (done - lastBytes) * 1000L / (now - lastAt).coerceAtLeast(1L)
                            }
                            lastAt = now
                            lastBytes = done
                            _phase.value = Phase.Downloading(done, total, speed)
                        }
                    }
                }
            }
            _phase.value = Phase.Downloading(done, total, speed)
            if (total > 0L && done != total) {
                throw IOException(g("内核文件大小校验失败：期望 $total 字节，实际 $done 字节", "Kernel file size check failed: expected $total bytes, got $done bytes"))
            }
            if (done <= 0L) throw IOException(g("下载下来的内核包是空的", "Downloaded kernel package is empty"))
        }
    }

    /** 校验 GitHub 给的 sha256 摘要（没有摘要则跳过）；失败即视为损坏，不导入 */
    private fun verifyDigest(target: File, digest: String) {
        val expected = digest.removePrefix("sha256:").trim().lowercase()
        if (expected.length != 64) return
        val md = MessageDigest.getInstance("SHA-256")
        target.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                md.update(buffer, 0, read)
            }
        }
        val actual = md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        if (actual != expected) {
            runCatching { target.delete() }
            throw IOException(g("内核包校验失败（sha256 不匹配），已丢弃：$actual", "Kernel package verification failed (sha256 mismatch), discarded: $actual"))
        }
    }
}