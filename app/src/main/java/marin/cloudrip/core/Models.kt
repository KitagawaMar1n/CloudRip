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
    /** 自动分组：同一批（如一次「下载选中」多个文件）共用一个 groupId / groupName；空串表示不分组 */
    val groupId: String = "",
    val groupName: String = "",
    /** true = m3u8(HLS) 分片下载任务 */
    val hls: Boolean = false,
    /** 非空 = DASH 双流任务：视频下完之后再下这条音频流，并用 MediaMuxer 合成 mp4 */
    val mergeAudioUrl: String = "",
    /** 非空 = 磁力/BT 任务在 Gopeed 内核里的任务 ID（暂停/续传/查询进度/删除都靠它） */
    val engineId: String = "",
    /** true = 磁力 / BT 任务，由 Gopeed 内核执行（不是 Range 分片下载） */
    val magnet: Boolean = false,
    /** 非空 = 光鸭受限分享转存出的临时目录 id，下载完成后自动删除 */
    val cleanupFid: String = "",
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
    ILANZOU("蓝奏优享"),
    GUANGYA("光鸭云盘"),
    DOUYIN("抖音"),
    KUAISHOU("快手"),
    XHS("小红书"),
    WEIBO("微博"),
    ACFUN("AcFun"),
    WECHAT("微信公众号"),
    PIXIV("Pixiv"),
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
        /** true = 这是一个 m3u8(HLS) 播放列表，由下载引擎按分片拉取并合并 */
        val hls: Boolean = false,
        /** 非空 = DASH 音视频分轨：先下 url（视频轨）再下 audioUrl（音频轨），下载完成后在应用内合轨成 mp4 */
        val audioUrl: String? = null,
        /** true = 磁力链接（magnet:），由 Gopeed 内核执行；url 就是磁力链接本身 */
        val magnet: Boolean = false,
        /** 非空 = 光鸭受限分享转存产生的临时目录 id，下载完成后自动删除 */
        val cleanupFid: String = "",
        /** 非空 = 解析到的画质/清晰度文案（如 B 站「4K」「1080P60」），界面上展示 */
        val quality: String = "",
        /** 非空 = 可选清晰度列表（如 B 站 DASH 多档），结果卡上显示选择条，点击即可切换当前下载源 */
        val qualities: List<QualityOption> = emptyList(),
    ) : ParseResult

    /** 同一视频的可选清晰度（B 站 DASH 等）：切换到该档只替换 url/audioUrl/quality */
    data class QualityOption(
        val label: String,
        val url: String,
        val audioUrl: String? = null,
        val size: Long = -1L,
    )

    /** 多文件结果（如小红书图文笔记的图片列表），界面以两列网格展示，可单张下载或全部打包为一组 */
    data class Images(
        val title: String,
        val items: List<Ready>,
        val platform: Platform = Platform.XHS,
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