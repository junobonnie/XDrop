package com.xdrop.downloader.core

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import com.xdrop.downloader.data.MediaItem
import com.xdrop.downloader.data.MediaKind
import com.xdrop.downloader.data.SaveTargetMode
import com.xdrop.downloader.data.UserSettings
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

    data class GalleryAlbum(
        val name: String,
        val relativePath: String,
        val count: Int,
        val coverUri: String? = null,
        val coverIsVideo: Boolean = false
    )

    private data class SafTarget(
        val treeUri: Uri,
        val subSegments: List<String>
    )

    fun relativeFolder(item: MediaItem, settings: UserSettings): String {
        val isImageFile = item.mimeType.startsWith("image/") || item.kind == MediaKind.IMAGE
        return computeRelativeFolder(
            isUserLink = item.fromUserLink,
            isImage = isImageFile,
            username = item.username,
            groupByUser = settings.groupByUserFolder,
            saveTargetMode = settings.saveTargetMode,
            customFolderPath = settings.customFolderPath,
            userPhotoFolderPath = settings.userPhotoFolderPath,
            userVideoFolderPath = settings.userVideoFolderPath
        )
    }

    fun findExistingUri(item: MediaItem, settings: UserSettings): Uri? {
        // Check SAF folder (internal or SD card) first if configured
        val safTarget = activeSafTarget(item, settings)
        if (safTarget != null) {
            return runCatching {
                findSafFileUri(safTarget.treeUri, safTarget.subSegments, item.fileName)
            }.getOrNull()
        }

        val relPath = relativeFolder(item, settings)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = collectionFor(item, relPath)
            val projection = arrayOf(MediaStore.MediaColumns._ID)
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
            val args = arrayOf(item.fileName, "$relPath/")
            runCatching {
                context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(0)
                        ContentUris.withAppendedId(collection, id)
                    } else null
                }
            }.getOrNull()
        } else {
            val file = legacyFileFor(item, relPath)
            if (file.exists() && file.length() > 0L) Uri.fromFile(file) else null
        }
    }

    fun saveStream(
        item: MediaItem,
        settings: UserSettings,
        inputStream: InputStream,
        totalBytes: Long,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit
    ): SavedResult {
        val safTarget = activeSafTarget(item, settings)
        if (safTarget != null) {
            return saveViaSaf(safTarget.treeUri, safTarget.subSegments, item, inputStream, totalBytes, onProgress)
        }

        val relPath = relativeFolder(item, settings)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStoreQ(item, relPath, inputStream, totalBytes, onProgress)
        } else {
            saveLegacy(item, relPath, inputStream, totalBytes, onProgress)
        }
    }

    private fun hasPersistedWritePermission(uri: Uri): Boolean {
        return context.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isWritePermission
        }
    }

    private fun activeSafTarget(item: MediaItem, settings: UserSettings): SafTarget? {
        val isImageFile = item.mimeType.startsWith("image/") || item.kind == MediaKind.IMAGE
        if (item.fromUserLink) {
            val userUriRaw = (if (isImageFile) settings.userPhotoFolderUri else settings.userVideoFolderUri).trim()
            val userTemplate = if (isImageFile) settings.userPhotoFolderPath else settings.userVideoFolderPath
            if (userUriRaw.isNotBlank()) {
                val uri = runCatching { Uri.parse(userUriRaw) }.getOrNull()
                if (uri != null && hasPersistedWritePermission(uri)) {
                    val treeLabel = formatTreeUriLabel(uri)
                    val segments = resolveSafSubSegments(treeLabel, userTemplate, item.username)
                    return SafTarget(uri, segments)
                }
            }
            if (userTemplate.isNotBlank()) {
                return null
            }
        }
        if (settings.saveTargetMode != SaveTargetMode.FOLDER) return null
        val raw = settings.customFolderUri.trim()
        if (raw.isBlank()) return null
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
        if (!hasPersistedWritePermission(uri)) return null
        val subFolder = userSubFolderIfNeeded(item, settings)
        return SafTarget(uri, listOfNotNull(subFolder))
    }

    private fun userSubFolderIfNeeded(item: MediaItem, settings: UserSettings): String? {
        return if (settings.groupByUserFolder && item.fromUserLink &&
            item.username.isNotBlank() && item.username != "direct"
        ) {
            sanitizeFolder(item.username).ifBlank { null }
        } else {
            null
        }
    }

    private fun findSafFileUri(treeUri: Uri, subSegments: List<String>, displayName: String): Uri? {
        var currentDocId = DocumentsContract.getTreeDocumentId(treeUri)
        for (segment in subSegments) {
            currentDocId = findChildDoc(treeUri, currentDocId, segment, isDir = true)?.first ?: return null
        }
        val (docId, size) = findChildDoc(treeUri, currentDocId, displayName, isDir = false) ?: return null
        if (size <= 0L) return null
        return DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
    }

    private fun findChildDoc(
        treeUri: Uri,
        parentDocId: String,
        targetName: String,
        isDir: Boolean
    ): Pair<String, Long>? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        return runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2).orEmpty()
                    val size = c.getLong(3)
                    val docIsDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    if (docIsDir == isDir && name.equals(targetName, ignoreCase = isDir)) {
                        return@use id to size
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun ensureSafDirectory(treeUri: Uri, subSegments: List<String>): Uri {
        val resolver = context.contentResolver
        return synchronized(safDirLock) {
            var currentDocId = DocumentsContract.getTreeDocumentId(treeUri)
            var currentDirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, currentDocId)

            for (segment in subSegments) {
                val existingDirId = findChildDoc(treeUri, currentDocId, segment, isDir = true)?.first
                if (existingDirId != null) {
                    currentDocId = existingDirId
                    currentDirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, existingDirId)
                } else {
                    val createdDirUri = DocumentsContract.createDocument(
                        resolver,
                        currentDirUri,
                        DocumentsContract.Document.MIME_TYPE_DIR,
                        segment
                    ) ?: throw IllegalStateException("폴더를 만들 수 없습니다: $segment")
                    currentDocId = DocumentsContract.getDocumentId(createdDirUri)
                    currentDirUri = createdDirUri
                }
            }
            currentDirUri
        }
    }

    private fun saveViaSaf(
        treeUri: Uri,
        subSegments: List<String>,
        item: MediaItem,
        inputStream: InputStream,
        totalBytes: Long,
        onProgress: (Long, Long) -> Unit
    ): SavedResult {
        val resolver = context.contentResolver
        val currentDirUri = ensureSafDirectory(treeUri, subSegments)

        val createdUri = DocumentsContract.createDocument(
            resolver,
            currentDirUri,
            item.mimeType,
            item.fileName
        ) ?: throw IllegalStateException("파일을 만들 수 없습니다.")

        try {
            val written = resolver.openOutputStream(createdUri, "w")?.use { out ->
                copyWithProgress(inputStream, out, totalBytes, onProgress)
            } ?: throw IllegalStateException("파일 쓰기 실패")

            val uploadTimeMs = resolveUploadTimeMs(item)

            // Trigger media scan best-effort for both primary and SD card volumes so Gallery refreshes immediately
            val docId = runCatching { DocumentsContract.getDocumentId(createdUri) }.getOrNull()
            if (docId != null) {
                resolveAbsPathFromDocId(docId)?.let { absPath ->
                    if (uploadTimeMs > 0L) {
                        runCatching { File(absPath).setLastModified(uploadTimeMs) }
                    }
                    runCatching {
                        MediaScannerConnection.scanFile(
                            context,
                            arrayOf(absPath),
                            arrayOf(item.mimeType)
                        ) { _, scannedUri ->
                            if (scannedUri != null && uploadTimeMs > 0L) {
                                applyMediaStoreTimestampsBestEffort(scannedUri, uploadTimeMs, includeDateTaken = true)
                            }
                        }
                    }
                }
            }
            return SavedResult(createdUri, written, skippedDuplicate = false)
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, createdUri) }
            throw e
        }
    }

    private fun applyMediaStoreTimestampsBestEffort(
        uri: Uri,
        uploadTimeMs: Long,
        includeDateTaken: Boolean
    ) {
        if (uploadTimeMs <= 0L) return
        val sec = uploadTimeMs / 1000L
        val ok = if (includeDateTaken && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DATE_TAKEN, uploadTimeMs)
                    put(MediaStore.MediaColumns.DATE_MODIFIED, sec)
                }
                context.contentResolver.update(uri, cv, null, null)
                true
            }.getOrDefault(false)
        } else {
            false
        }
        if (!ok) {
            runCatching {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DATE_MODIFIED, sec)
                }
                context.contentResolver.update(uri, cv, null, null)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveAbsPathFromDocId(docId: String): String? {
        val parts = docId.split(':', limit = 2)
        if (parts.size != 2) return null
        val volId = parts[0]
        val relFile = parts[1].trimStart('/')
        if (volId.equals("primary", ignoreCase = true)) {
            return File(Environment.getExternalStorageDirectory(), relFile).absolutePath
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sm = context.getSystemService(StorageManager::class.java)
            val volDir = sm?.storageVolumes?.firstOrNull {
                it.uuid.equals(volId, ignoreCase = true)
            }?.directory
            if (volDir != null) {
                return File(volDir, relFile).absolutePath
            }
        }
        val legacyDir = File("/storage/$volId")
        return if (legacyDir.exists()) File(legacyDir, relFile).absolutePath else null
    }

    private fun saveViaMediaStoreQ(
        item: MediaItem,
        relPath: String,
        inputStream: InputStream,
        totalBytes: Long,
        onProgress: (Long, Long) -> Unit
    ): SavedResult {
        val resolver = context.contentResolver
        val collection = collectionFor(item, relPath)
        val uploadTimeMs = resolveUploadTimeMs(item)
        val includeDateTaken = supportsDateTaken(relPath)

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, item.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$relPath/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (uploadTimeMs > 0L) {
                if (includeDateTaken) {
                    put(MediaStore.MediaColumns.DATE_TAKEN, uploadTimeMs)
                }
                put(MediaStore.MediaColumns.DATE_MODIFIED, uploadTimeMs / 1000L)
            }
        }

        val uri = runCatching { resolver.insert(collection, values) }.getOrNull()
            ?: if (includeDateTaken) {
                values.remove(MediaStore.MediaColumns.DATE_TAKEN)
                runCatching { resolver.insert(collection, values) }.getOrNull()
            } else {
                null
            }
            ?: throw IllegalStateException("파일 생성 실패")

        try {
            val written = resolver.openOutputStream(uri)?.use { out ->
                copyWithProgress(inputStream, out, totalBytes, onProgress)
            } ?: throw IllegalStateException("파일 쓰기 실패")

            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
                if (uploadTimeMs > 0L) {
                    if (includeDateTaken) {
                        put(MediaStore.MediaColumns.DATE_TAKEN, uploadTimeMs)
                    }
                    put(MediaStore.MediaColumns.DATE_MODIFIED, uploadTimeMs / 1000L)
                }
            }
            val updated = runCatching { resolver.update(uri, doneValues, null, null) }.isSuccess
            if (!updated) {
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null
                )
            }
            if (uploadTimeMs > 0L) {
                // Keep filesystem mtime aligned with MediaStore DATE_MODIFIED where permitted
                @Suppress("DEPRECATION")
                val targetFile = File(File(Environment.getExternalStorageDirectory(), relPath), item.fileName)
                runCatching {
                    if (targetFile.exists()) targetFile.setLastModified(uploadTimeMs)
                }
                applyMediaStoreTimestampsBestEffort(uri, uploadTimeMs, includeDateTaken)
            }
            return SavedResult(uri, written, skippedDuplicate = false)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(
        item: MediaItem,
        relPath: String,
        inputStream: InputStream,
        totalBytes: Long,
        onProgress: (Long, Long) -> Unit
    ): SavedResult {
        val target = legacyFileFor(item, relPath)
        target.parentFile?.mkdirs()
        val uploadTimeMs = resolveUploadTimeMs(item)
        val written: Long
        try {
            FileOutputStream(target).use { out ->
                written = copyWithProgress(inputStream, out, totalBytes, onProgress)
            }
            if (uploadTimeMs > 0L) {
                runCatching { target.setLastModified(uploadTimeMs) }
            }
            MediaScannerConnection.scanFile(
                context,
                arrayOf(target.absolutePath),
                arrayOf(item.mimeType)
            ) { _, scannedUri ->
                if (scannedUri != null && uploadTimeMs > 0L) {
                    applyMediaStoreTimestampsBestEffort(scannedUri, uploadTimeMs, includeDateTaken = true)
                }
            }
            return SavedResult(Uri.fromFile(target), written, skippedDuplicate = false)
        } catch (e: Exception) {
            runCatching { target.delete() }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyFileFor(item: MediaItem, relPath: String): File {
        val dir = File(Environment.getExternalStorageDirectory(), relPath)
        return File(dir, item.fileName)
    }

    private fun collectionFor(item: MediaItem, relPath: String): Uri {
        val top = relPath.substringBefore('/').lowercase()
        val isImageFile = item.mimeType.startsWith("image/") || item.kind == MediaKind.IMAGE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            when (top) {
                "pictures" -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                "movies" -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                "dcim" -> if (isImageFile) {
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
                "documents" -> MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
        } else {
            when (top) {
                "pictures" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                "movies" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                "dcim" -> if (isImageFile) {
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                }
                else -> MediaStore.Files.getContentUri("external")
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
        private val safDirLock = Any()
        const val TWITTER_EPOCH_MS = 1288834974657L

        fun snowflakeTimestampMs(statusId: String?): Long {
            val id = statusId?.toLongOrNull() ?: return 0L
            if (id <= 0L) return 0L
            val ms = (id ushr 22) + TWITTER_EPOCH_MS
            return if (ms >= TWITTER_EPOCH_MS) ms else 0L
        }

        /**
         * Computes a stable upload timestamp so Gallery and file managers display media in X upload
         * order even when concurrent downloads finish out of order.
         *
         * Attachments in the same post are offset by `-mediaIndex` seconds so newest-first views
         * (e.g. Samsung Gallery default) show post attachments as 1 → 2 → 3 → 4 left-to-right.
         */
        fun computeMediaTimestampMs(
            explicitUnixSeconds: Long,
            statusId: String?,
            mediaIndex: Int,
            nowMs: Long = System.currentTimeMillis()
        ): Long {
            val baseMs = if (explicitUnixSeconds > 0L) {
                explicitUnixSeconds * 1000L
            } else {
                snowflakeTimestampMs(statusId)
            }
            if (baseMs < TWITTER_EPOCH_MS) return 0L
            val offsetMs = mediaIndex.coerceAtLeast(0) * 1000L
            return (baseMs - offsetMs).coerceIn(TWITTER_EPOCH_MS, nowMs)
        }

        fun resolveUploadTimeMs(item: MediaItem, nowMs: Long = System.currentTimeMillis()): Long {
            if (item.uploadedAtMs >= TWITTER_EPOCH_MS) {
                return item.uploadedAtMs.coerceAtMost(nowMs)
            }
            val fromId = snowflakeTimestampMs(item.statusId)
            return if (fromId >= TWITTER_EPOCH_MS) fromId.coerceAtMost(nowMs) else 0L
        }

        private fun supportsDateTaken(relPath: String): Boolean {
            val top = relPath.substringBefore('/').lowercase()
            return top == "pictures" || top == "movies" || top == "dcim" || top == "download"
        }

        private val ALLOWED_ROOTS = mapOf(
            "download" to "Download",
            "downloads" to "Download",
            "pictures" to "Pictures",
            "movies" to "Movies",
            "dcim" to "DCIM",
            "documents" to "Documents"
        )

        const val USER_TAG = "<@user>"
        private const val USER_TAG_SENTINEL = "XDROPUSERTAGTOKEN"
        private val USER_TAG_REGEX = Regex("""<@user>""", RegexOption.IGNORE_CASE)

        fun normalizeUserTemplatePath(raw: String, isImage: Boolean): String {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return ""
            val withSentinel = trimmed.replace(USER_TAG_REGEX, USER_TAG_SENTINEL)
            val normalized = normalizeRelativeFolderPath(withSentinel, isImage)
            return normalized.replace(USER_TAG_SENTINEL, USER_TAG)
        }

        fun resolveUserTemplatePath(template: String, username: String, isImage: Boolean): String {
            val safeUser = if (username.isNotBlank() && username != "direct") {
                sanitizeFolder(username)
            } else {
                ""
            }
            val replaced = template.replace(USER_TAG_REGEX, safeUser)
            return normalizeRelativeFolderPath(replaced, isImage)
        }

        /**
         * Normalizes a SAF template path (including external SD card labels like `SD/XDrop/<@user>`)
         * without prepending `Download/` or swapping `Pictures/` and `Movies/`.
         */
        fun normalizeSafTemplatePath(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return ""
            val withSentinel = trimmed.replace(USER_TAG_REGEX, USER_TAG_SENTINEL)
            val segments = withSentinel
                .replace('\\', '/')
                .split('/')
                .map { sanitizeFolder(it) }
                .filter { it.isNotBlank() }
            if (segments.isEmpty()) return ""
            return segments.joinToString("/").replace(USER_TAG_SENTINEL, USER_TAG)
        }

        /**
         * Computes the ordered subfolder segments to walk/create inside a SAF tree root.
         */
        fun resolveSafSubSegments(
            treeRootLabel: String,
            template: String,
            username: String
        ): List<String> {
            val normTemplate = normalizeSafTemplatePath(template)
            if (normTemplate.isBlank()) return emptyList()
            val normRoot = normalizeSafTemplatePath(treeRootLabel)
            val relative = when {
                normRoot.isNotBlank() && normTemplate.equals(normRoot, ignoreCase = true) -> ""
                normRoot.isNotBlank() && normTemplate.startsWith("$normRoot/", ignoreCase = true) ->
                    normTemplate.substring(normRoot.length + 1)
                else -> ""
            }
            if (relative.isBlank()) return emptyList()
            val safeUser = if (username.isNotBlank() && username != "direct") {
                sanitizeFolder(username)
            } else {
                ""
            }
            return relative
                .replace(USER_TAG_REGEX, safeUser)
                .split('/')
                .map { sanitizeFolder(it) }
                .filter { it.isNotBlank() }
        }

        fun computeRelativeFolder(
            isUserLink: Boolean,
            isImage: Boolean,
            username: String,
            groupByUser: Boolean,
            saveTargetMode: SaveTargetMode = SaveTargetMode.DEFAULT,
            customFolderPath: String = "Download/XDrop",
            userPhotoFolderPath: String = "",
            userVideoFolderPath: String = ""
        ): String {
            if (isUserLink) {
                val userTemplate = if (isImage) userPhotoFolderPath else userVideoFolderPath
                if (userTemplate.isNotBlank()) {
                    return resolveUserTemplatePath(userTemplate, username, isImage)
                }
            }

            val userSub = if (groupByUser && isUserLink && username.isNotBlank() && username != "direct") {
                sanitizeFolder(username).ifBlank { null }
            } else {
                null
            }

            val base = when (saveTargetMode) {
                SaveTargetMode.DEFAULT -> {
                    if (!isUserLink) return "Download"
                    if (isImage) "Pictures/XDrop" else "Movies/XDrop"
                }

                SaveTargetMode.FOLDER -> normalizeRelativeFolderPath(customFolderPath, isImage)
            }

            return if (userSub != null) "$base/$userSub" else base
        }

        private data class MutableAlbumAcc(
            val name: String,
            var count: Int,
            var coverUri: String?,
            var coverIsVideo: Boolean,
            var latestDateAdded: Long
        )

        /**
         * Queries MediaStore for albums visible in Samsung Gallery / Android Gallery
         * (DCIM, Pictures, Movies, Download, etc.) with media counts, paths, and newest cover thumbnails.
         */
        @Suppress("DEPRECATION")
        fun loadGalleryAlbums(context: Context): List<GalleryAlbum> {
            val albums = LinkedHashMap<String, MutableAlbumAcc>()
            val resolver = context.contentResolver
            val rootDir = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')

            fun scanCollection(uri: Uri, isVideo: Boolean) {
                val projection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    arrayOf(
                        MediaStore.MediaColumns._ID,
                        MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        MediaStore.MediaColumns.DATE_ADDED
                    )
                } else {
                    arrayOf(
                        MediaStore.MediaColumns._ID,
                        MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
                        MediaStore.MediaColumns.DATA,
                        MediaStore.MediaColumns.DATE_ADDED
                    )
                }
                val sortOrder = "${MediaStore.MediaColumns.DATE_ADDED} DESC"
                runCatching {
                    resolver.query(uri, projection, null, null, sortOrder)?.use { c ->
                        while (c.moveToNext()) {
                            val id = c.getLong(0)
                            val rawBucket = c.getString(1)?.trim().orEmpty()
                            val rawPath = c.getString(2)?.trim().orEmpty()
                            val dateAdded = c.getLong(3)
                            val relPath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                rawPath.trim('/')
                            } else {
                                val parent = File(rawPath).parent.orEmpty()
                                parent.removePrefix(rootDir).trim('/')
                            }
                            if (relPath.isBlank()) continue
                            val name = rawBucket.ifBlank { relPath.substringAfterLast('/') }
                            val key = relPath.lowercase()
                            val itemUri = ContentUris.withAppendedId(uri, id).toString()
                            val acc = albums[key]
                            if (acc == null) {
                                albums[key] = MutableAlbumAcc(
                                    name = name,
                                    count = 1,
                                    coverUri = itemUri,
                                    coverIsVideo = isVideo,
                                    latestDateAdded = dateAdded
                                )
                            } else {
                                acc.count++
                                if (dateAdded > acc.latestDateAdded) {
                                    acc.latestDateAdded = dateAdded
                                    acc.coverUri = itemUri
                                    acc.coverIsVideo = isVideo
                                }
                            }
                        }
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                scanCollection(
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    isVideo = false
                )
                scanCollection(
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    isVideo = true
                )
            } else {
                scanCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, isVideo = false)
                scanCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, isVideo = true)
            }

            return albums.entries.map { (lowerKey, acc) ->
                val normalizedPath = lowerKey.split('/').mapIndexed { idx, seg ->
                    if (idx == 0) ALLOWED_ROOTS[seg] ?: seg else seg
                }.joinToString("/")
                val displayPath = if (normalizedPath.contains('/')) {
                    val parent = normalizedPath.substringBeforeLast('/')
                    "$parent/${acc.name}"
                } else {
                    ALLOWED_ROOTS[lowerKey] ?: acc.name
                }
                GalleryAlbum(
                    name = acc.name,
                    relativePath = displayPath,
                    count = acc.count,
                    coverUri = acc.coverUri,
                    coverIsVideo = acc.coverIsVideo
                )
            }.sortedWith(compareByDescending<GalleryAlbum> { it.count }.thenBy { it.name.lowercase() })
        }

        fun normalizeRelativeFolderPath(raw: String, isImage: Boolean): String {
            val segments = raw.trim()
                .replace('\\', '/')
                .split('/')
                .map { sanitizeFolder(it) }
                .filter { it.isNotBlank() }

            if (segments.isEmpty()) return "Download/XDrop"

            val firstKey = segments[0].lowercase()
            val mappedRoot = ALLOWED_ROOTS[firstKey]
            val root: String
            val tail: List<String>

            if (mappedRoot != null) {
                root = when {
                    // Android MediaStore strictly binds Pictures to images and Movies to videos
                    mappedRoot == "Pictures" && !isImage -> "Movies"
                    mappedRoot == "Movies" && isImage -> "Pictures"
                    else -> mappedRoot
                }
                tail = segments.drop(1)
            } else {
                root = "Download"
                tail = segments
            }

            return if (tail.isEmpty()) root else "$root/${tail.joinToString("/")}"
        }

        fun formatTreeUriLabel(treeUri: Uri): String {
            val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull().orEmpty()
            if (docId.isBlank()) return treeUri.lastPathSegment ?: "선택된 폴더"
            val parts = docId.split(':', limit = 2)
            return if (parts.size == 2) {
                val vol = parts[0]
                val path = parts[1].trim('/')
                when {
                    vol.equals("primary", ignoreCase = true) -> path.ifBlank { "내장 저장공간" }
                    else -> "SD/${path.ifBlank { "" }}".trimEnd('/')
                }
            } else {
                docId
            }
        }

        fun sanitizeFolder(raw: String): String {
            return raw.replace(Regex("""[^A-Za-z0-9가-힣._ -]"""), "_")
                .trim('_', '.', ' ')
                .take(48)
                .ifBlank { "" }
        }
    }
}
