package com.xdrop.downloader.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.lang.ref.WeakReference

object ThumbnailLoader {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val decodeSemaphore = Semaphore(2)
    private val cache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val httpClient = XMediaResolver.defaultClient()

    fun load(
        context: Context,
        imageView: ImageView,
        savedUri: String?,
        remoteUrl: String?,
        isVideo: Boolean,
        sizePx: Int = 160
    ) {
        val rawKey = savedUri ?: remoteUrl ?: return
        val key = if (sizePx == 160) rawKey else "$rawKey#$sizePx"
        imageView.tag = key
        val cached = synchronized(cache) { cache.get(key) }
        if (cached != null && !cached.isRecycled) {
            imageView.setImageBitmap(cached)
            return
        }

        val appContext = context.applicationContext
        val imageViewRef = WeakReference(imageView)
        scope.launch {
            val bitmap = decodeSemaphore.withPermit {
                // Skip decode if view was GC'd or RecyclerView recycled it for another item
                val currentView = imageViewRef.get() ?: return@withPermit null
                if (currentView.tag != key) return@withPermit null
                try {
                    loadFromLocal(appContext, savedUri, isVideo, sizePx)
                        ?: loadFromRemote(remoteUrl, sizePx)
                } catch (_: OutOfMemoryError) {
                    synchronized(cache) { cache.evictAll() }
                    null
                } catch (_: Throwable) {
                    null
                }
            }

            if (bitmap != null && !bitmap.isRecycled) {
                synchronized(cache) { cache.put(key, bitmap) }
                withContext(Dispatchers.Main) {
                    val target = imageViewRef.get()
                    if (target != null && target.tag == key && !bitmap.isRecycled) {
                        target.setImageBitmap(bitmap)
                    }
                }
            }
        }
    }

    private fun loadFromLocal(
        context: Context,
        uriString: String?,
        isVideo: Boolean,
        sizePx: Int
    ): Bitmap? {
        if (uriString.isNullOrBlank()) return null
        val uri = Uri.parse(uriString)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.scheme == "content") {
            context.contentResolver.loadThumbnail(uri, Size(sizePx, sizePx), null)
        } else if (isVideo && uri.scheme == "file") {
            val path = uri.path ?: return null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ThumbnailUtils.createVideoThumbnail(File(path), Size(sizePx, sizePx), null)
            } else {
                @Suppress("DEPRECATION")
                ThumbnailUtils.createVideoThumbnail(path, MediaStore.Images.Thumbnails.MINI_KIND)
            }
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, sizePx, sizePx)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
        }
    }

    private fun loadFromRemote(url: String?, sizePx: Int): Bitmap? {
        if (url.isNullOrBlank()) return null
        val req = Request.Builder()
            .url(url.replace("name=orig", "name=small"))
            .header("User-Agent", XMediaResolver.USER_AGENT)
            .get()
            .build()
        return httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val bytes = resp.body?.bytes() ?: return@use null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val sample = calculateInSampleSize(bounds.outWidth, bounds.outHeight, sizePx, sizePx)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }
    }

    private fun calculateInSampleSize(w: Int, h: Int, reqW: Int, reqH: Int): Int {
        var sample = 1
        if (h > reqH || w > reqW) {
            val halfH = h / 2
            val halfW = w / 2
            while ((halfH / sample) >= reqH && (halfW / sample) >= reqW) {
                sample *= 2
            }
        }
        return sample
    }
}
