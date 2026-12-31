package com.xdrop.downloader.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("xdrop_prefs", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<UserSettings> = _settings.asStateFlow()

    private val _history = MutableStateFlow(loadHistory())
    val history: StateFlow<List<HistoryEntry>> = _history.asStateFlow()

    private fun loadSettings(): UserSettings {
        return UserSettings(
            includeImages = prefs.getBoolean(KEY_IMAGES, true),
            includeVideos = prefs.getBoolean(KEY_VIDEOS, true),
            includeGifs = prefs.getBoolean(KEY_GIFS, true),
            groupByUserFolder = prefs.getBoolean(KEY_GROUP_FOLDER, true),
            skipDuplicates = prefs.getBoolean(KEY_SKIP_DUP, true),
            includeQuotedMedia = prefs.getBoolean(KEY_INCLUDE_QUOTE, false),
            maxConcurrency = prefs.getInt(KEY_CONCURRENCY, 3).coerceIn(1, 4),
            maxUserPosts = prefs.getInt(KEY_MAX_USER_POSTS, 0).coerceAtLeast(0),
            autoPipOnDownload = prefs.getBoolean(KEY_AUTO_PIP, true),
            convertGifToGif = prefs.getBoolean(KEY_CONVERT_GIF, true)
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
            .putBoolean(KEY_AUTO_PIP, next.autoPipOnDownload)
            .putBoolean(KEY_CONVERT_GIF, next.convertGifToGif)
            .apply()
        _settings.value = next
    }

    private val historyLock = Any()

    fun addHistory(entry: HistoryEntry) {
        synchronized(historyLock) {
            val updated = (listOf(entry) + _history.value.filterNot { it.id == entry.id })
                .take(MAX_HISTORY)
            _history.value = updated
            saveHistory(updated)
        }
    }

    fun clearHistory() {
        synchronized(historyLock) {
            _history.value = emptyList()
            prefs.edit().remove(KEY_HISTORY).apply()
        }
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
                            qualityLabel = obj.optString("qualityLabel", "최고화질"),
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
        private const val KEY_AUTO_PIP = "auto_pip_on_download"
        private const val KEY_CONVERT_GIF = "convert_gif_to_gif"
        private const val KEY_HISTORY = "history_json"
        private const val MAX_HISTORY = 300
    }
}
