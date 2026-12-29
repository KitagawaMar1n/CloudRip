package marin.cloudrip.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import marin.cloudrip.core.UpdateChecker

/** 用系统浏览器打开链接 */
fun openInBrowser(context: Context, url: String) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}

/**
 * 「发现新版本」弹窗：标题 = Release 名 / tag，正文 = 更新说明（截断），
 * 确认按钮用浏览器打开 APK 资产（没有 apk 资产就打开 Release 页面）。
 */
@Composable
fun UpdateDialog(
    release: UpdateChecker.Release,
    currentVersion: String,
    onDismiss: () -> Unit,
    dismissText: String = g("稍后", "Later"),
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val target = release.apkUrl ?: release.pageUrl
    val notes = release.notes.trim().let { if (it.length > 700) it.take(700) + "…" else it }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("发现新版本 ${release.tag}", "New version ${release.tag}")) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = tr("当前版本 v$currentVersion → 最新版本 ${release.tag}", "Current v$currentVersion → Latest ${release.tag}"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (release.name.isNotBlank() && release.name != release.tag) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = release.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (notes.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = notes,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                openInBrowser(context, target)
                onDismiss()
            }) { Text(tr("去下载", "Download")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(dismissText) }
        },
    )
}
