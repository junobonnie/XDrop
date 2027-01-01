package com.xdrop.downloader.core

import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Minimal pure-Kotlin MP4/AVC (H.264) demuxer for X's looping tweet_video MP4 files.
 * Bypasses Android's MediaMetadataRetriever / MediaExtractor when vendor MPEG4Extractor
 * rejects certain iso5 / elst / ctts / Twitter-vork MP4 files.
 */
object SimpleMp4Demuxer {

    data class Sample(
        val offset: Long,
        val size: Int,
        val ptsUs: Long
    )

    data class ParsedTrack(
        val width: Int,
        val height: Int,
        val durationUs: Long,
        val timescale: Long,
        val naluLengthSize: Int,
        val spsList: List<ByteArray>,
        val ppsList: List<ByteArray>,
        val samples: List<Sample>
    ) {
        fun annexBSpsPps(): Pair<ByteArray, ByteArray>? {
            val sps = spsList.firstOrNull() ?: return null
            val pps = ppsList.firstOrNull() ?: return null
            return prependStartCode(sps) to prependStartCode(pps)
        }
    }

    fun parseFile(file: File): ParsedTrack? {
        if (!file.exists() || file.length() < 32L || file.length() > 64L * 1024L * 1024L) {
            return null
        }
        return parseBytes(file.readBytes())
    }

    fun parseBytes(data: ByteArray): ParsedTrack? {
        val moov = findChildBox(data, 0, data.size, "moov") ?: return null
        val tracks = findChildBoxes(data, moov.payloadStart, moov.end, "trak")

        for (trak in tracks) {
            val mdia = findChildBox(data, trak.payloadStart, trak.end, "mdia") ?: continue
            val hdlr = findChildBox(data, mdia.payloadStart, mdia.end, "hdlr") ?: continue
            if (hdlr.payloadStart + 12 > hdlr.end) continue
            val handler = readAscii(data, hdlr.payloadStart + 8, 4)
            if (handler != "vide") continue

            val (tkW, tkH) = parseTkhd(data, trak)
            val (timescale, mdDur) = parseMdhd(data, mdia)
            if (timescale <= 0L) continue

            val minf = findChildBox(data, mdia.payloadStart, mdia.end, "minf") ?: continue
            val stbl = findChildBox(data, minf.payloadStart, minf.end, "stbl") ?: continue

            val avc = parseAvcConfig(data, stbl) ?: continue
            val width = if (tkW > 0) tkW else avc.width
            val height = if (tkH > 0) tkH else avc.height
            if (width <= 0 || height <= 0) continue

            val sampleSizes = parseStsz(data, stbl) ?: continue
            if (sampleSizes.isEmpty()) continue
            val chunkOffsets = parseChunkOffsets(data, stbl) ?: continue
            if (chunkOffsets.isEmpty()) continue
            val stscEntries = parseStsc(data, stbl) ?: continue
            if (stscEntries.isEmpty()) continue

            val deltas = parseStts(data, stbl, sampleSizes.size)
            val cttsOffsets = parseCtts(data, stbl, sampleSizes.size)

            val samples = buildSamples(
                sampleSizes = sampleSizes,
                chunkOffsets = chunkOffsets,
                stscEntries = stscEntries,
                deltas = deltas,
                cttsOffsets = cttsOffsets,
                timescale = timescale,
                dataSize = data.size.toLong()
            )
            if (samples.isEmpty()) continue

            val durationUs = if (mdDur > 0L) {
                (mdDur * 1_000_000L) / timescale
            } else {
                samples.maxOf { it.ptsUs }
            }

            return ParsedTrack(
                width = width,
                height = height,
                durationUs = durationUs.coerceAtLeast(0L),
                timescale = timescale,
                naluLengthSize = avc.naluLengthSize,
                spsList = avc.spsList,
                ppsList = avc.ppsList,
                samples = samples
            )
        }
        return null
    }

