package marin.cloudrip.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import marin.cloudrip.core.PublicStore
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 应用内预览页：图片（双指缩放）/ 视频 / 音频 / 文本。
 *
 * 支持两种来源：
 * - 本地已下载文件：传 content:// 或文件路径；
 * - 远程直链：传 http(s) 地址 + 请求头（Referer / Cookie 等，视频流不再 403）。
 */
class PreviewActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val uriStr = intent.getStringExtra(EXTRA_URI).orEmpty()
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty().ifBlank { g("预览", "Preview") }
        @Suppress("DEPRECATION")
        val headers: Map<String, String> =
            (intent.getSerializableExtra(EXTRA_HEADERS) as? HashMap<*, *>)
                ?.entries?.filter { it.key is String && it.value is String }
                ?.associate { it.key as String to it.value as String }
                ?: emptyMap()

        setContent {
            val zh = remember { marin.cloudrip.core.LangPrefs.isChinese(applicationContext, marin.cloudrip.core.LangPrefs.mode.value) }
            androidx.compose.runtime.CompositionLocalProvider(LocalAppZh provides zh) {
                CloudRipTheme {
                    PreviewContent(
                        uriStr = uriStr,
                        name = name,
                        headers = headers,
                        onBack = { finish() },
                    )
                }
            }
        }
    }

    companion object {
        private const val EXTRA_URI = "uri"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_HEADERS = "headers"

        fun launch(ctx: Context, uri: String, name: String, headers: Map<String, String> = emptyMap()) {
            val i = Intent(ctx, PreviewActivity::class.java)
                .putExtra(EXTRA_URI, uri)
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_HEADERS, HashMap(headers))
            if (ctx !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
        }
    }
}

private enum class PreviewKind { IMAGE, VIDEO, AUDIO, TEXT, OTHER }

fun isPreviewable(name: String): Boolean = kindOf(name) != PreviewKind.OTHER

private fun kindOf(name: String): PreviewKind {
    val mime = PublicStore.mimeOf(name)
    return when {
        mime.startsWith("image/") -> PreviewKind.IMAGE
        mime.startsWith("video/") -> PreviewKind.VIDEO
        mime.startsWith("audio/") -> PreviewKind.AUDIO
        mime.startsWith("text/") || name.endsWith(".log", true) || name.endsWith(".md", true) || name.endsWith(".srt", true) || name.endsWith(".ass", true) -> PreviewKind.TEXT
        else -> PreviewKind.OTHER
    }
}

@Composable
private fun PreviewContent(
    uriStr: String,
    name: String,
    headers: Map<String, String>,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val kind = remember(name, uriStr) { kindOf(name) }
    val isRemote = uriStr.startsWith("http://") || uriStr.startsWith("https://")

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = tr("返回", "Back"))
                }
                Text(
                    text = name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { openExternally(context, uriStr, name) }) {
                    Icon(Icons.Outlined.OpenInNew, contentDescription = tr("用其它应用打开", "Open with another app"))
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                when (kind) {
                    PreviewKind.IMAGE -> ImagePreview(context, uriStr, headers)
                    PreviewKind.VIDEO -> VideoPreview(context, uriStr, headers)
                    PreviewKind.AUDIO -> AudioPreview(context, uriStr, headers, name)
                    PreviewKind.TEXT -> TextPreview(context, uriStr, headers)
                    PreviewKind.OTHER -> NotPreviewable(name) { openExternally(context, uriStr, name) }
                }
            }
        }
    }
}

private fun openExternally(context: Context, uriStr: String, name: String) {
    runCatching {
        val uri = if (uriStr.startsWith("http")) Uri.parse(uriStr) else Uri.parse(uriStr)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, PublicStore.mimeOf(name))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(i)
    }
}

// ---------------------------------------------------------------------------- 图片

private fun loadImageBytes(context: Context, uriStr: String, headers: Map<String, String>): ByteArray? {
    return runCatching {
        if (uriStr.startsWith("http://") || uriStr.startsWith("https://")) {
            val b = Request.Builder().url(uriStr)
            headers.forEach { (k, v) -> b.header(k, v) }
            if (!headers.keys.any { it.equals("User-Agent", true) }) b.header("User-Agent", "Mozilla/5.0")
            val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
            client.newCall(b.build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.bytes()
            }
        } else {
            val uri = if (uriStr.startsWith("content://")) Uri.parse(uriStr) else Uri.parse("file://" + uriStr.removePrefix("file://"))
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }
    }.getOrNull()
}

