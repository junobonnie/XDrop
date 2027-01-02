package com.xdrop.downloader.core

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.xdrop.downloader.data.DownloadStatus
import com.xdrop.downloader.data.DownloadTask
import com.xdrop.downloader.data.EngineSnapshot
import com.xdrop.downloader.data.HistoryEntry
import com.xdrop.downloader.data.LinkType
import com.xdrop.downloader.data.MediaItem
import com.xdrop.downloader.data.MediaKind
import com.xdrop.downloader.data.ParsedLink
import com.xdrop.downloader.data.SettingsStore
import com.xdrop.downloader.data.UserSettings
import com.xdrop.downloader.service.DownloadService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

class DownloadEngine private constructor(private val appContext: Context) {

    val settingsStore = SettingsStore(appContext)
    val resolver = XMediaResolver()
    private val webViewFetcher = WebViewMediaFetcher(appContext)
    private val saver = MediaStoreSaver(appContext)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateMutex = Mutex()
    private val gifConvertSemaphore = Semaphore(1)
    @Volatile
    private var sharedDownloadSemaphore = Semaphore(settingsStore.settings.value.maxConcurrency.coerceIn(1, 4))
    @Volatile
    private var semaphoreLimit = settingsStore.settings.value.maxConcurrency.coerceIn(1, 4)

    private val seenTaskIds = ConcurrentHashMap.newKeySet<String>()
    private val failedLinks = ConcurrentHashMap<String, ParsedLink>()
    private val pendingLinks = Channel<ParsedLink>(capacity = Channel.UNLIMITED)
    private val taskMap = LinkedHashMap<String, DownloadTask>()

    private val activeRetryJobs = ConcurrentHashMap.newKeySet<Job>()
    private var evictedCompleted = 0
    private var evictedSkipped = 0
    private var evictedFailed = 0
    private var evictedCancelled = 0
    private var activeBatchJob: Job? = null
    private val activeResolvers = AtomicInteger(0)
    private val activeDownloads = AtomicInteger(0)

    private val _snapshot = MutableStateFlow(
        EngineSnapshot(history = settingsStore.history.value)
    )
    val snapshot: StateFlow<EngineSnapshot> = _snapshot.asStateFlow()

    init {
        scope.launch {
            settingsStore.history.collect { hist ->
                _snapshot.update { it.copy(history = hist) }
            }
        }
        // Clean up any temp conversion/prefetch files left over from a prior force-close
        scope.launch {
            runCatching {
                appContext.cacheDir.listFiles { _, name ->
                    name.startsWith("xdrop_gif_") || name.startsWith("xdrop_ord_")
                }?.forEach { runCatching { it.delete() } }
            }
        }
    }

    private fun currentDownloadSemaphore(): Semaphore {
        val desired = settingsStore.settings.value.maxConcurrency.coerceIn(1, 4)
        if (desired != semaphoreLimit && activeDownloads.get() == 0 && activeResolvers.get() == 0) {
            semaphoreLimit = desired
            sharedDownloadSemaphore = Semaphore(desired)
        }
        return sharedDownloadSemaphore
    }

    /**
     * Parses raw text (multi-line links, shared tweets, direct URLs, @handles),
     * starts the foreground DownloadService, and enqueues everything immediately.
     */
    fun enqueueFromText(rawText: String): List<ParsedLink> {
        val links = LinkParser.extractLinks(rawText)
        if (links.isEmpty()) return emptyList()
        enqueueLinks(links)
        return links
    }

    fun enqueueLinks(links: List<ParsedLink>) {
        if (links.isEmpty()) return
        ensureServiceStarted()
        links.forEach { pendingLinks.trySend(it) }
        ensureProcessorRunning()
    }

    fun retryFailed() {
        scope.launch {
            val linksToReresolve = ArrayList<ParsedLink>()
            val mediaToRetry = ArrayList<MediaItem>()

            stateMutex.withLock {
                val failedEntries = taskMap.values
                    .filter { it.status == DownloadStatus.FAILED || it.status == DownloadStatus.CANCELLED }
                for (task in failedEntries) {
                    val savedLink = failedLinks.remove(task.id)
                    if (savedLink != null) {
                        taskMap.remove(task.id)
                        seenTaskIds.remove(task.id)
                        linksToReresolve.add(savedLink)
                    } else {
                        taskMap[task.id] = DownloadTask(
                            id = task.id,
                            media = task.media,
                            status = DownloadStatus.QUEUED
                        )
                        mediaToRetry.add(task.media)
                    }
                }
                val totalRetry = linksToReresolve.size + mediaToRetry.size
                if (totalRetry > 0) {
                    emitSnapshotLocked(statusOverride = "실패 항목 ${totalRetry}개 재시도 중")
                }
            }

            if (linksToReresolve.isNotEmpty()) {
                enqueueLinks(linksToReresolve)
            }
            if (mediaToRetry.isNotEmpty()) {
                ensureServiceStarted()
                val semaphore = currentDownloadSemaphore()
                mediaToRetry.forEach { media ->
                    lateinit var job: Job
                    job = scope.launch {
                        semaphore.withPermit { downloadSingleItem(media) }
                    }
                    activeRetryJobs.add(job)
                    job.invokeOnCompletion { activeRetryJobs.remove(job) }
                }
            }
        }
    }

