package com.xdrop.downloader.core

import android.media.MediaCodecList
import android.os.Build
import com.xdrop.downloader.data.MediaItem
import com.xdrop.downloader.data.VideoVariantOption

/**
 * Selects the highest-quality MP4 video variant compatible with Android / Samsung Gallery decoders.
 *
 * X serves 4K@60fps videos (e.g. 2160x3840 / 3840x2160, tag=29) encoded as H.264 High Level 5.2
 * (`avc1.640034`), which many Galaxy devices reject with "지원하지 않는 동영상 코덱" even though
 * 1080p (`avc1.640032`) / 720p (`avc1.640020`) MP4 variants play cleanly.
 */
object VideoCodecCompat {
    private const val MAX_COMPAT_LONG_SIDE = 1920
    private const val MAX_COMPAT_SHORT_SIDE = 1088 // macroblock-aligned 1080

    private val sortedDescending = compareByDescending<VideoVariantOption> { it.bitrate }
        .thenByDescending { it.width.toLong() * it.height.toLong() }

    private val hardwareAvcCaps by lazy {
        runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            list.filter { info ->
                if (info.isEncoder) return@filter false
                val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    val lower = info.name.lowercase()
                    !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.")
                }
                isHw && info.supportedTypes.any { it.equals("video/avc", ignoreCase = true) }
            }.mapNotNull { info ->
                runCatching { info.getCapabilitiesForType("video/avc")?.videoCapabilities }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    fun pickBestVariant(
        item: MediaItem,
        compatMode: Boolean,
        isHardwareSizeSupported: (width: Int, height: Int) -> Boolean = ::isAvcHardwareSizeSupported
    ): VideoVariantOption? {
        val variants = item.videoVariants
        if (variants.isEmpty()) return null
        val ordered = variants.sortedWith(sortedDescending)
        if (!compatMode) return ordered.first()

        // Prefer H.264 <= 1080p supported by the device's hardware AVC decoder.
        ordered.firstOrNull { v ->
            isCompatCodec(v) && isWithin1080p(v) && supportsSize(v, isHardwareSizeSupported)
        }?.let { return it }

        // Next: H.264 <= 1080p even if hardware capability query could not verify.
        ordered.firstOrNull { v ->
            isCompatCodec(v) && isWithin1080p(v)
        }?.let { return it }

        // Next: any codec <= 1080p.
        ordered.firstOrNull { v ->
            isWithin1080p(v)
        }?.let { return it }

        // Next: any variant whose resolution is explicitly supported by hardware AVC.
        ordered.firstOrNull { v ->
            supportsSize(v, isHardwareSizeSupported)
        }?.let { return it }

        // Last resort: smallest resolution variant so we minimize decoder failures.
        return ordered.minWithOrNull(
            compareBy<VideoVariantOption>(
                {
                    val area = it.width.toLong() * it.height.toLong()
                    if (area > 0L) area else Long.MAX_VALUE
                },
                { it.bitrate }
            )
        ) ?: ordered.first()
    }

    fun buildCandidateUrls(
        item: MediaItem,
        chosen: VideoVariantOption?,
        compatMode: Boolean
    ): List<String> {
        val ordered = ArrayList<String>()
        if (chosen != null) ordered.add(chosen.url)
        if (item.videoVariants.isNotEmpty()) {
            val rest = item.videoVariants
                .filter { it.url != chosen?.url }
                .filter { !compatMode || isWithin1080p(it) }
                .sortedWith(sortedDescending)
            rest.forEach { ordered.add(it.url) }
        }
        ordered.add(item.url)
        if (item.fallbackUrl != null) ordered.add(item.fallbackUrl)
        return ordered.distinct()
    }

    fun isCompatCodec(v: VideoVariantOption): Boolean {
        val c = v.codec.lowercase()
        val u = v.url.lowercase()
        if (c.isBlank()) {
            return !u.contains("/hvc1/") && !u.contains("/hev1/") &&
                !u.contains("/av01/") && !u.contains("/vp09/")
        }
        return c == "h264" || c.startsWith("avc")
    }

    fun isWithin1080p(v: VideoVariantOption): Boolean {
        if (v.width <= 0 || v.height <= 0) return true
        val longSide = maxOf(v.width, v.height)
        val shortSide = minOf(v.width, v.height)
        return longSide <= MAX_COMPAT_LONG_SIDE && shortSide <= MAX_COMPAT_SHORT_SIDE
    }

    private fun supportsSize(
        v: VideoVariantOption,
        checker: (Int, Int) -> Boolean
    ): Boolean {
        if (v.width <= 0 || v.height <= 0) return true
        return checker(v.width, v.height)
    }

    fun isAvcHardwareSizeSupported(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return true
        return runCatching {
            val capsList = hardwareAvcCaps
            if (capsList.isEmpty()) return@runCatching true
            capsList.any { caps ->
                runCatching { caps.isSizeSupported(width, height) }.getOrDefault(false)
            }
        }.getOrDefault(true)
    }
}
