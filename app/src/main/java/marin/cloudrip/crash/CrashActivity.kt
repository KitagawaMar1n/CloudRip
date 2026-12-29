package marin.cloudrip.crash

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import marin.cloudrip.core.LangPrefs
import marin.cloudrip.ui.CloudRipTheme
import marin.cloudrip.ui.g
import marin.cloudrip.ui.tr
import marin.cloudrip.ui.PillButton
import java.io.File

/** 崩溃展示页：显示堆栈，可复制 / 分享给开发者，或直接关闭重启应用 */
class CrashActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        LangPrefs.init(applicationContext)
        val text = runCatching {
            File(intent.getStringExtra("path") ?: "").readText()
        }.getOrDefault(g("未能读取崩溃日志", "Unable to read crash log"))
        setContent {
            CloudRipTheme {
                val ctx = LocalContext.current
                val report = remember { text }
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 20.dp, vertical = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            g("应用遇到问题已崩溃", "The app crashed"),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            g("下面是崩溃日志，可以复制或分享给开发者定位问题。", "Below is the crash log; copy or share it with the developer to help diagnose the issue."),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                        ) {
                            Text(
                                report,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = {
                                val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                                cm?.setPrimaryClip(android.content.ClipData.newPlainText("crash", report))
                                Toast.makeText(ctx, g("已复制崩溃日志", "Crash log copied"), Toast.LENGTH_SHORT).show()
                            }) { Text(g("复制日志", "Copy log")) }
                            TextButton(onClick = {
                                runCatching {
                                    ctx.startActivity(
                                        Intent.createChooser(
                                            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report),
                                            g("分享崩溃日志", "Share crash log"),
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }) { Text(g("分享", "Share")) }
                        }
                        PillButton(g("关闭应用", "Close app"), onClick = { finishAffinity() }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(4.dp))
                    }
                }
            }
        }
    }
}