    /**
     * Converts an AVCC length-prefixed sample payload into Annex-B (00 00 00 01 start codes).
     */
    fun avccSampleToAnnexB(data: ByteArray, offset: Int, size: Int, naluLengthSize: Int): ByteArray {
        val out = ByteArrayOutputStream(size + 16)
        var pos = offset
        val end = (offset + size).coerceAtMost(data.size)
        while (pos + naluLengthSize <= end) {
            var naluLen = 0
            for (k in 0 until naluLengthSize) {
                naluLen = (naluLen shl 8) or (data[pos + k].toInt() and 0xFF)
            }
            pos += naluLengthSize
            if (naluLen <= 0 || pos + naluLen > end) break
            out.write(0)
            out.write(0)
            out.write(0)
            out.write(1)
            out.write(data, pos, naluLen)
            pos += naluLen
        }
        return out.toByteArray()
    }

    fun prependStartCode(nal: ByteArray): ByteArray {
        val out = ByteArray(nal.size + 4)
        out[3] = 1
        System.arraycopy(nal, 0, out, 4, nal.size)
        return out
    }

    private data class Box(val type: String, val start: Int, val payloadStart: Int, val end: Int)
    private data class AvcConfig(
        val width: Int,
        val height: Int,
        val naluLengthSize: Int,
        val spsList: List<ByteArray>,
        val ppsList: List<ByteArray>
    )
    private data class StscEntry(val firstChunk: Int, val samplesPerChunk: Int)

    private fun parseTkhd(data: ByteArray, trak: Box): Pair<Int, Int> {
        val tkhd = findChildBox(data, trak.payloadStart, trak.end, "tkhd") ?: return 0 to 0
        val p = tkhd.payloadStart
        if (p + 4 > tkhd.end) return 0 to 0
        val ver = data[p].toInt() and 0xFF
        val wOff = if (ver == 0) p + 76 else p + 88
        if (wOff + 8 > tkhd.end) return 0 to 0
        val w = (readUInt32(data, wOff) ushr 16).toInt()
        val h = (readUInt32(data, wOff + 4) ushr 16).toInt()
        return w to h
    }

    private fun parseMdhd(data: ByteArray, mdia: Box): Pair<Long, Long> {
        val mdhd = findChildBox(data, mdia.payloadStart, mdia.end, "mdhd") ?: return 0L to 0L
        val p = mdhd.payloadStart
        if (p + 4 > mdhd.end) return 0L to 0L
        val ver = data[p].toInt() and 0xFF
        return if (ver == 0) {
            if (p + 20 > mdhd.end) return 0L to 0L
            readUInt32(data, p + 12) to readUInt32(data, p + 16)
        } else {
            if (p + 32 > mdhd.end) return 0L to 0L
            readUInt32(data, p + 20) to readUInt64(data, p + 24)
        }
    }

    private fun parseAvcConfig(data: ByteArray, stbl: Box): AvcConfig? {
        val stsd = findChildBox(data, stbl.payloadStart, stbl.end, "stsd") ?: return null
        // stsd: version(1)+flags(3)+entryCount(4)
        val entriesStart = stsd.payloadStart + 8
        if (entriesStart + 8 > stsd.end) return null
        val avc1 = findChildBox(data, entriesStart, stsd.end, "avc1")
            ?: findChildBox(data, entriesStart, stsd.end, "avc3")
            ?: return null
        // VisualSampleEntry has 78 bytes before child boxes (avcC, pasp, ...)
        val vp = avc1.payloadStart
        if (vp + 78 > avc1.end) return null
        val width = readUInt16(data, vp + 24)
        val height = readUInt16(data, vp + 26)

        val avcc = findChildBox(data, vp + 78, avc1.end, "avcC") ?: return null
        var p = avcc.payloadStart
        if (p + 6 > avcc.end) return null
        val naluLengthSize = (data[p + 4].toInt() and 0x03) + 1
        val numSps = data[p + 5].toInt() and 0x1F
        p += 6

        val spsList = ArrayList<ByteArray>()
        for (i in 0 until numSps) {
            if (p + 2 > avcc.end) break
            val len = readUInt16(data, p)
            p += 2
            if (p + len > avcc.end) break
            spsList.add(data.copyOfRange(p, p + len))
            p += len
        }
        if (p + 1 > avcc.end) return null
        val numPps = data[p].toInt() and 0xFF
        p += 1

        val ppsList = ArrayList<ByteArray>()
        for (i in 0 until numPps) {
            if (p + 2 > avcc.end) break
            val len = readUInt16(data, p)
            p += 2
            if (p + len > avcc.end) break
            ppsList.add(data.copyOfRange(p, p + len))
            p += len
        }
        if (spsList.isEmpty() || ppsList.isEmpty()) return null
        return AvcConfig(width, height, naluLengthSize, spsList, ppsList)
    }