@Composable
private fun ImagePreview(context: Context, uriStr: String, headers: Map<String, String>) {
    var bytes by remember(uriStr) { mutableStateOf<ByteArray?>(null) }
    var bitmap by remember(uriStr) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(uriStr) { mutableStateOf(false) }
    var loading by remember(uriStr) { mutableStateOf(true) }

    LaunchedEffect(uriStr) {
        loading = true
        failed = false
        val data = withContext(Dispatchers.IO) { loadImageBytes(context, uriStr, headers) }
        bytes = data
        if (data == null) {
            failed = true
            loading = false
            return@LaunchedEffect
        }
        val bmp = withContext(Dispatchers.IO) {
            runCatching {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(data, 0, data.size, opts)
                var sample = 1
                val maxSide = maxOf(opts.outWidth, opts.outHeight)
                while (maxSide / sample > 4096) sample *= 2
                BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample })
            }.getOrNull()
        }
        bitmap = bmp
        failed = bmp == null
        loading = false
    }

    when {
        loading -> CircularProgressIndicator()
        failed || bitmap == null -> Text(tr("图片加载失败", "Failed to load image"), color = MaterialTheme.colorScheme.onSurfaceVariant)
        else -> {
            var scale by remember { mutableFloatStateOf(1f) }
            var offsetX by remember { mutableFloatStateOf(0f) }
            var offsetY by remember { mutableFloatStateOf(0f) }
            val transformState = rememberTransformableState { zoomChange, panChange, _ ->
                scale = (scale * zoomChange).coerceIn(1f, 6f)
                if (scale > 1f) {
                    offsetX += panChange.x
                    offsetY += panChange.y
                } else {
                    offsetX = 0f
                    offsetY = 0f
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .transformable(transformState),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = bitmap!!.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offsetX
                            translationY = offsetY
                        },
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------- 视频

@Composable
private fun VideoPreview(context: Context, uriStr: String, headers: Map<String, String>) {
    var error by remember(uriStr) { mutableStateOf<String?>(null) }
    val uri = remember(uriStr) { Uri.parse(uriStr) }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        if (error != null) {
            Text(tr("视频播放失败：$error", "Video playback failed: $error"), color = Color.White)
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    VideoView(ctx).apply {
                        val controller = MediaController(ctx).apply { setAnchorView(this@apply) }
                        setMediaController(controller)
                        setOnErrorListener { _, what, extra ->
                            error = g("错误码 $what/$extra", "Error code $what/$extra")
                            true
                        }
                        runCatching {
                            if (headers.isNotEmpty()) setVideoURI(uri, headers) else setVideoURI(uri)
                            start()
                        }.onFailure { error = it.message ?: g("无法播放", "Unable to play") }
                    }
                },
            )
        }
    }
}

// ---------------------------------------------------------------------------- 音频

private fun fmtTime(ms: Int): String {
    if (ms <= 0) return "00:00"
    val total = ms / 1000
    return String.format(Locale.US, "%02d:%02d", total / 60, total % 60)
}