    fun cancelAll() {
        activeBatchJob?.cancel()
        activeBatchJob = null
        activeRetryJobs.forEach { it.cancel() }
        activeRetryJobs.clear()
        while (pendingLinks.tryReceive().isSuccess) {
            // drain
        }
        settingsStore.flushPendingHistory()
        scope.launch {
            stateMutex.withLock {
                taskMap.entries.forEach { (id, task) ->
                    if (task.status == DownloadStatus.QUEUED ||
                        task.status == DownloadStatus.DOWNLOADING ||
                        task.status == DownloadStatus.RESOLVING
                    ) {
                        taskMap[id] = task.copy(status = DownloadStatus.CANCELLED)
                    }
                }
                activeResolvers.set(0)
                activeDownloads.set(0)
                emitSnapshotLocked(
                    isRunningOverride = false,
                    isScanningOverride = false,
                    statusOverride = "중지됨"
                )
            }
        }
    }

    fun clearFinished() {
        scope.launch {
            stateMutex.withLock {
                val toRemove = taskMap.entries
                    .filter {
                        it.value.status == DownloadStatus.COMPLETED ||
                            it.value.status == DownloadStatus.SKIPPED ||
                            it.value.status == DownloadStatus.CANCELLED ||
                            it.value.status == DownloadStatus.FAILED
                    }
                    .map { it.key }
                toRemove.forEach { key ->
                    taskMap.remove(key)
                    seenTaskIds.remove(key)
                    failedLinks.remove(key)
                }
                evictedCompleted = 0
                evictedSkipped = 0
                evictedFailed = 0
                evictedCancelled = 0
                emitSnapshotLocked()
            }
        }
    }

    private fun ensureServiceStarted() {
        runCatching {
            val intent = Intent(appContext, DownloadService::class.java).apply {
                action = DownloadService.ACTION_START
            }
            ContextCompat.startForegroundService(appContext, intent)
        }
    }

    private fun ensureProcessorRunning() {
        if (activeBatchJob?.isActive == true) return
        activeBatchJob = scope.launch {
            val downloadSemaphore = currentDownloadSemaphore()
            val childJobs = ArrayList<Job>()

            try {
                while (true) {
                    val nextLink = pendingLinks.tryReceive().getOrNull() ?: break
                    val resolveJob = launch {
                        processLink(nextLink, downloadSemaphore)
                    }
                    childJobs.add(resolveJob)
                }
                // Wait for any newly added links while active child jobs run, pruning finished jobs
                while (true) {
                    childJobs.removeAll { !it.isActive }
                    val more = pendingLinks.tryReceive().getOrNull()
                    if (more != null) {
                        childJobs.add(launch { processLink(more, downloadSemaphore) })
                        continue
                    }
                    if (childJobs.isEmpty()) break
                    childJobs.first().join()
                }
            } catch (e: CancellationException) {
                childJobs.forEach { it.cancel() }
                throw e
            } finally {
                val finalSnapshot = stateMutex.withLock {
                    activeResolvers.set(0)
                    activeDownloads.set(0)
                    val s = _snapshot.value
                    val msg = buildString {
                        append("완료 ${s.completedCount}")
                        if (s.skippedCount > 0) append(" · 중복 ${s.skippedCount}")
                        if (s.failedCount > 0) append(" · 실패 ${s.failedCount}")
                    }
                    emitSnapshotLocked(
                        isRunningOverride = false,
                        isScanningOverride = false,
                        statusOverride = if (taskMap.isNotEmpty()) msg else "대기"
                    )
                    _snapshot.value
                }
                if (!finalSnapshot.isRunning) {
                    DownloadService.notifyIdle(appContext, finalSnapshot.statusText)
                }
                settingsStore.flushPendingHistory()
            }
        }
    }

