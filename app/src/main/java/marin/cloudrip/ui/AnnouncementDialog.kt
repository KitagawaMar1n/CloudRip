package marin.cloudrip.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** 公告弹窗（MainActivity 自动弹窗与设置页手动查看共用） */
@Composable
fun AnnouncementDialog(text: String, onClose: () -> Unit) {
    val lines = text.lines()
    val hasTitle = lines.firstOrNull { it.startsWith("#") } != null
    val title = lines.firstOrNull { it.startsWith("#") }?.trimStart('#', ' ')?.trim().orEmpty()
        .ifBlank { tr("公告", "Announcement") }
    val body = if (hasTitle) lines.drop(1).joinToString("\n").trim() else text
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(body, style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = {
            TextButton(onClick = onClose) { Text(tr("知道了", "Got it")) }
        },
    )
}
