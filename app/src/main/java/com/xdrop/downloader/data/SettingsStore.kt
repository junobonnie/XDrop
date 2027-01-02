package com.xdrop.downloader.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("xdrop_prefs", Context.MODE_PRIVATE)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<UserSettings> = _settings.asStateFlow()

    private val _history = MutableStateFlow(loadHistory())
    val history: StateFlow<List<HistoryEntry>> = _history.asStateFlow()

    private fun loadSettings(): UserSettings {
        val rawMode = prefs.getString(KEY_SAVE_MODE, SaveTargetMode.DEFAULT.name)
        val migratedFromAlbum = rawMode == "ALBUM"
        val mode = if (migratedFromAlbum) {
            SaveTargetMode.FOLDER
        } else {
            runCatching { SaveTargetMode.valueOf(rawMode ?: SaveTargetMode.DEFAULT.name) }
                .getOrDefault(SaveTargetMode.DEFAULT)
        }
        val storedPath = prefs.getString(KEY_CUSTOM_FOLDER_PATH, "Download/XDrop")
            .orEmpty()
            .ifBlank { "Download/XDrop" }
        val resolvedPath = if (migratedFromAlbum) {
            val oldAlbum = prefs.getString("custom_album_name", "XDrop").orEmpty().ifBlank { "XDrop" }
            "Pictures/$oldAlbum"
        } else {
            storedPath
        }
        return UserSettings(
            includeImages = prefs.getBoolean(KEY_IMAGES, true),
            includeVideos = prefs.getBoolean(KEY_VIDEOS, true),
            includeGifs = prefs.getBoolean(KEY_GIFS, true),
            groupByUserFolder = prefs.getBoolean(KEY_GROUP_FOLDER, true),
            skipDuplicates = prefs.getBoolean(KEY_SKIP_DUP, true),
            includeQuotedMedia = prefs.getBoolean(KEY_INCLUDE_QUOTE, false),
            maxConcurrency = prefs.getInt(KEY_CONCURRENCY, 3).coerceIn(1, 4),
            maxUserPosts = prefs.getInt(KEY_MAX_USER_POSTS, 0).coerceAtLeast(0),
            autoFloatOnHome = prefs.getBoolean(KEY_AUTO_FLOAT, true),
            convertGifToGif = prefs.getBoolean(KEY_CONVERT_GIF, true),
            compatVideoCodec = prefs.getBoolean(KEY_COMPAT_VIDEO, true),
            autoCheckUpdates = prefs.getBoolean(KEY_AUTO_CHECK_UPDATES, true),
            saveTargetMode = mode,
            customFolderUri = if (migratedFromAlbum) "" else prefs.getString(KEY_CUSTOM_FOLDER_URI, "").orEmpty(),
            customFolderPath = resolvedPath,
            userPhotoFolderPath = prefs.getString(KEY_USER_PHOTO_PATH, "").orEmpty(),
            userVideoFolderPath = prefs.getString(KEY_USER_VIDEO_PATH, "").orEmpty(),
            userPhotoFolderUri = prefs.getString(KEY_USER_PHOTO_URI, "").orEmpty(),
            userVideoFolderUri = prefs.getString(KEY_USER_VIDEO_URI, "").orEmpty()
        )
    }

    fun updateSettings(transform: (UserSettings) -> UserSettings) {
        val next = transform(_settings.value)
        prefs.edit()
            .putBoolean(KEY_IMAGES, next.includeImages)
            .putBoolean(KEY_VIDEOS, next.includeVideos)
            .putBoolean(KEY_GIFS, next.includeGifs)
            .putBoolean(KEY_GROUP_FOLDER, next.groupByUserFolder)
            .putBoolean(KEY_SKIP_DUP, next.skipDuplicates)
            .putBoolean(KEY_INCLUDE_QUOTE, next.includeQuotedMedia)
            .putInt(KEY_CONCURRENCY, next.maxConcurrency.coerceIn(1, 4))
            .putInt(KEY_MAX_USER_POSTS, next.maxUserPosts.coerceAtLeast(0))
            .putBoolean(KEY_AUTO_FLOAT, next.autoFloatOnHome)
            .putBoolean(KEY_CONVERT_GIF, next.convertGifToGif)
            .putBoolean(KEY_COMPAT_VIDEO, next.compatVideoCodec)
            .putBoolean(KEY_AUTO_CHECK_UPDATES, next.autoCheckUpdates)
            .putString(KEY_SAVE_MODE, next.saveTargetMode.name)
            .putString(KEY_CUSTOM_FOLDER_URI, next.customFolderUri)
            .putString(KEY_CUSTOM_FOLDER_PATH, next.customFolderPath)
            .putString(KEY_USER_PHOTO_PATH, next.userPhotoFolderPath)
            .putString(KEY_USER_VIDEO_PATH, next.userVideoFolderPath)
            .putString(KEY_USER_PHOTO_URI, next.userPhotoFolderUri)
            .putString(KEY_USER_VIDEO_URI, next.userVideoFolderUri)
            .apply()
        _settings.value = next
    }

    fun getSkippedUpdateTag(): String = prefs.getString(KEY_SKIPPED_UPDATE_TAG, "").orEmpty()

    fun setSkippedUpdateTag(tag: String) {
        prefs.edit().putString(KEY_SKIPPED_UPDATE_TAG, tag).apply()
    }

    private val historyLock = Any()
    private var pendingSaveJob: Job? = null

    fun addHistory(entry: HistoryEntry) {
        synchronized(historyLock) {
            val updated = (listOf(entry) + _history.value.filterNot { it.id == entry.id })
                .take(MAX_HISTORY)
            _history.value = updated
            scheduleHistorySaveLocked()
        }
    }

    fun clearHistory() {
        synchronized(historyLock) {
            pendingSaveJob?.cancel()
            pendingSaveJob = null
            _history.value = emptyList()
            prefs.edit().remove(KEY_HISTORY).apply()
        }
    }

    private fun scheduleHistorySaveLocked() {
        pendingSaveJob?.cancel()
        pendingSaveJob = ioScope.launch {
            delay(HISTORY_SAVE_DEBOUNCE_MS)
            val snapshot = synchronized(historyLock) { _history.value }
            saveHistory(snapshot)
        }
    }

    fun flushPendingHistory() {
        val snapshot = synchronized(historyLock) {
            val hadPending = pendingSaveJob?.isActive == true
            if (!hadPending) return
            pendingSaveJob?.cancel()
            pendingSaveJob = null
            _history.value
        }
        ioScope.launch { saveHistory(snapshot) }
    }

    private fun loadHistory(): List<HistoryEntry> {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        HistoryEntry(
                            id = obj.getString("id"),
                            fileName = obj.getString("fileName"),
                            username = obj.optString("username", "x"),
                            kind = runCatching {
                                MediaKind.valueOf(obj.optString("kind", "IMAGE"))
                            }.getOrDefault(MediaKind.IMAGE),
                            qualityLabel = obj.optString("qualityLabel", "원본")
                                .let { if (it == "최고화질") "원본" else it },
                            savedUri = obj.getString("savedUri"),
                            sourceUrl = obj.optString("sourceUrl", ""),
                            thumbnailUrl = obj.optString("thumbnailUrl").ifBlank { null },
                            sizeBytes = obj.optLong("sizeBytes", 0L),
                            timestamp = obj.optLong("timestamp", System.currentTimeMillis())
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveHistory(items: List<HistoryEntry>) {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("fileName", item.fileName)
                    put("username", item.username)
                    put("kind", item.kind.name)
                    put("qualityLabel", item.qualityLabel)
                    put("savedUri", item.savedUri)
                    put("sourceUrl", item.sourceUrl)
                    put("thumbnailUrl", item.thumbnailUrl ?: "")
                    put("sizeBytes", item.sizeBytes)
                    put("timestamp", item.timestamp)
                }
            )
        }
        prefs.edit().putString(KEY_HISTORY, arr.toString()).apply()
    }

    companion object {
        private const val KEY_IMAGES = "include_images"
        private const val KEY_VIDEOS = "include_videos"
        private const val KEY_GIFS = "include_gifs"
        private const val KEY_GROUP_FOLDER = "group_by_user_folder"
        private const val KEY_SKIP_DUP = "skip_duplicates"
        private const val KEY_INCLUDE_QUOTE = "include_quoted_media"
        private const val KEY_CONCURRENCY = "max_concurrency"
        private const val KEY_MAX_USER_POSTS = "max_user_posts"
        private const val KEY_AUTO_FLOAT = "auto_float_on_home"
        private const val KEY_CONVERT_GIF = "convert_gif_to_gif"
        private const val KEY_COMPAT_VIDEO = "compat_video_codec"
        private const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
        private const val KEY_SKIPPED_UPDATE_TAG = "skipped_update_tag"
        private const val KEY_SAVE_MODE = "save_target_mode"
        private const val KEY_CUSTOM_FOLDER_URI = "custom_folder_uri"
        private const val KEY_CUSTOM_FOLDER_PATH = "custom_folder_path"
        private const val KEY_USER_PHOTO_PATH = "user_photo_folder_path"
        private const val KEY_USER_VIDEO_PATH = "user_video_folder_path"
        private const val KEY_USER_PHOTO_URI = "user_photo_folder_uri"
        private const val KEY_USER_VIDEO_URI = "user_video_folder_uri"
        private const val KEY_HISTORY = "history_json"
        private const val MAX_HISTORY = 300
        private const val HISTORY_SAVE_DEBOUNCE_MS = 1500L
    }
}