    private suspend fun processLink(link: ParsedLink, downloadSemaphore: Semaphore) {
        activeResolvers.incrementAndGet()
        updateScanStatus("분석 중: ${shortLabel(link)}")
        try {
            val resolvedLink = if (link.type == LinkType.SHORT_LINK) {
                val finalUrl = resolver.resolveShortLink(link.normalized)
                LinkParser.parseSingleUrl(finalUrl)
            } else {
                link
            }

            val settings = settingsStore.settings.value
            when (resolvedLink.type) {
                LinkType.POST -> {
                    val id = resolvedLink.statusId ?: throw IOException("게시물 ID 오류")
                    val rawItems = try {
                        resolver.resolvePost(
                            statusId = id,
                            authorHint = resolvedLink.username,
                            includeQuote = settings.includeQuotedMedia
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (isAuthOrNotFoundError(e)) {
                            if (XAuthManager.hasRequiredCookies()) {
                                updateScanStatus("세션 조회: ${shortLabel(resolvedLink)}")
                                webViewFetcher.fetchPostMedia(
                                    statusId = id,
                                    authorHint = resolvedLink.username,
                                    includeQuote = settings.includeQuotedMedia
                                )
                            } else {
                                addSyntheticFailure(
                                    link = resolvedLink,
                                    reason = "로그인 필요 · 탭하여 연동",
                                    needsLogin = true
                                )
                                return
                            }
                        } else {
                            throw e
                        }
                    }

                    val items = rawItems.filter { passesFilter(it, settings) }
                    if (items.isEmpty()) {
                        if (rawItems.isEmpty() && XAuthManager.hasRequiredCookies()) {
                            updateScanStatus("세션 재조회: ${shortLabel(resolvedLink)}")
                            val authItems = webViewFetcher.fetchPostMedia(
                                statusId = id,
                                authorHint = resolvedLink.username,
                                includeQuote = settings.includeQuotedMedia
                            ).filter { passesFilter(it, settings) }
                            if (authItems.isNotEmpty()) {
                                enqueueResolvedMedia(authItems, downloadSemaphore)
                            } else {
                                addSyntheticFailure(resolvedLink, "미디어 없음")
                            }
                        } else if (rawItems.isEmpty() && !XAuthManager.hasRequiredCookies()) {
                            addSyntheticFailure(
                                link = resolvedLink,
                                reason = "로그인 필요 · 탭하여 연동",
                                needsLogin = true
                            )
                        } else {
                            addSyntheticFailure(resolvedLink, "미디어 없음 또는 필터 제외")
                        }
                    } else {
                        enqueueResolvedMedia(items, downloadSemaphore)
                    }
                }

                LinkType.USER_MEDIA -> {
                    val username = resolvedLink.username ?: throw IOException("계정명 오류")
                    val collectedFx = ArrayList<MediaItem>()
                    var fxError: Exception? = null
                    try {
                        resolver.resolveUserMediaStream(
                            screenName = username,
                            maxPosts = settings.maxUserPosts,
                            includeQuote = settings.includeQuotedMedia,
                            onStatus = { status -> scope.launch { updateScanStatus(status) } },
                            onPage = { pageItems, postsScanned, estimated ->
                                val filtered = pageItems
                                    .filter { passesFilter(it, settings) }
                                    .map { it.copy(id = "${it.id}_user", fromUserLink = true) }
                                if (filtered.isNotEmpty()) {
                                    collectedFx.addAll(filtered)
                                }
                                val detail = if (estimated != null && estimated > 0) {
                                    "@$username · $postsScanned / $estimated · ${collectedFx.size}개"
                                } else {
                                    "@$username · $postsScanned · ${collectedFx.size}개"
                                }
                                stateMutex.withLock {
                                    emitSnapshotLocked(detailOverride = detail)
                                }
                            }
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        fxError = e
                    }

                    if (collectedFx.isNotEmpty()) {
                        enqueueResolvedMedia(collectedFx, downloadSemaphore)
                    } else if (XAuthManager.hasRequiredCookies()) {
                        val collectedWeb = ArrayList<MediaItem>()
                        updateScanStatus("@$username 세션 스캔 중")
                        webViewFetcher.fetchUserMediaStream(
                            screenName = username,
                            maxPosts = settings.maxUserPosts,
                            includeQuote = settings.includeQuotedMedia,
                            onStatus = { status -> scope.launch { updateScanStatus(status) } },
                            onPage = { pageItems, postsScanned ->
                                val filtered = pageItems
                                    .filter { passesFilter(it, settings) }
                                    .map { it.copy(id = "${it.id}_user", fromUserLink = true) }
                                if (filtered.isNotEmpty()) {
                                    collectedWeb.addAll(filtered)
                                }
                                stateMutex.withLock {
                                    emitSnapshotLocked(detailOverride = "@$username · $postsScanned · ${collectedWeb.size}개")
                                }
                            }
                        )
                        if (collectedWeb.isNotEmpty()) {
                            enqueueResolvedMedia(collectedWeb, downloadSemaphore)
                        } else {
                            addSyntheticFailure(
                                resolvedLink,
                                fxError?.message ?: "@$username 미디어 없음"
                            )
                        }
                    } else if (fxError == null || isAuthOrNotFoundError(fxError)) {
                        addSyntheticFailure(
                            link = resolvedLink,
                            reason = "로그인 필요 · 탭하여 연동",
                            needsLogin = true
                        )
                    } else {
                        throw fxError
                    }
                }

                LinkType.DIRECT_IMAGE,
                LinkType.DIRECT_VIDEO,
                LinkType.DIRECT_GIF -> {
                    val items = resolver.resolveDirect(resolvedLink)
                        .filter { passesFilter(it, settings) }
                    if (items.isNotEmpty()) {
                        enqueueResolvedMedia(items, downloadSemaphore)
                    }
                }

                else -> {
                    addSyntheticFailure(resolvedLink, "지원하지 않는 링크")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            addSyntheticFailure(link, e.message ?: "처리 실패")
        } finally {
            val remaining = activeResolvers.decrementAndGet()
            if (remaining <= 0) {
                stateMutex.withLock {
                    emitSnapshotLocked(isScanningOverride = false)
                }
            }
        }
    }

    private data class PreparedDownload(
        val originalItem: MediaItem,
        val actualItem: MediaItem,
        val tmpFile: File,
        val gifFallbackReason: String? = null
    ) {
        fun cleanup() {
            runCatching { tmpFile.delete() }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun enqueueResolvedMedia(
        items: List<MediaItem>,
        downloadSemaphore: Semaphore
    ) {
        val ordered = sortForOrderedSave(items)
        val added = ArrayList<MediaItem>()
        stateMutex.withLock {
            for (item in ordered) {
                if (seenTaskIds.add(item.id)) {
                    taskMap[item.id] = DownloadTask(
                        id = item.id,
                        media = item,
                        status = DownloadStatus.QUEUED
                    )
                    added.add(item)
                }
            }
            if (added.isNotEmpty()) {
                emitSnapshotLocked(isRunningOverride = true, isScanningOverride = false)
            }
        }
        if (added.isEmpty()) return

        val settings = settingsStore.settings.value
        val concurrency = settings.maxConcurrency.coerceIn(1, 4)

        // Sliding window: download up to `concurrency` items in parallel to temp files in cacheDir,
        // then commit them to MediaStore / SD card strictly ONE BY ONE in X upload order
        // (oldest post first, and within each post last attachment first -> newest-first views
        // show Post 0 [1,2,3,4], Post 1 [1,2,3,4] across every storage and sort mode).
        coroutineScope {
            val queue = Channel<Deferred<PreparedDownload?>>(
                capacity = (concurrency - 2).coerceAtLeast(0)
            )
            val producer = launch {
                try {
                    for (item in added) {
                        val deferred = async {
                            prepareDownload(item, settings)
                        }
                        queue.send(deferred)
                    }
                } finally {
                    queue.close()
                }
            }
            try {
                for (deferred in queue) {
                    val prepared = try {
                        deferred.await()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    } ?: continue
                    commitPreparedDownload(prepared, settings)
                }
                producer.join()
            } finally {
                producer.cancel()
                while (true) {
                    val leftover = queue.tryReceive().getOrNull() ?: break
                    if (leftover.isCompleted && !leftover.isCancelled) {
                        runCatching { leftover.getCompleted()?.cleanup() }
                    } else {
                        leftover.cancel()
                    }
                }
            }
        }
    }

    private suspend fun downloadSingleItem(item: MediaItem) {
        val settings = settingsStore.settings.value
        val prepared = prepareDownload(item, settings) ?: return
        commitPreparedDownload(prepared, settings)
    }

    private suspend fun prepareDownload(item: MediaItem, settings: UserSettings): PreparedDownload? {
        val chosenVariant = if (item.kind == MediaKind.VIDEO && item.videoVariants.isNotEmpty()) {
            VideoCodecCompat.pickBestVariant(item, settings.compatVideoCodec)
        } else {
            null
        }
        val effectiveItem = if (chosenVariant != null) {
            item.copy(
                url = chosenVariant.url,
                width = if (chosenVariant.width > 0) chosenVariant.width else item.width,
                height = if (chosenVariant.height > 0) chosenVariant.height else item.height,
                bitrate = chosenVariant.bitrate
            )
        } else {
            item
        }

        val shouldConvertGif = effectiveItem.kind == MediaKind.GIF &&
            settings.convertGifToGif &&
            (effectiveItem.fileName.endsWith(".mp4", ignoreCase = true) || effectiveItem.url.contains(".mp4", ignoreCase = true))
        val targetItem = if (shouldConvertGif) {
            val gifName = if (effectiveItem.fileName.endsWith(".mp4", ignoreCase = true)) {
                effectiveItem.fileName.replace(Regex("\\.mp4$", RegexOption.IGNORE_CASE), ".gif")
            } else {
                "${effectiveItem.fileName.substringBeforeLast('.')}.gif"
            }
            effectiveItem.copy(
                fileName = gifName,
                mimeType = "image/gif"
            )
        } else {
            effectiveItem
        }

        if (settings.skipDuplicates) {
            val existing = saver.findExistingUri(targetItem, settings)
            if (existing != null) {
                stateMutex.withLock {
                    taskMap[item.id] = DownloadTask(
                        id = item.id,
                        media = targetItem.copy(videoVariants = emptyList()),
                        status = DownloadStatus.SKIPPED,
                        progress = 100,
                        savedUri = existing.toString()
                    )
                    emitSnapshotLocked()
                }
                return null
            }
        }

        activeDownloads.incrementAndGet()
        stateMutex.withLock {
            taskMap[item.id] = (taskMap[item.id] ?: DownloadTask(item.id, targetItem)).copy(
                media = targetItem,
                status = DownloadStatus.DOWNLOADING,
                progress = 0,
                errorMessage = null
            )
            emitSnapshotLocked(
                isRunningOverride = true,
                detailOverride = "@${targetItem.username} · ${targetItem.fileName}"
            )
        }

        val urlsToTry = if (effectiveItem.kind == MediaKind.VIDEO && effectiveItem.videoVariants.isNotEmpty()) {
            VideoCodecCompat.buildCandidateUrls(effectiveItem, chosenVariant, settings.compatVideoCodec)
        } else {
            listOfNotNull(effectiveItem.url, effectiveItem.fallbackUrl).distinct()
        }
        var lastError: Exception? = null
        val currentJob = coroutineContext[Job]

        try {
            appContext.cacheDir.mkdirs()
            val token = "${item.id.hashCode().toUInt()}_${System.nanoTime()}"

            for ((idx, candidateUrl) in urlsToTry.withIndex()) {
                val tmpDownload = File(appContext.cacheDir, "xdrop_ord_$token.tmp")
                var tmpGif: File? = null
                var handedOff = false
                try {
                    val reqBuilder = Request.Builder()
                        .url(candidateUrl)
                        .header("User-Agent", XMediaResolver.USER_AGENT)
                        .header("Referer", "https://x.com/")
                    if (candidateUrl.contains("twimg.com", ignoreCase = true) ||
                        candidateUrl.contains("x.com", ignoreCase = true)
                    ) {
                        XAuthManager.getCookieHeader("https://x.com")?.let { cookie ->
                            reqBuilder.header("Cookie", cookie)
                        }
                    }
                    val req = reqBuilder.get().build()

                    resolver.httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            throw IOException("다운로드 실패 (HTTP ${resp.code})")
                        }
                        val body = resp.body ?: throw IOException("빈 응답")
                        val total = body.contentLength()
                        val resolvedMime = resp.header("Content-Type")
                            ?.substringBefore(';')
                            ?.trim()
                            ?.takeIf { it.startsWith("image/") || it.startsWith("video/") }
                            ?: effectiveItem.mimeType

                        val isActuallyMp4 = resolvedMime.startsWith("video/") ||
                            candidateUrl.contains(".mp4", ignoreCase = true)
                        val maxDlPct = if (shouldConvertGif && isActuallyMp4) 40 else 90

                        FileOutputStream(tmpDownload).use { out ->
                            val buffer = ByteArray(32 * 1024)
                            var readBytes = 0L
                            var lastEmit = 0L
                            val input = body.byteStream()
                            while (true) {
                                if (currentJob?.isActive == false) {
                                    throw CancellationException("취소")
                                }
                                val count = input.read(buffer)
                                if (count == -1) break
                                out.write(buffer, 0, count)
                                readBytes += count
                                val now = System.currentTimeMillis()
                                if (now - lastEmit >= 350L) {
                                    lastEmit = now
                                    val pct = if (total > 0) {
                                        ((readBytes * maxDlPct) / total).toInt().coerceIn(0, maxDlPct)
                                    } else {
                                        maxDlPct / 2
                                    }
                                    updateTaskProgress(item.id, pct, readBytes, total)
                                }
                            }
                            out.flush()
                        }

                        if (shouldConvertGif && isActuallyMp4) {
                            val gifFile = File(appContext.cacheDir, "xdrop_gif_$token.gif")
                            tmpGif = gifFile
                            var gifFallbackReason: String? = null
                            val converted = try {
                                gifConvertSemaphore.withPermit {
                                    Mp4ToGifConverter.convertToFile(tmpDownload, gifFile) { pct ->
                                        if (currentJob?.isActive == false) {
                                            throw CancellationException("취소")
                                        }
                                        val mapped = (40 + (pct * 50) / 100).coerceIn(40, 90)
                                        updateTaskProgress(item.id, mapped, tmpDownload.length(), tmpDownload.length())
                                    }
                                }
                                val ok = gifFile.exists() && gifFile.length() > 0L
                                if (!ok) gifFallbackReason = "빈 GIF 출력"
                                ok
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                gifFallbackReason = (e.message ?: e.javaClass.simpleName).take(160)
                                false
                            }

                            if (converted) {
                                runCatching { tmpDownload.delete() }
                                handedOff = true
                                return PreparedDownload(
                                    originalItem = item,
                                    actualItem = targetItem,
                                    tmpFile = gifFile,
                                    gifFallbackReason = null
                                )
                            } else {
                                runCatching { gifFile.delete() }
                                val fallbackMp4Item = effectiveItem.copy(
                                    mimeType = if (resolvedMime.startsWith("video/")) resolvedMime else "video/mp4"
                                )
                                handedOff = true
                                return PreparedDownload(
                                    originalItem = item,
                                    actualItem = fallbackMp4Item,
                                    tmpFile = tmpDownload,
                                    gifFallbackReason = gifFallbackReason
                                )
                            }
                        } else {
                            val matchedVariant = effectiveItem.videoVariants.firstOrNull { it.url == candidateUrl }
                            val directItem = if (matchedVariant != null) {
                                effectiveItem.copy(
                                    url = matchedVariant.url,
                                    width = if (matchedVariant.width > 0) matchedVariant.width else effectiveItem.width,
                                    height = if (matchedVariant.height > 0) matchedVariant.height else effectiveItem.height,
                                    bitrate = matchedVariant.bitrate,
                                    mimeType = resolvedMime
                                )
                            } else {
                                effectiveItem.copy(mimeType = resolvedMime)
                            }
                            handedOff = true
                            return PreparedDownload(
                                originalItem = item,
                                actualItem = directItem,
                                tmpFile = tmpDownload,
                                gifFallbackReason = null
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    if (!handedOff) {
                        runCatching { tmpDownload.delete() }
                        runCatching { tmpGif?.delete() }
                    }
                    throw e
                } catch (e: Exception) {
                    if (!handedOff) {
                        runCatching { tmpDownload.delete() }
                        runCatching { tmpGif?.delete() }
                    }
                    lastError = e
                    if (idx == urlsToTry.lastIndex) throw e
                }
            }
            throw lastError ?: IOException("다운로드 실패")
        } catch (e: CancellationException) {
            stateMutex.withLock {
                taskMap[item.id] = (taskMap[item.id] ?: DownloadTask(item.id, item))
                    .copy(status = DownloadStatus.CANCELLED)
                emitSnapshotLocked()
            }
            throw e
        } catch (e: Exception) {
            stateMutex.withLock {
                taskMap[item.id] = (taskMap[item.id] ?: DownloadTask(item.id, item)).copy(
                    status = DownloadStatus.FAILED,
                    errorMessage = e.message ?: "다운로드 실패"
                )
                emitSnapshotLocked()
            }
            return null
        } finally {
            activeDownloads.decrementAndGet()
        }
    }

    private suspend fun commitPreparedDownload(
        prepared: PreparedDownload,
        settings: UserSettings
    ) {
        val item = prepared.originalItem
        val actualItem = prepared.actualItem
        val gifFallbackReason = prepared.gifFallbackReason
        try {
            val saved = prepared.tmpFile.inputStream().use { input ->
                saver.saveStream(
                    item = actualItem,
                    settings = settings,
                    inputStream = input,
                    totalBytes = prepared.tmpFile.length()
                ) { read, len ->
                    val pct = if (len > 0) (90 + ((read * 10) / len).toInt()).coerceIn(90, 100) else 95
                    updateTaskProgress(item.id, pct, read, len)
                }
            }

            val finalQualityLabel = if (gifFallbackReason != null) {
                "MP4 · 변환실패($gifFallbackReason)"
            } else {
                actualItem.qualityLabel
            }

            stateMutex.withLock {
                taskMap[item.id] = DownloadTask(
                    id = item.id,
                    media = actualItem.copy(videoVariants = emptyList()),
                    status = DownloadStatus.COMPLETED,
                    progress = 100,
                    bytesDownloaded = saved.bytesWritten,
                    totalBytes = saved.bytesWritten,
                    savedUri = saved.uri.toString(),
                    errorMessage = gifFallbackReason?.let { "GIF 변환 실패: $it" }
                )
                emitSnapshotLocked()
            }

            settingsStore.addHistory(
                HistoryEntry(
                    id = item.id,
                    fileName = actualItem.fileName,
                    username = actualItem.username,
                    kind = actualItem.kind,
                    qualityLabel = finalQualityLabel,
                    savedUri = saved.uri.toString(),
                    sourceUrl = actualItem.sourceUrl,
                    thumbnailUrl = actualItem.thumbnailUrl,
                    sizeBytes = saved.bytesWritten
                )
            )
        } catch (e: CancellationException) {
            stateMutex.withLock {
                taskMap[item.id] = (taskMap[item.id] ?: DownloadTask(item.id, item))
                    .copy(status = DownloadStatus.CANCELLED)
                emitSnapshotLocked()
            }
            throw e
        } catch (e: Exception) {
            stateMutex.withLock {
                taskMap[item.id] = (taskMap[item.id] ?: DownloadTask(item.id, item)).copy(
                    status = DownloadStatus.FAILED,
                    errorMessage = e.message ?: "저장 실패"
                )
                emitSnapshotLocked()
            }
        } finally {
            prepared.cleanup()
        }
    }

    private val lastProgressEmitAt = java.util.concurrent.atomic.AtomicLong(0L)

    private fun updateTaskProgress(taskId: String, progress: Int, read: Long, total: Long) {
        val now = System.currentTimeMillis()
        if (now - lastProgressEmitAt.get() < 350L) return
        if (!stateMutex.tryLock()) return
        try {
            val existing = taskMap[taskId] ?: return
            if (existing.status != DownloadStatus.DOWNLOADING) return
            lastProgressEmitAt.set(now)
            val updated = existing.copy(
                progress = progress,
                bytesDownloaded = read,
                totalBytes = total
            )
            taskMap[taskId] = updated
            _snapshot.update { snap ->
                snap.copy(
                    tasks = snap.tasks.map { if (it.id == taskId) updated else it }
                )
            }
        } finally {
            stateMutex.unlock()
        }
    }

    private suspend fun updateScanStatus(text: String) {
        stateMutex.withLock {
            emitSnapshotLocked(
                isRunningOverride = true,
                isScanningOverride = true,
                statusOverride = text
            )
        }
    }

    private suspend fun addSyntheticFailure(
        link: ParsedLink,
        reason: String,
        needsLogin: Boolean = false
    ) {
        val fakeId = "err_${link.normalized.hashCode().toUInt()}"
        val fakeMedia = MediaItem(
            id = fakeId,
            url = link.normalized,
            kind = MediaKind.IMAGE,
            fileName = shortLabel(link),
            mimeType = "text/plain",
            username = link.username ?: "x",
            sourceUrl = link.original
        )
        failedLinks[fakeId] = link
        stateMutex.withLock {
            taskMap[fakeId] = DownloadTask(
                id = fakeId,
                media = fakeMedia,
                status = DownloadStatus.FAILED,
                errorMessage = reason,
                needsLogin = needsLogin
            )
            emitSnapshotLocked()
        }
    }

    private fun isAuthOrNotFoundError(e: Exception): Boolean {
        val msg = e.message.orEmpty()
        return msg.contains("404") ||
            msg.contains("401") ||
            msg.contains("403") ||
            msg.contains("찾을 수 없습니다") ||
            msg.contains("비공개") ||
            msg.contains("접근이 제한")
    }

    private fun passesFilter(item: MediaItem, settings: UserSettings): Boolean {
        return when (item.kind) {
            MediaKind.IMAGE -> settings.includeImages
            MediaKind.VIDEO -> settings.includeVideos
            MediaKind.GIF -> settings.includeGifs
        }
    }

    private fun pruneOldTasksLocked() {
        if (taskMap.size <= MAX_RETAINED_TASKS) return
        val firstPass = taskMap.entries.iterator()
        while (taskMap.size > MAX_RETAINED_TASKS && firstPass.hasNext()) {
            val entry = firstPass.next()
            when (entry.value.status) {
                DownloadStatus.COMPLETED -> {
                    evictedCompleted++
                    seenTaskIds.remove(entry.key)
                    firstPass.remove()
                }
                DownloadStatus.SKIPPED -> {
                    evictedSkipped++
                    seenTaskIds.remove(entry.key)
                    firstPass.remove()
                }
                else -> Unit
            }
        }
        if (taskMap.size <= MAX_RETAINED_TASKS) return
        val secondPass = taskMap.entries.iterator()
        while (taskMap.size > MAX_RETAINED_TASKS && secondPass.hasNext()) {
            val entry = secondPass.next()
            when (entry.value.status) {
                DownloadStatus.FAILED -> {
                    evictedFailed++
                    seenTaskIds.remove(entry.key)
                    failedLinks.remove(entry.key)
                    secondPass.remove()
                }
                DownloadStatus.CANCELLED -> {
                    evictedCancelled++
                    seenTaskIds.remove(entry.key)
                    failedLinks.remove(entry.key)
                    secondPass.remove()
                }
                else -> Unit
            }
        }
    }

    private fun emitSnapshotLocked(
        isRunningOverride: Boolean? = null,
        isScanningOverride: Boolean? = null,
        statusOverride: String? = null,
        detailOverride: String? = null
    ) {
        pruneOldTasksLocked()
        val allValues = taskMap.values
        val total = allValues.size + evictedCompleted + evictedSkipped + evictedFailed + evictedCancelled
        var completed = evictedCompleted
        var skipped = evictedSkipped
        var failed = evictedFailed
        var queued = 0
        val skipForVisible = (allValues.size - MAX_VISIBLE_TASKS).coerceAtLeast(0)
        val visible = ArrayList<DownloadTask>(minOf(allValues.size, MAX_VISIBLE_TASKS))
        var idx = 0
        for (t in allValues) {
            when (t.status) {
                DownloadStatus.COMPLETED -> completed++
                DownloadStatus.SKIPPED -> skipped++
                DownloadStatus.FAILED -> failed++
                DownloadStatus.QUEUED, DownloadStatus.DOWNLOADING -> queued++
                else -> Unit
            }
            if (idx >= skipForVisible) {
                visible.add(t)
            }
            idx++
        }
        visible.reverse()

        val scanning = isScanningOverride ?: (activeResolvers.get() > 0)
        val running = isRunningOverride ?: (scanning || activeDownloads.get() > 0 || queued > 0)
        val defaultStatus = when {
            scanning -> _snapshot.value.statusText.ifBlank { "링크 스캔 중..." }
            running -> "다운로드 중 · 완료 $completed / $total"
            total > 0 -> "완료 $completed · 건너뜀 $skipped · 실패 $failed"
            else -> "대기 중"
        }

        _snapshot.value = _snapshot.value.copy(
            isRunning = running,
            isScanning = scanning,
            statusText = statusOverride ?: defaultStatus,
            activeDetail = detailOverride ?: _snapshot.value.activeDetail,
            totalFound = total,
            completedCount = completed,
            skippedCount = skipped,
            failedCount = failed,
            queuedCount = queued,
            tasks = visible
        )
    }

    private fun shortLabel(link: ParsedLink): String {
        return when (link.type) {
            LinkType.USER_MEDIA -> "@${link.username ?: "user"}"
            LinkType.POST -> "게시물 ${link.statusId?.takeLast(6) ?: ""}"
            else -> link.normalized.substringAfterLast('/').take(28).ifBlank { link.type.label }
        }
    }

    companion object {
        private const val MAX_VISIBLE_TASKS = 200
        private const val MAX_RETAINED_TASKS = 1000

        private val ATTACHMENT_INDEX_REGEX = Regex("""_(\d+)(?:_gif)?\.[A-Za-z0-9]+$""")

        private fun extractAttachmentIndex(fileName: String): Int {
            return ATTACHMENT_INDEX_REGEX.find(fileName)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        }

        /**
         * Sorts ALL media items (photos, videos, GIFs) so the oldest post is saved first and the
         * newest post is saved last, and within each post the last attachment is saved first and
         * attachment #1 is saved last. That guarantees newest-first views (Samsung Gallery,
         * SD card SAF, My Files, Queue, History) all show Post 0 [1,2,3,4], Post 1 [1,2,3,4].
         */
        internal fun sortForOrderedSave(items: List<MediaItem>): List<MediaItem> {
            return items.sortedWith(
                compareBy<MediaItem>(
                    { if (it.uploadedAtMs > 0L) it.uploadedAtMs else Long.MAX_VALUE },
                    { it.statusId?.toLongOrNull() ?: Long.MAX_VALUE },
                    { -extractAttachmentIndex(it.fileName) }
                )
            )
        }

        @Volatile
        private var instance: DownloadEngine? = null

        fun get(context: Context): DownloadEngine {
            return instance ?: synchronized(this) {
                instance ?: DownloadEngine(context.applicationContext).also { instance = it }
            }
        }
    }
}
