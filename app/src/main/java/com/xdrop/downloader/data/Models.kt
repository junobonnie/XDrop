package com.xdrop.downloader.data

enum class LinkType(val label: String) {
    POST("게시물"),
    USER_MEDIA("유저 미디어"),
    DIRECT_IMAGE("이미지"),
    DIRECT_VIDEO("동영상"),
    DIRECT_GIF("GIF"),
    SHORT_LINK("단축 링크"),
    UNKNOWN("알 수 없음")
}

data class ParsedLink(
    val original: String,
    val normalized: String,
    val type: LinkType,
    val username: String? = null,
    val statusId: String? = null
)

enum class MediaKind(val label: String) {
    IMAGE("사진"),
    VIDEO("동영상"),
    GIF("GIF")
}

enum class SaveTargetMode(val label: String) {
    DEFAULT("기본"),
    FOLDER("폴더")
}

data class VideoVariantOption(
    val url: String,
    val bitrate: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val codec: String = ""
)

data class MediaItem(
    val id: String,
    val url: String,
    val fallbackUrl: String? = null,
    val kind: MediaKind,
    val fileName: String,
    val mimeType: String,
    val username: String,
    val statusId: String? = null,
    val sourceUrl: String,
    val width: Int = 0,
    val height: Int = 0,
    val bitrate: Long = 0,
    val thumbnailUrl: String? = null,
    val caption: String = "",
    val fromUserLink: Boolean = false,
    val videoVariants: List<VideoVariantOption> = emptyList(),
    val uploadedAtMs: Long = 0L
) {
    val qualityLabel: String
        get() = when {
            width > 0 && height > 0 && kind == MediaKind.VIDEO -> {
                val shortSide = minOf(width, height)
                val mbps = if (bitrate > 0) String.format("%.1fMbps", bitrate / 1_000_000.0) else ""
                listOfNotNull("${shortSide}p", mbps.ifBlank { null }).joinToString(" · ")
            }
            width > 0 && height > 0 && kind == MediaKind.GIF && mimeType == "image/gif" -> "${width}×${height} · .gif"
            width > 0 && height > 0 -> "${width}×${height}"
            kind == MediaKind.IMAGE -> "원본"
            kind == MediaKind.GIF && mimeType == "image/gif" -> "GIF"
            kind == MediaKind.GIF -> "GIF · MP4"
            else -> "원본"
        }
}

enum class DownloadStatus(val label: String) {
    QUEUED("대기"),
    RESOLVING("분석 중"),
    DOWNLOADING("받는 중"),
    COMPLETED("완료"),
    SKIPPED("중복"),
    FAILED("실패"),
    CANCELLED("취소")
}

data class DownloadTask(
    val id: String,
    val media: MediaItem,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val progress: Int = 0,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = -1L,
    val savedUri: String? = null,
    val errorMessage: String? = null,
    val needsLogin: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)

data class HistoryEntry(
    val id: String,
    val fileName: String,
    val username: String,
    val kind: MediaKind,
    val qualityLabel: String,
    val savedUri: String,
    val sourceUrl: String,
    val thumbnailUrl: String? = null,
    val sizeBytes: Long = 0L,
    val timestamp: Long = System.currentTimeMillis()
)

data class UserSettings(
    val includeImages: Boolean = true,
    val includeVideos: Boolean = true,
    val includeGifs: Boolean = true,
    val groupByUserFolder: Boolean = true,
    val skipDuplicates: Boolean = true,
    val includeQuotedMedia: Boolean = false,
    val maxConcurrency: Int = 3,
    /** 0 means unlimited (ALL media posts) */
    val maxUserPosts: Int = 0,
    val autoFloatOnHome: Boolean = true,
    val convertGifToGif: Boolean = true,
    val compatVideoCodec: Boolean = true,
    val autoCheckUpdates: Boolean = true,
    val saveTargetMode: SaveTargetMode = SaveTargetMode.DEFAULT,
    val customFolderUri: String = "",
    val customFolderPath: String = "Download/XDrop",
    /** Blank means default routing (Pictures·Movies/XDrop or general folder mode). Supports <@user>. */
    val userPhotoFolderPath: String = "",
    val userVideoFolderPath: String = "",
    val userPhotoFolderUri: String = "",
    val userVideoFolderUri: String = ""
)

data class EngineSnapshot(
    val isRunning: Boolean = false,
    val isScanning: Boolean = false,
    val statusText: String = "",
    val activeDetail: String = "",
    val totalFound: Int = 0,
    val completedCount: Int = 0,
    val skippedCount: Int = 0,
    val failedCount: Int = 0,
    val queuedCount: Int = 0,
    val tasks: List<DownloadTask> = emptyList(),
    val history: List<HistoryEntry> = emptyList()
)
