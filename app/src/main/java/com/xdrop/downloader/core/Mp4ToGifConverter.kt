package com.xdrop.downloader.core

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * Converts X's looping H.264 MP4 GIF files into real GIF89a files on-device.
 * Uses multi-strategy frame extraction so it works across Android/One UI devices:
 *  1. MediaMetadataRetriever (kept-open FileDescriptor or path): getFrameAtIndex -> OPTION_CLOSEST -> OPTION_CLOSEST_SYNC
 *  2. MediaExtractor + MediaCodec (getOutputImage YUV_420_888 or getOutputBuffer NV12/NV21/I420 -> ARGB)
 */
object Mp4ToGifConverter {

    private const val MAX_DIM = 960
    private const val MAX_FRAMES = 300
    private const val DEFAULT_FPS = 15.0
    private const val CODEC_TIMEOUT_US = 10_000L
    private const val MAX_IDLE_AFTER_EOS = 120
    private const val MAX_DEMUX_BYTES = 64L * 1024L * 1024L

    fun convertToFile(
        inputMp4: File,
        outputGif: File,
        onProgress: (percent: Int) -> Unit = {}
    ) {
        val errors = ArrayList<String>(3)

        // Layer 1: MediaMetadataRetriever (kept-open fd / path)
        try {
            val count = convertViaRetriever(inputMp4, outputGif, onProgress)
            if (count > 0) return
            errors.add("MMR:0")
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            errors.add("MMR:${e.message?.take(20) ?: e.javaClass.simpleName}")
        }
        runCatching { outputGif.delete() }

        // Layer 2: MediaExtractor + MediaCodec
        try {
            val count = convertViaMediaCodec(inputMp4, outputGif, forceFlexible = false, onProgress = onProgress)
            if (count > 0) return
            runCatching { outputGif.delete() }
            val countFlex = convertViaMediaCodec(inputMp4, outputGif, forceFlexible = true, onProgress = onProgress)
            if (countFlex > 0) return
            errors.add("ME:0")
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            errors.add("ME:${e.message?.take(20) ?: e.javaClass.simpleName}")
        }
        runCatching { outputGif.delete() }

        // Layer 3: Pure-Kotlin SimpleMp4Demuxer -> Annex-B H.264 -> MediaCodec
        try {
            val count = convertViaSimpleDemuxer(inputMp4, outputGif, onProgress)
            if (count > 0) return
            errors.add("DMX:0")
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            errors.add("DMX:${e.message?.take(20) ?: e.javaClass.simpleName}")
        }
        runCatching { outputGif.delete() }

        val diag = fileDiagnostics(inputMp4)
        throw IllegalStateException("${errors.joinToString(" | ")} [$diag]")
    }

    private fun fileDiagnostics(file: File): String {
        val size = file.length()
        val hdr = runCatching {
            val buf = ByteArray(12)
            val n = FileInputStream(file).use { it.read(buf) }
            if (n <= 0) "empty" else buf.take(n).joinToString("") { "%02x".format(it) }
        }.getOrDefault("err")
        return "sz=$size hdr=$hdr"
    }

