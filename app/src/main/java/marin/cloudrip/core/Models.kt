package marin.cloudrip.core

/** 下载任务状态 */
enum class TaskStatus { QUEUED, RUNNING, PAUSED, DONE, FAILED }

/** 一个分片：闭区间 [start, endInclusive]，done = 该分片已下载字节数 */
data class Segment(
    val start: Long,
    val endInclusive: Long,
    val done: Long = 0L,
) {
    val length: Long get() = endInclusive - start + 1
}

/** 下载任务（不可变快照，进度刷新时整体 copy） */
data class DownloadTask(
    val id: String,
    val url: String,
    val fileName: String,
    /** 总字节数，-1 表示未知 */
    val totalBytes: Long,
    val supportsRange: Boolean,
    val headers: Map<String, String> = emptyMap(),
    val status: TaskStatus = TaskStatus.QUEUED,
    val downloaded: Long = 0L,
    /** 实时速度（字节/秒），仅运行中有值 */
    val speed: Long = 0L,
    val segments: List<Segment> = emptyList(),
    val error: String? = null,
    val savedPath: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
) {
    /** 0f~1f；-1f 表示总大小未知，界面上显示不确定进度条 */
    val progress: Float
        get() = if (totalBytes > 0L) (downloaded.toFloat() / totalBytes).coerceIn(0f, 1f) else -1f
}

/** 链接识别结果 */
data class DetectedLink(
    val platform: Platform,
    /** 从输入文本里抽出来的 URL（可能为 null，如纯提取码） */
    val url: String?,
    val raw: String,
)

enum class Platform(val label: String) {
    DIRECT("直链"),
    QUARK("夸克网盘"),
    UC("UC 网盘"),
    BAIDU("百度网盘"),
    XUNLEI("迅雷网盘"),
    PAN123("123 云盘"),
    PAN115("115 网盘"),
    C139("139 网盘"),
    LANZOU("蓝奏云"),
    DOUYIN("抖音"),
    KUAISHOU("快手"),
    XHS("小红书"),
    WEIBO("微博"),
    BILIBILI("哔哩哔哩"),
    MAGNET("磁力链接"),
    UNKNOWN("未知链接"),
    EMPTY("空"),
}

/** 网盘分享里的一个条目（文件或文件夹） */
data class PanFile(
    val fid: String,
    val name: String,
    val size: Long,
    val isDir: Boolean,
    val fidToken: String,
)

/** 解析结果 */
sealed interface ParseResult {
    /** 可以直接交给下载引擎的文件 */
    data class Ready(
        val url: String,
        val fileName: String,
        val size: Long,
        val supportsRange: Boolean,
        val headers: Map<String, String> = emptyMap(),
    ) : ParseResult

    /** 网盘分享：拿到文件列表，可继续浏览目录、选中后取直链下载 */
    data class Share(
        val platform: Platform,
        val pwdId: String,
        val passcode: String,
        val stoken: String,
        val title: String,
        val files: List<PanFile>,
        val total: Int,
    ) : ParseResult

    /** 没接入的平台 / 暂不支持 */
    data class Unsupported(val platform: Platform, val message: String) : ParseResult

    data class Error(val message: String) : ParseResult
}