    private fun parseStsz(data: ByteArray, stbl: Box): IntArray? {
        val stsz = findChildBox(data, stbl.payloadStart, stbl.end, "stsz") ?: return null
        val p = stsz.payloadStart
        if (p + 12 > stsz.end) return null
        val defaultSize = readUInt32(data, p + 4).toInt()
        val count = readUInt32(data, p + 8).toInt()
        if (count <= 0 || count > 200_000) return null
        return if (defaultSize > 0) {
            IntArray(count) { defaultSize }
        } else {
            if (p + 12 + count * 4 > stsz.end) return null
            IntArray(count) { i -> readUInt32(data, p + 12 + i * 4).toInt() }
        }
    }

    private fun parseChunkOffsets(data: ByteArray, stbl: Box): LongArray? {
        val stco = findChildBox(data, stbl.payloadStart, stbl.end, "stco")
        if (stco != null) {
            val p = stco.payloadStart
            if (p + 8 > stco.end) return null
            val count = readUInt32(data, p + 4).toInt()
            if (count <= 0 || p + 8 + count * 4 > stco.end) return null
            return LongArray(count) { i -> readUInt32(data, p + 8 + i * 4) }
        }
        val co64 = findChildBox(data, stbl.payloadStart, stbl.end, "co64") ?: return null
        val p = co64.payloadStart
        if (p + 8 > co64.end) return null
        val count = readUInt32(data, p + 4).toInt()
        if (count <= 0 || p + 8 + count * 8 > co64.end) return null
        return LongArray(count) { i -> readUInt64(data, p + 8 + i * 8) }
    }

    private fun parseStsc(data: ByteArray, stbl: Box): List<StscEntry>? {
        val stsc = findChildBox(data, stbl.payloadStart, stbl.end, "stsc") ?: return null
        val p = stsc.payloadStart
        if (p + 8 > stsc.end) return null
        val count = readUInt32(data, p + 4).toInt()
        if (count <= 0 || p + 8 + count * 12 > stsc.end) return null
        return List(count) { i ->
            val off = p + 8 + i * 12
            StscEntry(
                firstChunk = readUInt32(data, off).toInt(),
                samplesPerChunk = readUInt32(data, off + 4).toInt()
            )
        }
    }

    private fun parseStts(data: ByteArray, stbl: Box, sampleCount: Int): LongArray {
        val out = LongArray(sampleCount) { 1L }
        val stts = findChildBox(data, stbl.payloadStart, stbl.end, "stts") ?: return out
        val p = stts.payloadStart
        if (p + 8 > stts.end) return out
        val entryCount = readUInt32(data, p + 4).toInt()
        var idx = 0
        for (i in 0 until entryCount) {
            val off = p + 8 + i * 8
            if (off + 8 > stts.end) break
            val cnt = readUInt32(data, off).toInt()
            val delta = readUInt32(data, off + 4)
            repeat(cnt) {
                if (idx < sampleCount) out[idx++] = delta
            }
        }
        return out
    }

