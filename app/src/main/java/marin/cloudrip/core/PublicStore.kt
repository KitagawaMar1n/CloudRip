package marin.cloudrip.core

import marin.cloudrip.ui.g

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File

/**
 * 公共下载目录导出 + 「打开 / 分享」：
 * - Android 10+ 用 MediaStore 写入公共「Download/CloudRip」，不需要存储权限，系统文件管理器可见；
 * - Android 9- 直接写公共 Download/CloudRip（需要 WRITE_EXTERNAL_STORAGE，引导页已处理），
 *   再通过 FileProvider 暴露 content:// 供其它应用读取；
 * - 导出失败时返回 null，调用方保留应用私有目录里的文件作为兜底。
 */
object PublicStore {

    const val SUBDIR = "CloudRip"
    private const val PREFS = "cloudrip_settings"
    private const val KEY_TREE = "save_tree_uri"

    // ------------------------------------------------------------------ 自定义保存目录（SAF）

    fun saveTreeUri(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TREE, null)?.takeIf { it.isNotBlank() }

    fun setSaveTreeUri(ctx: Context, uri: String?) {
        val ed = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (uri.isNullOrBlank()) ed.remove(KEY_TREE) else ed.putString(KEY_TREE, uri)
        ed.apply()
    }

    /** 给设置页展示的保存位置文案 */
    fun saveLocationLabel(ctx: Context): String {
        val tree = saveTreeUri(ctx) ?: return g("下载/CloudRip（默认）", "Download/CloudRip (default)")
        val name = runCatching {
            val t = Uri.parse(tree)
            val docId = DocumentsContract.getTreeDocumentId(t)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(t, docId)
            ctx.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        return g("自定义：", "Custom: ") + (name ?: tree)
    }

    /** 写入用户选择的 SAF 目录树；失败（权限被收回 / 空间不足等）返回 null，由调用方回退默认目录 */
    private fun writeToTree(
        ctx: Context,
        treeUri: String,
        displayName: String,
        mime: String,
        write: (java.io.OutputStream) -> Unit,
    ): String? {
        return runCatching {
            val resolver = ctx.contentResolver
            val tree = Uri.parse(treeUri)
            val parentId = DocumentsContract.getTreeDocumentId(tree)
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
            val base = displayName.substringBeforeLast('.', displayName)
            val ext = if (displayName.contains('.')) "." + displayName.substringAfterLast('.') else ""
            for (i in 0 until 30) {
                val cand = if (i == 0) displayName else "$base ($i)$ext"
                try {
                    val doc = DocumentsContract.createDocument(resolver, parent, mime, cand) ?: continue
                    val ok = runCatching {
                        val out = resolver.openOutputStream(doc, "w") ?: return@runCatching false
                        out.use { o -> write(o) }
                        true
                    }.getOrDefault(false)
                    if (ok) return@runCatching doc.toString()
                    runCatching { DocumentsContract.deleteDocument(resolver, doc) }
                } catch (e: Exception) {
                    // 同名冲突 → 换下一个名字重试；其它异常直接放弃回退默认目录
                    if (!(e.message?.contains("exist", true) == true || e.javaClass.simpleName.contains("Exists"))) return@runCatching null
                }
            }
            null
        }.getOrNull()
    }

    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "flv" -> "video/x-flv"
            "ts" -> "video/mp2t"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "aac" -> "audio/aac"
            "ogg" -> "audio/ogg"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "txt" -> "text/plain"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "7z" -> "application/x-7z-compressed"
            "rar" -> "application/vnd.rar"
            "apk" -> "application/vnd.android.package-archive"
            "json" -> "application/json"
            else -> "application/octet-stream"
        }
    }

    private fun authority(ctx: Context): String = ctx.packageName + ".fileprovider"

    /** 导出完成后返回可长期读取的 content:// 字符串；失败返回 null */
    fun exportToDownloads(ctx: Context, src: File, displayName: String): String? {
        val mime = mimeOf(displayName)
        // 1) 用户自定义了保存目录（SAF）时优先写那里
        saveTreeUri(ctx)?.let { tree ->
            writeToTree(ctx, tree, displayName, mime) { out ->
                src.inputStream().use { it.copyTo(out, 128 * 1024) }
            }?.let { return it }
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = ctx.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + SUBDIR)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                var ok = false
                try {
                    val out = resolver.openOutputStream(uri) ?: return null
                    out.use { o -> src.inputStream().use { i -> i.copyTo(o, 128 * 1024) } }
                    val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                    resolver.update(uri, done, null, null)
                    ok = true
                    uri.toString()
                } finally {
                    if (!ok) runCatching { resolver.delete(uri, null, null) }
                }
            } else {
                @Suppress("DEPRECATION")
                val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val dir = File(base, SUBDIR).apply { mkdirs() }
                if (!dir.isDirectory || !dir.canWrite()) return null
                val dest = uniqueFile(dir, displayName)
                src.copyTo(dest, overwrite = true)
                FileProvider.getUriForFile(ctx, authority(ctx), dest).toString()
            }
        }.getOrNull()
    }

    /**
     * 把整个文件夹导出到公共下载目录（磁力多文件种子用）：保留子目录结构。
     * @return 成功导出的文件数（0 = 失败）
     */
    fun exportFolderToDownloads(ctx: Context, folder: File, displayName: String): Int {
        if (!folder.isDirectory) return 0
        val baseName = displayName.ifBlank { folder.name }
        val files = folder.walkTopDown().filter { it.isFile }.toList()
        if (files.isEmpty()) return 0
        // 1) 用户自定义了保存目录（SAF）时按目录层级写过去
        saveTreeUri(ctx)?.let { tree ->
            val n = runCatching { exportFolderToTree(ctx, tree, baseName, folder, files) }.getOrDefault(0)
            if (n > 0) return n
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = ctx.contentResolver
                var ok = 0
                for (f in files) {
                    val rel = f.relativeTo(folder).path.replace(File.separatorChar, '/')
                    val sub = rel.substringBeforeLast('/', "")
                    val relativePath = Environment.DIRECTORY_DOWNLOADS + "/" + SUBDIR + "/" + baseName +
                        (if (sub.isEmpty()) "" else "/" + sub)
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, f.name)
                        put(MediaStore.Downloads.MIME_TYPE, mimeOf(f.name))
                        put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: continue
                    try {
                        val out = resolver.openOutputStream(uri) ?: continue
                        out.use { o -> f.inputStream().use { i -> i.copyTo(o, 128 * 1024) } }
                        resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                        ok++
                    } catch (e: Exception) {
                        runCatching { resolver.delete(uri, null, null) }
                    }
                }
                ok
            } else {
                @Suppress("DEPRECATION")
                val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val dest = File(File(base, SUBDIR), baseName)
                folder.copyRecursively(dest, overwrite = true)
                files.size
            }
        }.getOrDefault(0)
    }

    private fun findTreeChild(ctx: Context, tree: Uri, parent: Uri, name: String, wantDir: Boolean): Uri? {
        val resolver = ctx.contentResolver
        val parentId = runCatching { DocumentsContract.getDocumentId(parent) }.getOrNull() ?: return null
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        resolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val n = c.getString(1)
                val mime = c.getString(2)
                if (n == name && (mime == DocumentsContract.Document.MIME_TYPE_DIR) == wantDir) {
                    return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                }
            }
        }
        return null
    }

    private fun exportFolderToTree(
        ctx: Context,
        treeUri: String,
        baseName: String,
        folder: File,
        files: List<File>,
    ): Int {
        val resolver = ctx.contentResolver
        val tree = Uri.parse(treeUri)
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val rootDoc = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
        fun ensureDir(parent: Uri, name: String): Uri? {
            findTreeChild(ctx, tree, parent, name, wantDir = true)?.let { return it }
            return runCatching {
                DocumentsContract.createDocument(resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name)
            }.getOrNull()
        }
        val baseDir = ensureDir(rootDoc, baseName) ?: return 0
        var ok = 0
        for (f in files) {
            val rel = f.relativeTo(folder).path.replace(File.separatorChar, '/')
            val segs = rel.substringBeforeLast('/', "").split('/').filter { it.isNotEmpty() }
            var dir = baseDir
            var failed = false
            for (seg in segs) {
                val next = ensureDir(dir, seg)
                if (next == null) {
                    failed = true
                    break
                }
                dir = next
            }
            if (failed) continue
            runCatching {
                val doc = DocumentsContract.createDocument(resolver, dir, mimeOf(f.name), f.name) ?: return@runCatching
                val out = resolver.openOutputStream(doc, "w") ?: return@runCatching
                out.use { o -> f.inputStream().use { it.copyTo(o, 128 * 1024) } }
                ok++
            }
        }
        return ok
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var i = 1
        while (i < 5000) {
            f = File(dir, "$base ($i)$ext")
            if (!f.exists()) return f
            i++
        }
        return File(dir, "$base-${System.currentTimeMillis()}$ext")
    }

    /** 根据 savedPath（content:// 或绝对路径）解析出可授权给其它应用的 Uri */
    fun uriOf(ctx: Context, savedPath: String): Uri? {
        if (savedPath.startsWith("content://")) return Uri.parse(savedPath)
        val path = if (savedPath.startsWith("file://")) Uri.parse(savedPath).path else savedPath
        if (path.isNullOrBlank()) return null
        return runCatching { FileProvider.getUriForFile(ctx, authority(ctx), File(path)) }.getOrNull()
    }

    fun openFile(ctx: Context, savedPath: String, name: String): Boolean {
        val uri = uriOf(ctx, savedPath) ?: return false
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mimeOf(name))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { ctx.startActivity(intent) }.isSuccess
    }

    fun shareFile(ctx: Context, savedPath: String, name: String): Boolean {
        val uri = uriOf(ctx, savedPath) ?: return false
        val intent = Intent(Intent.ACTION_SEND)
            .setType(mimeOf(name))
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { ctx.startActivity(intent) }.isSuccess
    }

    /** 把字节流写入公共 Download/CloudRip（认证备份文件等用），返回 content uri 字符串 */
    fun saveBytesToDownloads(ctx: Context, displayName: String, mime: String, bytes: ByteArray): String? {
        saveTreeUri(ctx)?.let { tree ->
            writeToTree(ctx, tree, displayName, mime) { it.write(bytes) }?.let { return it }
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = ctx.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + SUBDIR)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                var ok = false
                try {
                    resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return null
                    resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                    ok = true
                    uri.toString()
                } finally {
                    if (!ok) runCatching { resolver.delete(uri, null, null) }
                }
            } else {
                @Suppress("DEPRECATION")
                val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val dir = File(base, SUBDIR).apply { mkdirs() }
                if (!dir.isDirectory || !dir.canWrite()) return null
                val f = uniqueFile(dir, displayName)
                f.writeBytes(bytes)
                FileProvider.getUriForFile(ctx, authority(ctx), f).toString()
            }
        }.getOrNull()
    }
}