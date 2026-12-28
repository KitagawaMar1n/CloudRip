package marin.cloudrip.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import marin.cloudrip.core.LinkDetector
import marin.cloudrip.core.ParseResult
import marin.cloudrip.core.Parser
import marin.cloudrip.core.Platform
import marin.cloudrip.download.DownloadEngine
import marin.cloudrip.util.formatSize

@Composable
fun ResolveScreen(sharedText: MutableStateFlow<String?>, loginVersion: Int, onLogin: (Platform) -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    val shared by sharedText.collectAsState()
    LaunchedEffect(shared) {
        val s = shared
        if (!s.isNullOrBlank()) {
            input = s
            sharedText.value = null
        }
    }

    val detected = remember(input) { LinkDetector.detect(input) }
    val passcode = remember(input) { LinkDetector.extractPasscode(input) }
    var parsing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ParseResult?>(null) }
    var hint by remember { mutableStateOf<String?>(null) }
    var openedShare by remember { mutableStateOf<ParseResult.Share?>(null) }
    val scope = rememberCoroutineScope()

    val currentShare = openedShare
    if (currentShare != null) {
        ShareBrowserScreen(currentShare, loginVersion = loginVersion, onLogin = onLogin, onBack = { openedShare = null })
        return
    }

    val validDetected = detected.platform != Platform.EMPTY &&
        detected.platform != Platform.UNKNOWN && detected.url != null
    val canParse = !parsing && validDetected

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(top = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        PageTitle("解析", "粘贴分享链接，一键解析分享内容")

        OutlinedTextField(
            value = input,
            onValueChange = {
                input = it
                result = null
                hint = null
            },
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            placeholder = { Text("例如：\nhttps://pan.quark.cn/s/xxxx 或分享文案") },
            leadingIcon = { Icon(Icons.Outlined.Link, contentDescription = null) },
            minLines = 3,
            maxLines = 6,
        )

        // 识别到的平台 / 提取码，弹簧弹出
        AnimatedVisibility(
            visible = validDetected,
            enter = fadeIn(tween(150)) + scaleIn(bouncySpring(), initialScale = 0.7f) + slideInVertically(bouncySpring()) { -it / 3 },
            exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.9f),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Chip("识别为：${detected.platform.label}", MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                if (passcode != null) {
                    Chip("提取码 $passcode", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer)
                }
            }
        }

        PillButton(
            text = "开始解析",
            loadingText = "解析中…",
            loading = parsing,
            enabled = canParse,
            onClick = {
                parsing = true
                result = null
                hint = null
                scope.launch {
                    result = Parser.parse(input)
                    parsing = false
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )

        // 结果卡片：弹性放大淡入
        AnimatedContent(
            targetState = result,
            transitionSpec = {
                (fadeIn(tween(180)) + scaleIn(bouncySpring(), initialScale = 0.88f) + slideInVertically(bouncySpring()) { it / 6 })
                    .togetherWith(fadeOut(tween(120)) + scaleOut(tween(140), targetScale = 0.96f))
            },
            contentKey = { it?.let { r -> r::class } },
            label = "parseResult",
        ) { r ->
            when (r) {
                is ParseResult.Ready -> ReadyCard(r) {
                    hint = "已加入下载列表，已开始下载"
                }
                is ParseResult.Share -> ShareCard(r) { openedShare = r }
                is ParseResult.Unsupported -> MessageCard(r.message, isError = true)
                is ParseResult.Error -> MessageCard("解析失败：${r.message}", isError = true)
                null -> Spacer(Modifier.size(0.dp))
            }
        }

        AnimatedVisibility(visible = hint != null, enter = fadeIn(tween(160)) + slideInVertically(bouncySpring()) { -it / 2 }) {
            Text(
                hint.orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun Chip(text: String, container: androidx.compose.ui.graphics.Color, content: androidx.compose.ui.graphics.Color) {
    Surface(shape = CircleShape, color = container) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            color = content,
        )
    }
}

@Composable
private fun MessageCard(text: String, isError: Boolean) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isError) {
                Icon(
                    Icons.Outlined.ErrorOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(end = 10.dp),
                )
            }
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun ShareCard(r: ParseResult.Share, onOpen: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.Cloud,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        r.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${r.platform.label} · 根目录共 ${r.total} 项",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (r.files.isNotEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (f in r.files.take(3)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    if (f.isDir) Icons.Outlined.Folder else Icons.Outlined.Description,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    f.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (r.total > 3) {
                            Text(
                                "还有 ${r.total - 3} 项…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            PillButton("打开文件列表", onClick = onOpen, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun ReadyCard(r: ParseResult.Ready, onDownload: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.secondaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Outlined.Description,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        r.fileName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        buildString {
                            append(formatSize(r.size))
                            append(" · ")
                            append(if (r.supportsRange) "支持分片并发 / 断点续传" else "不支持 Range，单线程下载")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            PillButton(
                "开始下载",
                onClick = {
                    DownloadEngine.enqueue(r)
                    onDownload()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}