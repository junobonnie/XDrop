package com.xdrop.downloader.core

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

/**
 * Converts X's looping H.264 MP4 GIF files into real GIF89a files on-device
 * preserving original resolution and framerate (with high-quality per-frame palettes).
 */
object Mp4ToGifConverter {

    private const val MAX_DIM = 960
    private const val MAX_FRAMES = 300
    private const val DEFAULT_FPS = 15.0

    fun convertToFile(
        inputMp4: File,
        outputGif: File,
        onProgress: (percent: Int) -> Unit = {}
    ) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(inputMp4.absolutePath)

            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val srcWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val srcHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val frameCountMeta = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                    ?.toIntOrNull() ?: 0
            } else {
                0
            }
            val fpsMeta = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                ?.toDoubleOrNull() ?: 0.0

            require(srcWidth > 0 && srcHeight > 0 && durationMs > 0L) {
                "유효하지 않은 GIF 동영상입니다."
            }

            // Keep exact original resolution unless larger than MAX_DIM to prevent OOM
            val scale = if (maxOf(srcWidth, srcHeight) > MAX_DIM) {
                MAX_DIM.toDouble() / maxOf(srcWidth, srcHeight).toDouble()
            } else {
                1.0
            }
            val outW = (srcWidth * scale).roundToInt().coerceAtLeast(2)
            val outH = (srcHeight * scale).roundToInt().coerceAtLeast(2)

            val durationSec = durationMs / 1000.0
            val estFps = when {
                fpsMeta in 4.0..60.0 -> fpsMeta
                frameCountMeta > 1 && durationSec > 0.05 -> (frameCountMeta / durationSec).coerceIn(5.0, 30.0)
                else -> DEFAULT_FPS
            }

            val useFrameIndex = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && frameCountMeta > 1
            val totalFramesRaw = if (useFrameIndex) {
                frameCountMeta
            } else {
                (durationSec * estFps).roundToInt().coerceAtLeast(1)
            }
            val step = ((totalFramesRaw + MAX_FRAMES - 1) / MAX_FRAMES).coerceAtLeast(1)
            val sampledCount = ((totalFramesRaw + step - 1) / step).coerceAtLeast(1)
            val delayCs = ((durationMs.toDouble() / sampledCount) / 10.0)
                .roundToInt()
                .coerceIn(2, 100)

            BufferedOutputStream(FileOutputStream(outputGif), 64 * 1024).use { bos ->
                val encoder = GifEncoder(bos, outW, outH, loopCount = 0)
                val pixels = IntArray(outW * outH)
                var written = 0

                if (useFrameIndex) {
                    var i = 0
                    while (i < frameCountMeta && written < MAX_FRAMES) {
                        val rawBmp = runCatching {
                            if (scale < 0.999) {
                                retriever.getScaledFrameAtTime(
                                    ((i.toLong() * durationMs * 1000L) / frameCountMeta.coerceAtLeast(1)),
                                    MediaMetadataRetriever.OPTION_CLOSEST,
                                    outW,
                                    outH
                                )
                            } else {
                                retriever.getFrameAtIndex(i)
                            }
                        }.getOrNull()

                        if (rawBmp != null) {
                            encodeFrame(rawBmp, outW, outH, pixels, encoder, delayCs)
                            written++
                            onProgress(((written * 100) / sampledCount).coerceIn(1, 99))
                        }
                        i += step
                    }
                } else {
                    val intervalUs = ((durationMs * 1000L) / sampledCount.coerceAtLeast(1)).coerceAtLeast(16_000L)
                    for (k in 0 until sampledCount) {
                        val timeUs = (k * intervalUs).coerceAtMost((durationMs * 1000L).coerceAtLeast(0L))
                        val rawBmp = runCatching {
                            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                        }.getOrNull()
                        if (rawBmp != null) {
                            encodeFrame(rawBmp, outW, outH, pixels, encoder, delayCs)
                            written++
                            onProgress(((written * 100) / sampledCount).coerceIn(1, 99))
                        }
                    }
                }

                check(written > 0) { "GIF 프레임을 추출하지 못했습니다." }
                encoder.finish()
            }
            onProgress(100)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun encodeFrame(
        rawBmp: Bitmap,
        outW: Int,
        outH: Int,
        pixels: IntArray,
        encoder: GifEncoder,
        delayCs: Int
    ) {
        val scaled = if (rawBmp.width != outW || rawBmp.height != outH) {
            Bitmap.createScaledBitmap(rawBmp, outW, outH, true).also { rawBmp.recycle() }
        } else {
            rawBmp
        }
        val argb = if (scaled.config == Bitmap.Config.ARGB_8888) {
            scaled
        } else {
            scaled.copy(Bitmap.Config.ARGB_8888, false).also { scaled.recycle() }
        }
        try {
            argb.getPixels(pixels, 0, outW, 0, 0, outW, outH)
            encoder.addFrame(pixels, delayCs, useDithering = true)
        } finally {
            argb.recycle()
        }
    }
}
