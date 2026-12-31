package com.xdrop.downloader.core

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.xdrop.downloader.data.MediaItem
import com.xdrop.downloader.data.MediaKind
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

class MediaStoreSaver(private val context: Context) {

    data class SavedResult(
        val uri: Uri,
        val bytesWritten: Long,
        val skippedDuplicate: Boolean
    )

    fun relativeFolder(item: MediaItem, groupByUser: Boolean): String {
        val isImageFile = item.mimeType.startsWith("image/") || item.kind == MediaKind.IMAGE
        return computeRelativeFolder(
            isUserLink = item.fromUserLink,
            isImage = isImageFile,
            username = item.username,
            groupByUser = groupByUser
        )
    }

    fun findExistingUri(item: MediaItem, groupByUser: Boolean): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = collectionFor(item)
            val relPath = relativeFolder(item, groupByUser) + "/"
            val projection = arrayOf(MediaStore.MediaColumns._ID)
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
            val args = arrayOf(item.fileName, relPath)
            runCatching {
                context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(0)
                        ContentUris.withAppendedId(collection, id)
                    } else null
                }
            }.getOrNull()
        } else {
            val file = legacyFileFor(item, groupByUser)
            if (file.exists() && file.length() > 0L) Uri.fromFile(file) else null
        }
    }

    fun saveStream(
        item: MediaItem,
        groupByUser: Boolean,
        inputStream: InputStream,
        totalBytes: Long,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit
    ): SavedResult {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStoreQ(item, groupByUser, inputStream, totalBytes, onProgress)
        } else {
            saveLegacy(item, groupByUser, inputStream, totalBytes, onProgress)
        }
    }

    private fun saveViaMediaStoreQ(
        item: MediaItem,
        groupByUser: Boolean,
        inputStream: InputStream,
        totalBytes: Long,
        onProgress: (Long, Long) -> Unit
    ): SavedResult {
        val resolver = context.contentResolver
        val collection = collectionFor(item)
        val relPath = relativeFolder(item, groupByUser) + "/"

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, item.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("저장소 파일 생성에 실패했습니다.")

        try {
            val written = resolver.openOutputStream(uri)?.use { out ->
                copyWithProgress(inputStream, out, totalBytes, onProgress)
            } ?: throw IllegalStateException("파일 쓰기 스트림을 열 수 없습니다.")

            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
            return SavedResult(uri, written, skippedDuplicate = false)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(
        item: MediaItem,
        groupByUser: Boolean,
        inputStream: InputStream,
        totalBytes: Long,
        onProgress: (Long, Long) -> Unit
    ): SavedResult {
        val target = legacyFileFor(item, groupByUser)
        target.parentFile?.mkdirs()
        val written: Long
        try {
            FileOutputStream(target).use { out ->
                written = copyWithProgress(inputStream, out, totalBytes, onProgress)
            }
            MediaScannerConnection.scanFile(
                context,
                arrayOf(target.absolutePath),
                arrayOf(item.mimeType),
                null
            )
            return SavedResult(Uri.fromFile(target), written, skippedDuplicate = false)
        } catch (e: Exception) {
            runCatching { target.delete() }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyFileFor(item: MediaItem, groupByUser: Boolean): File {
        if (!item.fromUserLink) {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            return File(downloadsDir, item.fileName)
        }
        val isImageFile = item.mimeType.startsWith("image/") || item.kind == MediaKind.IMAGE
        val rootType = if (isImageFile) {
            Environment.DIRECTORY_PICTURES
        } else {
            Environment.DIRECTORY_MOVIES
        }
        val baseDir = File(Environment.getExternalStoragePublicDirectory(rootType), "XDrop")
        val dir = if (groupByUser && item.username.isNotBlank() && item.username != "direct") {
            File(baseDir, sanitizeFolder(item.username))
        } else {
            baseDir
        }
        return File(dir, item.fileName)
    }

    private fun collectionFor(item: MediaItem): Uri {
        if (!item.fromUserLink) {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Files.getContentUri("external")
            }
        }
        val isImageFile = item.mimeType.startsWith("image/") || item.kind == MediaKind.IMAGE
        return if (isImageFile) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
        }
    }

    private fun copyWithProgress(
        input: InputStream,
        output: OutputStream,
        totalBytes: Long,
        onProgress: (Long, Long) -> Unit
    ): Long {
        val buffer = ByteArray(32 * 1024)
        var bytesRead = 0L
        var lastEmit = 0L
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            output.write(buffer, 0, count)
            bytesRead += count
            val now = System.currentTimeMillis()
            if (now - lastEmit >= 350L) {
                lastEmit = now
                onProgress(bytesRead, totalBytes)
            }
        }
        output.flush()
        onProgress(bytesRead, totalBytes)
        return bytesRead
    }

    companion object {
        fun computeRelativeFolder(
            isUserLink: Boolean,
            isImage: Boolean,
            username: String,
            groupByUser: Boolean
        ): String {
            if (!isUserLink) {
                return "Download"
            }
            val base = if (isImage) {
                "Pictures/XDrop"
            } else {
                "Movies/XDrop"
            }
            return if (groupByUser && username.isNotBlank() && username != "direct") {
                "$base/${sanitizeFolder(username)}"
            } else {
                base
            }
        }

        fun sanitizeFolder(raw: String): String {
            return raw.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
                .trim('_', '.')
                .take(48)
                .ifBlank { "x" }
        }
    }
}
