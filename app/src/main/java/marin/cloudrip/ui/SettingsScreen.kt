package marin.cloudrip.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import marin.cloudrip.core.UpdateChecker
import marin.cloudrip.download.DownloadEngine

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen() {
    var threads by remember { mutableIntStateOf(DownloadEngine.threadsPerTask) }
    var concurrent by remember { mutableIntStateOf(DownloadEngine.maxConcurrent) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val versionName = remember { UpdateChecker.currentVersion(context) }
    var repo by remember { mutableStateOf(UpdateChecker.repo(context)) }
    var autoCheck by remember { mutableStateOf(UpdateChecker.autoCheck(context)) }
    var checking by remember { mutableStateOf(false) }
    var editRepo by remember { mutableStateOf(false) }

    // 手动检查的结果：成功 → 弹更新弹窗或提示已是最新；失败 → 弹错误
    var foundRelease by remember { mutableStateOf<UpdateChecker.Release?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    fun runCheck() {
        if (checking) return
        checking = true
        message = null
        scope.launch {
            val res = UpdateChecker.fetchLatest(repo)
            checking = false
            res.onSuccess { rel ->
                if (UpdateChecker.isNewer(rel.tag, versionName)) {
                    foundRelease = rel
                } else {
                    message = "当前已是最新版本（v$versionName）\n最新 Release：${rel.tag}"
                }
            }.onFailure { e ->
                message = "检查更新失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PageTitle("设置")

        SectionLabel("下载")
        SettingCard {
            Text("单任务分片并发数", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(4, 8, 12, 16).forEach { n ->
                    FilterChip(
                        selected = threads == n,
                        onClick = {
                            threads = n
                            DownloadEngine.threadsPerTask = n
                        },
                        label = { Text("$n") },
                        shape = MaterialTheme.shapes.small,
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                    )
                }
            }
            Text(
                "只影响之后新建的任务；当前 $threads 线程",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )

            Text("同时下载的任务数", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1, 2, 3, 5).forEach { n ->
                    FilterChip(
                        selected = concurrent == n,
                        onClick = {
                            concurrent = n
                            DownloadEngine.maxConcurrent = n
                        },
                        label = { Text("$n") },
                        shape = MaterialTheme.shapes.small,
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                    )
                }
            }
            Text(
                "超出数量的任务排队等待；当前 $concurrent 个",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionLabel("更新")
        SettingCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "检查更新",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "当前版本 v$versionName · 通过 GitHub Release 检测",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilledTonalButton(
                    onClick = { runCheck() },
                    shape = MaterialTheme.shapes.large,
                ) {
                    Text(if (checking) "检查中…" else "检查更新")
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("打开软件时自动检查", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "发现新版本时弹窗提示，可选择「稍后」跳过该版本",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = autoCheck,
                    onCheckedChange = {
                        autoCheck = it
                        UpdateChecker.setAutoCheck(context, it)
                    },
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { editRepo = true }
                    .padding(vertical = 2.dp),
            ) {
                Text("更新仓库（GitHub owner/repo）", style = MaterialTheme.typography.titleSmall)
                Text(
                    repo,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    "默认指向参考项目仓库，点击可改成你自己的仓库；仓库发布带 .apk 的 Release 即可推送更新。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionLabel("关于")
        SettingCard {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text("CloudRip", style = MaterialTheme.typography.titleMedium)
                Text(
                    "v$versionName · 原创实现 · marin.cloudrip",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
            Column(modifier = Modifier.fillMaxWidth()) {
                Text("保存目录", style = MaterialTheme.typography.titleSmall)
                Text(
                    DownloadEngine.saveDirPath(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "文件保存在应用专属目录，不需要存储权限；卸载应用时会被系统一并删除，重要文件请自行导出。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    // ---- 修改更新仓库弹窗
    if (editRepo) {
        var text by remember {
            mutableStateOf(
                UpdateChecker.repo(context).let { if (it == UpdateChecker.DEFAULT_REPO) "" else it }
            )
        }
        AlertDialog(
            onDismissRequest = { editRepo = false },
            title = { Text("设置更新仓库") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "填写 GitHub 的 owner/repo，也可以直接粘贴 https://github.com/owner/repo 地址。留空则恢复默认（${UpdateChecker.DEFAULT_REPO}）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("owner/repo") },
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val clean = UpdateChecker.normalizeRepo(text)
                    val finalRepo = clean.ifEmpty { UpdateChecker.DEFAULT_REPO }
                    UpdateChecker.setRepo(context, finalRepo)
                    repo = UpdateChecker.repo(context)
                    editRepo = false
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editRepo = false }) { Text("取消") }
            },
        )
    }

    // ---- 手动检查发现新版本
    foundRelease?.let { rel ->
        UpdateDialog(
            release = rel,
            currentVersion = versionName,
            onDismiss = { foundRelease = null },
            dismissText = "关闭",
        )
    }

    // ---- 已是最新 / 检查失败提示
    message?.let { msg ->
        AlertDialog(
            onDismissRequest = { message = null },
            title = { Text("检查更新") },
            text = { Text(msg, style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(onClick = { message = null }) { Text("知道了") }
            },
        )
    }
}