    private fun convertViaRetriever(
        inputMp4: File,
        outputGif: File,
        onProgress: (Int) -> Unit
    ): Int {
        val retriever = MediaMetadataRetriever()
        var fis: FileInputStream? = null
        try {
            try {
                fis = FileInputStream(inputMp4)
                retriever.setDataSource(fis.fd, 0L, inputMp4.length())
            } catch (_: Exception) {
                runCatching { fis?.close() }
                fis = null
                retriever.setDataSource(inputMp4.absolutePath)
            }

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

            if (srcWidth <= 0 || srcHeight <= 0) {
                throw IllegalStateException("해상도 0")
            }

            val scale = computeScale(srcWidth, srcHeight)
            val outW = (srcWidth * scale).roundToInt().coerceAtLeast(2)
            val outH = (srcHeight * scale).roundToInt().coerceAtLeast(2)

            val durationSec = if (durationMs > 0L) durationMs / 1000.0 else 0.0
            val estFps = when {
                fpsMeta in 4.0..60.0 -> fpsMeta
                frameCountMeta > 1 && durationSec > 0.05 -> (frameCountMeta / durationSec).coerceIn(5.0, 30.0)
                else -> DEFAULT_FPS
            }

            val hasFrameIndex = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && frameCountMeta > 1
            val totalFramesRaw = when {
                hasFrameIndex -> frameCountMeta
                durationSec > 0.0 -> (durationSec * estFps).roundToInt().coerceAtLeast(1)
                else -> 1
            }
            val step = ((totalFramesRaw + MAX_FRAMES - 1) / MAX_FRAMES).coerceAtLeast(1)
            val sampledCount = ((totalFramesRaw + step - 1) / step).coerceAtLeast(1)
            val delayCs = if (durationMs > 0L) {
                ((durationMs.toDouble() / sampledCount) / 10.0).roundToInt().coerceIn(2, 100)
            } else {
                (100.0 / DEFAULT_FPS).roundToInt().coerceIn(2, 100)
            }

            val modes = buildList {
                if (hasFrameIndex && scale >= 0.999) add(ExtractMode.FRAME_INDEX)
                if (durationMs > 0L) {
                    add(ExtractMode.TIME_CLOSEST)
                    add(ExtractMode.TIME_SYNC)
                }
            }

            for (mode in modes) {
                val written = writeWithMode(
                    retriever = retriever,
                    mode = mode,
                    outputGif = outputGif,
                    outW = outW,
                    outH = outH,
                    scale = scale,
                    durationMs = durationMs,
                    frameCountMeta = frameCountMeta,
                    step = step,
                    sampledCount = sampledCount,
                    delayCs = delayCs,
                    onProgress = onProgress
                )
                if (written > 0) {
                    onProgress(100)
                    return written
                }
                runCatching { outputGif.delete() }
            }
            return 0
        } finally {
            runCatching { retriever.release() }
            runCatching { fis?.close() }
        }
    }

    private enum class ExtractMode { FRAME_INDEX, TIME_CLOSEST, TIME_SYNC }

    private fun writeWithMode(
        retriever: MediaMetadataRetriever,
        mode: ExtractMode,
        outputGif: File,
        outW: Int,
        outH: Int,
        scale: Double,
        durationMs: Long,
        frameCountMeta: Int,
        step: Int,
        sampledCount: Int,
        delayCs: Int,
        onProgress: (Int) -> Unit
    ): Int {
        var written = 0
        BufferedOutputStream(FileOutputStream(outputGif), 64 * 1024).use { bos ->
            val encoder = GifEncoder(bos, outW, outH, loopCount = 0)
            val pixels = IntArray(outW * outH)

            when (mode) {
                ExtractMode.FRAME_INDEX -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        var i = 0
                        while (i < frameCountMeta && written < MAX_FRAMES) {
                            val rawBmp = runCatching { retriever.getFrameAtIndex(i) }.getOrNull()
                            if (rawBmp != null && encodeFrame(rawBmp, outW, outH, pixels, encoder, delayCs)) {
                                written++
                                onProgress(((written * 100) / sampledCount).coerceIn(1, 99))
                            }
                            i += step
                        }
                    }
                }

                ExtractMode.TIME_CLOSEST, ExtractMode.TIME_SYNC -> {
                    val option = if (mode == ExtractMode.TIME_CLOSEST) {
                        MediaMetadataRetriever.OPTION_CLOSEST
                    } else {
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    }
                    val intervalUs = ((durationMs * 1000L) / sampledCount.coerceAtLeast(1)).coerceAtLeast(16_000L)
                    for (k in 0 until sampledCount) {
                        val timeUs = (k * intervalUs).coerceAtMost((durationMs * 1000L).coerceAtLeast(0L))
                        val rawBmp = runCatching {
                            if (scale < 0.999 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                                retriever.getScaledFrameAtTime(timeUs, option, outW, outH)
                            } else {
                                retriever.getFrameAtTime(timeUs, option)
                            }
                        }.getOrNull()
                        if (rawBmp != null && encodeFrame(rawBmp, outW, outH, pixels, encoder, delayCs)) {
                            written++
                            onProgress(((written * 100) / sampledCount).coerceIn(1, 99))
                        }
                    }
                }
            }