@Composable
private fun AudioPreview(context: Context, uriStr: String, headers: Map<String, String>, name: String) {
    var prepared by remember(uriStr) { mutableStateOf(false) }
    var playing by remember(uriStr) { mutableStateOf(false) }
    var duration by remember(uriStr) { mutableIntStateOf(0) }
    var position by remember(uriStr) { mutableIntStateOf(0) }
    var error by remember(uriStr) { mutableStateOf<String?>(null) }
    var dragging by remember(uriStr) { mutableStateOf(false) }
    var mp by remember(uriStr) { mutableStateOf<MediaPlayer?>(null) }

    DisposableEffect(uriStr) {
        val player = MediaPlayer()
        mp = player
        runCatching {
            val uri = Uri.parse(uriStr)
            if (uriStr.startsWith("http")) {
                if (headers.isNotEmpty()) player.setDataSource(context, uri, headers) else player.setDataSource(context, uri)
            } else {
                player.setDataSource(context, uri)
            }
            player.setOnPreparedListener {
                prepared = true
                duration = it.duration.coerceAtLeast(0)
            }
            player.setOnCompletionListener { playing = false }
            player.setOnErrorListener { _, what, extra ->
                error = g("错误码 $what/$extra", "Error code $what/$extra")
                true
            }
            player.prepareAsync()
        }.onFailure { error = it.message ?: g("无法播放", "Unable to play") }
        onDispose {
            runCatching { player.stop() }
            runCatching { player.release() }
            mp = null
        }
    }

    LaunchedEffect(playing, prepared) {
        while (playing) {
            mp?.let { p -> if (!dragging) position = runCatching { p.currentPosition }.getOrDefault(0) }
            delay(300)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Box(
            modifier = Modifier
                .size(120.dp)
                .background(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.shapes.extraLarge),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.PlayArrow,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(56.dp),
            )
        }
        Text(
            name,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (error != null) {
            Text(tr("音频播放失败：$error", "Audio playback failed: $error"), color = MaterialTheme.colorScheme.error)
        }
        Slider(
            value = position.toFloat().coerceIn(0f, maxOf(1f, duration.toFloat())),
            onValueChange = {
                dragging = true
                position = it.toInt()
            },
            onValueChangeFinished = {
                dragging = false
                runCatching { mp?.seekTo(position) }
            },
            valueRange = 0f..maxOf(1f, duration.toFloat()),
            enabled = prepared,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(fmtTime(position), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(fmtTime(duration), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        FilledIconButton(
            onClick = {
                val p = mp ?: return@FilledIconButton
                if (!prepared) return@FilledIconButton
                if (playing) {
                    runCatching { p.pause() }
                    playing = false
                } else {
                    runCatching { p.start() }
                    playing = true
                }
            },
            modifier = Modifier.size(64.dp),
            enabled = prepared,
        ) {
            Icon(
                if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = if (playing) tr("暂停", "Pause") else tr("播放", "Play"),
                modifier = Modifier.size(32.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
    }
}

// ---------------------------------------------------------------------------- 文本

@Composable
private fun TextPreview(context: Context, uriStr: String, headers: Map<String, String>) {
    var text by remember(uriStr) { mutableStateOf<String?>(null) }
    var failed by remember(uriStr) { mutableStateOf(false) }

    LaunchedEffect(uriStr) {
        val t = withContext(Dispatchers.IO) {
            runCatching {
                val maxBytes = 256 * 1024
                val bytes = if (uriStr.startsWith("http")) {
                    val b = Request.Builder().url(uriStr)
                    headers.forEach { (k, v) -> b.header(k, v) }
                    val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
                    client.newCall(b.build()).execute().use { resp ->
                        if (!resp.isSuccessful) return@runCatching null
                        resp.body?.byteStream()?.let { input ->
                            val buf = ByteArray(maxBytes)
                            var n = 0
                            while (n < maxBytes) {
                                val r = input.read(buf, n, maxBytes - n)
                                if (r < 0) break
                                n += r
                            }
                            buf.copyOf(n)
                        }
                    }
                } else {
                    val uri = Uri.parse(if (uriStr.startsWith("content://")) uriStr else "file://" + uriStr.removePrefix("file://"))
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val buf = ByteArray(maxBytes)
                        var n = 0
                        while (n < maxBytes) {
                            val r = input.read(buf, n, maxBytes - n)
                            if (r < 0) break
                            n += r
                        }
                        buf.copyOf(n)
                    }
                } ?: return@runCatching null
                String(bytes, Charsets.UTF_8)
            }.getOrNull()
        }
        text = t
        failed = t == null
    }

    when {
        failed -> Text(tr("文本加载失败", "Failed to load text"), color = MaterialTheme.colorScheme.onSurfaceVariant)
        text == null -> CircularProgressIndicator()
        else -> Box(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            SelectionContainer {
                Text(
                    text = text!!,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun NotPreviewable(name: String, onOpen: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(tr("暂不支持预览此类型的文件", "Preview is not supported for this file type"), style = MaterialTheme.typography.titleMedium)
        Text(name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}