    private fun parseCtts(data: ByteArray, stbl: Box, sampleCount: Int): LongArray {
        val out = LongArray(sampleCount)
        val ctts = findChildBox(data, stbl.payloadStart, stbl.end, "ctts") ?: return out
        val p = ctts.payloadStart
        if (p + 8 > ctts.end) return out
        val ver = data[p].toInt() and 0xFF
        val entryCount = readUInt32(data, p + 4).toInt()
        var idx = 0
        for (i in 0 until entryCount) {
            val off = p + 8 + i * 8
            if (off + 8 > ctts.end) break
            val cnt = readUInt32(data, off).toInt()
            val cto = if (ver == 0) {
                readUInt32(data, off + 4)
            } else {
                readInt32(data, off + 4).toLong()
            }
            repeat(cnt) {
                if (idx < sampleCount) out[idx++] = cto
            }
        }
        return out
    }

    private fun buildSamples(
        sampleSizes: IntArray,
        chunkOffsets: LongArray,
        stscEntries: List<StscEntry>,
        deltas: LongArray,
        cttsOffsets: LongArray,
        timescale: Long,
        dataSize: Long
    ): List<Sample> {
        val samples = ArrayList<Sample>(sampleSizes.size)
        var sampleIdx = 0
        var dts = 0L

        for (chunkIdx in chunkOffsets.indices) {
            val chunkNum = chunkIdx + 1
            var spc = stscEntries[0].samplesPerChunk
            for (e in stscEntries) {
                if (e.firstChunk <= chunkNum) spc = e.samplesPerChunk else break
            }
            var curOffset = chunkOffsets[chunkIdx]
            for (j in 0 until spc) {
                if (sampleIdx >= sampleSizes.size) break
                val sz = sampleSizes[sampleIdx]
                if (sz <= 0 || curOffset < 0L || curOffset + sz > dataSize) return samples
                val pts = (dts + cttsOffsets[sampleIdx]).coerceAtLeast(0L)
                val ptsUs = (pts * 1_000_000L) / timescale
                samples.add(Sample(offset = curOffset, size = sz, ptsUs = ptsUs))
                curOffset += sz
                dts += deltas[sampleIdx]
                sampleIdx++
            }
        }
        return samples
    }

    private fun findChildBox(data: ByteArray, start: Int, end: Int, targetType: String): Box? {
        return findChildBoxes(data, start, end, targetType).firstOrNull()
    }

    private fun findChildBoxes(data: ByteArray, start: Int, end: Int, targetType: String): List<Box> {
        val found = ArrayList<Box>()
        var pos = start
        while (pos + 8 <= end) {
            var size = readUInt32(data, pos)
            val type = readAscii(data, pos + 4, 4)
            var hdr = 8
            if (size == 1L) {
                if (pos + 16 > end) break
                size = readUInt64(data, pos + 8)
                hdr = 16
            } else if (size == 0L) {
                size = (end - pos).toLong()
            }
            if (size < hdr || pos + size > end) break
            val boxEnd = (pos + size).toInt()
            if (type == targetType) {
                found.add(Box(type, pos, pos + hdr, boxEnd))
            }
            pos = boxEnd
        }
        return found
    }

    private fun readAscii(data: ByteArray, off: Int, len: Int): String =
        String(data, off, len, Charsets.ISO_8859_1)

    private fun readUInt16(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)

    private fun readInt32(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 24) or
            ((data[off + 1].toInt() and 0xFF) shl 16) or
            ((data[off + 2].toInt() and 0xFF) shl 8) or
            (data[off + 3].toInt() and 0xFF)

    private fun readUInt32(data: ByteArray, off: Int): Long =
        readInt32(data, off).toLong() and 0xFFFFFFFFL

    private fun readUInt64(data: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (data[off + i].toLong() and 0xFFL)
        }
        return v
    }
}