            if (written > 0) {
                encoder.finish()
            }
        }
        return written
    }

    private fun convertViaMediaCodec(
        inputMp4: File,
        outputGif: File,
        forceFlexible: Boolean,
        onProgress: (Int) -> Unit
    ): Int {
        val extractor = MediaExtractor()
        var fis: FileInputStream? = null
        var decoder: MediaCodec? = null
        try {
            try {
                fis = FileInputStream(inputMp4)
                extractor.setDataSource(fis.fd, 0L, inputMp4.length())
            } catch (_: Exception) {
                runCatching { fis?.close() }
                fis = null
                extractor.setDataSource(inputMp4.absolutePath)
            }

            var videoTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    format = f
                    break
                }
            }
            if (videoTrack < 0 || format == null) {
                throw IllegalStateException("비디오 트랙 없음")
            }

            extractor.selectTrack(videoTrack)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val srcW = format.getInteger(MediaFormat.KEY_WIDTH)
            val srcH = format.getInteger(MediaFormat.KEY_HEIGHT)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }
            val fps = runCatching {
                if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    format.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble()
                } else DEFAULT_FPS
            }.getOrDefault(DEFAULT_FPS).coerceIn(5.0, 60.0)

            val scale = computeScale(srcW, srcH)
            val outW = (srcW * scale).roundToInt().coerceAtLeast(2)
            val outH = (srcH * scale).roundToInt().coerceAtLeast(2)

            val estTotalFrames = if (durationUs > 0L) {
                ((durationUs / 1_000_000.0) * fps).roundToInt().coerceAtLeast(1)
            } else {
                MAX_FRAMES
            }
            val frameStep = ((estTotalFrames + MAX_FRAMES - 1) / MAX_FRAMES).coerceAtLeast(1)
            val expectedOut = ((estTotalFrames + frameStep - 1) / frameStep).coerceAtLeast(1)
            val delayCs = if (durationUs > 0L) {
                ((durationUs / 10_000.0) / expectedOut).roundToInt().coerceIn(2, 100)
            } else {
                (100.0 / (fps / frameStep)).roundToInt().coerceIn(2, 100)
            }

            if (forceFlexible) {
                format.setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                )
            }

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(format, null, null, 0)
            decoder.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var decodedCount = 0
            var written = 0
            var idleAfterEos = 0

            BufferedOutputStream(FileOutputStream(outputGif), 64 * 1024).use { bos ->
                val encoder = GifEncoder(bos, outW, outH, loopCount = 0)
                val outPixels = IntArray(outW * outH)

                while (!outputDone && written < MAX_FRAMES) {
                    if (!inputDone) {
                        val inIdx = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                        if (inIdx >= 0) {
                            val buf = decoder.getInputBuffer(inIdx)
                            if (buf != null) {
                                val sampleSize = extractor.readSampleData(buf, 0)
                                if (sampleSize < 0) {
                                    decoder.queueInputBuffer(
                                        inIdx, 0, 0, 0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    inputDone = true
                                } else {
                                    decoder.queueInputBuffer(
                                        inIdx, 0, sampleSize, extractor.sampleTime, 0
                                    )
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    val outIdx = decoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                    when {
                        outIdx >= 0 -> {
                            idleAfterEos = 0
                            val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            if (info.size > 0) {
                                val shouldTake = (decodedCount % frameStep == 0)
                                decodedCount++
                                if (shouldTake) {
                                    val img = runCatching { decoder.getOutputImage(outIdx) }.getOrNull()
                                    val converted = if (img != null) {
                                        try {
                                            yuv420ImageToArgb(img, outPixels, outW, outH)
                                            true
                                        } finally {
                                            img.close()
                                        }
                                    } else {
                                        val outBuf = runCatching { decoder.getOutputBuffer(outIdx) }.getOrNull()
                                        val outFmt = runCatching { decoder.outputFormat }.getOrNull()
                                        if (outBuf != null && outFmt != null) {
                                            yuvBufferToArgb(outBuf, info, outFmt, outPixels, outW, outH)
                                        } else {
                                            false
                                        }
                                    }
                                    if (converted) {
                                        encoder.addFrame(outPixels, delayCs, useDithering = true)
                                        written++
                                        onProgress(((written * 100) / expectedOut).coerceIn(1, 99))
                                    }
                                }
                            }
                            decoder.releaseOutputBuffer(outIdx, false)
                            if (eos) outputDone = true
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> idleAfterEos = 0
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone -> {
                            idleAfterEos++
                            if (idleAfterEos >= MAX_IDLE_AFTER_EOS) break
                        }
                    }
                }

                if (written > 0) {
                    encoder.finish()
                    onProgress(100)
                }
            }
            return written
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
            runCatching { fis?.close() }
        }
    }

    private fun convertViaSimpleDemuxer(
        inputMp4: File,
        outputGif: File,
        onProgress: (Int) -> Unit
    ): Int {
        if (inputMp4.length() > MAX_DEMUX_BYTES) {
            throw IllegalStateException("파일 너무 큼(${inputMp4.length() / (1024 * 1024)}MB)")
        }
        val raw = inputMp4.readBytes()
        val track = SimpleMp4Demuxer.parseBytes(raw)
            ?: throw IllegalStateException("MP4 파싱 실패")
        val (sps, pps) = track.annexBSpsPps()
            ?: throw IllegalStateException("SPS/PPS 없음")

        val scale = computeScale(track.width, track.height)
        val outW = (track.width * scale).roundToInt().coerceAtLeast(2)
        val outH = (track.height * scale).roundToInt().coerceAtLeast(2)

        val totalSamples = track.samples.size
        val frameStep = ((totalSamples + MAX_FRAMES - 1) / MAX_FRAMES).coerceAtLeast(1)
        val expectedOut = ((totalSamples + frameStep - 1) / frameStep).coerceAtLeast(1)
        val delayCs = if (track.durationUs > 0L) {
            ((track.durationUs / 10_000.0) / expectedOut).roundToInt().coerceIn(2, 100)
        } else {
            (100.0 / DEFAULT_FPS).roundToInt().coerceIn(2, 100)
        }

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, track.width, track.height).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(sps))
            setByteBuffer("csd-1", ByteBuffer.wrap(pps))
            if (track.durationUs > 0L) setLong(MediaFormat.KEY_DURATION, track.durationUs)
        }

        var decoder: MediaCodec? = null
        try {
            decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            decoder.configure(format, null, null, 0)
            decoder.start()

            val info = MediaCodec.BufferInfo()
            var sampleIdx = 0
            var inputDone = false
            var outputDone = false
            var decodedCount = 0
            var written = 0
            var idleAfterEos = 0

            BufferedOutputStream(FileOutputStream(outputGif), 64 * 1024).use { bos ->
                val encoder = GifEncoder(bos, outW, outH, loopCount = 0)
                val outPixels = IntArray(outW * outH)

                while (!outputDone && written < MAX_FRAMES) {
                    if (!inputDone) {
                        val inIdx = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
                        if (inIdx >= 0) {
                            val buf = decoder.getInputBuffer(inIdx)
                            if (buf != null) {
                                if (sampleIdx >= totalSamples) {
                                    decoder.queueInputBuffer(
                                        inIdx, 0, 0, 0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    inputDone = true
                                } else {
                                    val sample = track.samples[sampleIdx]
                                    val annexB = SimpleMp4Demuxer.avccSampleToAnnexB(
                                        raw,
                                        sample.offset.toInt(),
                                        sample.size,
                                        track.naluLengthSize
                                    )
                                    buf.clear()
                                    if (annexB.size > buf.remaining()) {
                                        decoder.queueInputBuffer(inIdx, 0, 0, sample.ptsUs, 0)
                                    } else {
                                        buf.put(annexB)
                                        val flags = if (sampleIdx == 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                        decoder.queueInputBuffer(inIdx, 0, annexB.size, sample.ptsUs, flags)
                                    }
                                    sampleIdx++
                                }
                            }
                        }
                    }

                    val outIdx = decoder.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                    when {
                        outIdx >= 0 -> {
                            idleAfterEos = 0
                            val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            if (info.size > 0) {
                                val shouldTake = (decodedCount % frameStep == 0)
                                decodedCount++
                                if (shouldTake) {
                                    val img = runCatching { decoder.getOutputImage(outIdx) }.getOrNull()
                                    val converted = if (img != null) {
                                        try {
                                            yuv420ImageToArgb(img, outPixels, outW, outH)
                                            true
                                        } finally {
                                            img.close()
                                        }
                                    } else {
                                        val outBuf = runCatching { decoder.getOutputBuffer(outIdx) }.getOrNull()
                                        val outFmt = runCatching { decoder.outputFormat }.getOrNull()
                                        if (outBuf != null && outFmt != null) {
                                            yuvBufferToArgb(outBuf, info, outFmt, outPixels, outW, outH)
                                        } else {
                                            false
                                        }
                                    }
                                    if (converted) {
                                        encoder.addFrame(outPixels, delayCs, useDithering = true)
                                        written++
                                        onProgress(((written * 100) / expectedOut).coerceIn(1, 99))
                                    }
                                }
                            }
                            decoder.releaseOutputBuffer(outIdx, false)
                            if (eos) outputDone = true
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> idleAfterEos = 0
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER && inputDone -> {
                            idleAfterEos++
                            if (idleAfterEos >= MAX_IDLE_AFTER_EOS) break
                        }
                    }
                }

                if (written > 0) {
                    encoder.finish()
                    onProgress(100)
                }
            }
            return written
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
        }
    }

    private fun yuv420ImageToArgb(image: Image, dst: IntArray, dstW: Int, dstH: Int) {
        val crop = image.cropRect
        val srcX0 = crop.left
        val srcY0 = crop.top
        val srcW = crop.width().coerceAtLeast(1)
        val srcH = crop.height().coerceAtLeast(1)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixStride = vPlane.pixelStride

        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()

        for (dy in 0 until dstH) {
            val sy = (srcY0 + (dy.toLong() * srcH) / dstH).toInt().coerceIn(0, image.height - 1)
            val cy = sy shr 1
            val dstRow = dy * dstW
            val yRowBase = sy * yRowStride
            val uRowBase = cy * uRowStride
            val vRowBase = cy * vRowStride

            for (dx in 0 until dstW) {
                val sx = (srcX0 + (dx.toLong() * srcW) / dstW).toInt().coerceIn(0, image.width - 1)
                val cx = sx shr 1

                val yIdx = (yRowBase + sx * yPixStride).coerceIn(0, yLimit - 1)
                val uIdx = (uRowBase + cx * uPixStride).coerceIn(0, uLimit - 1)
                val vIdx = (vRowBase + cx * vPixStride).coerceIn(0, vLimit - 1)

                val yVal = yBuf.get(yIdx).toInt() and 0xFF
                val uVal = (uBuf.get(uIdx).toInt() and 0xFF) - 128
                val vVal = (vBuf.get(vIdx).toInt() and 0xFF) - 128

                dst[dstRow + dx] = yuvToArgb(yVal, uVal, vVal)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun yuvBufferToArgb(
        buf: ByteBuffer,
        info: MediaCodec.BufferInfo,
        fmt: MediaFormat,
        dst: IntArray,
        dstW: Int,
        dstH: Int
    ): Boolean {
        val width = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else return false
        val height = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else return false
        val stride = if (fmt.containsKey(MediaFormat.KEY_STRIDE)) fmt.getInteger(MediaFormat.KEY_STRIDE).coerceAtLeast(width) else width
        val sliceH = if (fmt.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) fmt.getInteger(MediaFormat.KEY_SLICE_HEIGHT).coerceAtLeast(height) else height
        val colorFormat = if (fmt.containsKey(MediaFormat.KEY_COLOR_FORMAT)) fmt.getInteger(MediaFormat.KEY_COLOR_FORMAT) else 0

        val isPlanar = colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar ||
            colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420PackedPlanar

        val base = info.offset
        val limit = (info.offset + info.size).coerceAtMost(buf.limit())
        val ySize = stride * sliceH
        val uvPlaneSize = (stride / 2) * (sliceH / 2)

        for (dy in 0 until dstH) {
            val sy = ((dy.toLong() * height) / dstH).toInt().coerceIn(0, height - 1)
            val cy = sy shr 1
            val dstRow = dy * dstW
            for (dx in 0 until dstW) {
                val sx = ((dx.toLong() * width) / dstW).toInt().coerceIn(0, width - 1)
                val cx = sx shr 1

                val yIdx = (base + sy * stride + sx).coerceIn(base, limit - 1)
                val (uIdx, vIdx) = if (isPlanar) {
                    val u = (base + ySize + cy * (stride / 2) + cx).coerceIn(base, limit - 1)
                    val v = (base + ySize + uvPlaneSize + cy * (stride / 2) + cx).coerceIn(base, limit - 1)
                    u to v
                } else {
                    val uv = base + ySize + cy * stride + cx * 2
                    uv.coerceIn(base, limit - 1) to (uv + 1).coerceIn(base, limit - 1)
                }

                val yVal = buf.get(yIdx).toInt() and 0xFF
                val uVal = (buf.get(uIdx).toInt() and 0xFF) - 128
                val vVal = (buf.get(vIdx).toInt() and 0xFF) - 128
                dst[dstRow + dx] = yuvToArgb(yVal, uVal, vVal)
            }
        }
        return true
    }

    private fun yuvToArgb(yVal: Int, uVal: Int, vVal: Int): Int {
        val c = (yVal - 16).coerceAtLeast(0) * 298
        val r = ((c + 409 * vVal + 128) shr 8).coerceIn(0, 255)
        val g = ((c - 100 * uVal - 208 * vVal + 128) shr 8).coerceIn(0, 255)
        val b = ((c + 516 * uVal + 128) shr 8).coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun computeScale(srcWidth: Int, srcHeight: Int): Double {
        val longest = maxOf(srcWidth, srcHeight)
        return if (longest > MAX_DIM) {
            MAX_DIM.toDouble() / longest.toDouble()
        } else {
            1.0
        }
    }

    private fun encodeFrame(
        rawBmp: Bitmap,
        outW: Int,
        outH: Int,
        pixels: IntArray,
        encoder: GifEncoder,
        delayCs: Int
    ): Boolean {
        val soft = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                rawBmp.config == Bitmap.Config.HARDWARE
            ) {
                rawBmp.copy(Bitmap.Config.ARGB_8888, false).also { rawBmp.recycle() }
            } else {
                rawBmp
            }
        } catch (_: Exception) {
            rawBmp.recycle()
            null
        } ?: return false

        val scaled = try {
            if (soft.width != outW || soft.height != outH) {
                Bitmap.createScaledBitmap(soft, outW, outH, true).also {
                    if (it !== soft) soft.recycle()
                }
            } else {
                soft
            }
        } catch (_: Exception) {
            soft.recycle()
            return false
        }

        val argb = try {
            if (scaled.config == Bitmap.Config.ARGB_8888) {
                scaled
            } else {
                scaled.copy(Bitmap.Config.ARGB_8888, false).also { scaled.recycle() }
            }
        } catch (_: Exception) {
            scaled.recycle()
            null
        } ?: return false

        return try {
            argb.getPixels(pixels, 0, outW, 0, 0, outW, outH)
            encoder.addFrame(pixels, delayCs, useDithering = true)
            true
        } finally {
            argb.recycle()
        }
    }
}
