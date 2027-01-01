package com.xdrop.downloader.core

import java.io.OutputStream

/**
 * Pure Kotlin GIF89a encoder with per-frame Median-Cut 256-color palette quantization,
 * Floyd-Steinberg error-diffusion dithering, NETSCAPE2.0 infinite loop, and variable-bit LZW.
 * Zero native dependencies / zero APK bloat.
 */
class GifEncoder(
    private val out: OutputStream,
    private val width: Int,
    private val height: Int,
    private val loopCount: Int = 0
) {
    private var headerWritten = false
    private var finished = false
    private val pixelCount = width * height
    private val rBuf = IntArray(pixelCount)
    private val gBuf = IntArray(pixelCount)
    private val bBuf = IntArray(pixelCount)
    private val indexOut = ByteArray(pixelCount)
    private val ditherCache = IntArray(32768)
    private val nearestCache = IntArray(4096)

    fun addFrame(argbPixels: IntArray, delayCs: Int, useDithering: Boolean = true) {
        check(!finished) { "GifEncoder already finished" }
        require(argbPixels.size == pixelCount) { "Pixel array size mismatch" }

        if (!headerWritten) {
            writeHeader()
            headerWritten = true
        }

        // Build tailored 256-color local palette for this frame using Median-Cut
        val palette = MedianCutQuantizer.buildPalette(argbPixels, maxColors = 256)
        val indices = if (useDithering) {
            mapPixelsWithDithering(argbPixels, width, height, palette)
        } else {
            mapPixelsNearest(argbPixels, palette)
        }

        // Graphic Control Extension (delay in 1/100th sec)
        val clampedDelay = delayCs.coerceIn(2, 65535)
        out.write(0x21)
        out.write(0xF9)
        out.write(0x04)
        out.write(0x04) // disposal = do not dispose
        writeShort(clampedDelay)
        out.write(0x00) // transparent index (unused)
        out.write(0x00) // block terminator

        // Image Descriptor with Local Color Table (size 2^8 = 256 -> flags 0x87)
        out.write(0x2C)
        writeShort(0) // left
        writeShort(0) // top
        writeShort(width)
        writeShort(height)
        out.write(0x87) // local color table present, not interlaced, 8-bit table (256 entries)

        // Write Local Color Table (256 RGB triplets)
        for (i in 0 until 256) {
            val c = if (i < palette.size) palette[i] else 0
            out.write((c shr 16) and 0xFF)
            out.write((c shr 8) and 0xFF)
            out.write(c and 0xFF)
        }

        // LZW compressed pixel indices (min code size = 8)
        LzwEncoder(out, colorDepth = 8).encode(indices)
    }

    fun finish() {
        if (finished) return
        if (!headerWritten) {
            writeHeader()
            headerWritten = true
        }
        out.write(0x3B) // GIF trailer
        out.flush()
        finished = true
    }

    private fun writeHeader() {
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        writeShort(width)
        writeShort(height)
        // Global color table flag = 0 (we use per-frame local tables for best quality),
        // color resolution = 7 (8 bits/channel), sorted = 0, gct size = 0 -> 0x70
        out.write(0x70)
        out.write(0x00) // bg color index
        out.write(0x00) // pixel aspect ratio

        // NETSCAPE2.0 Application Extension for infinite looping
        out.write(0x21)
        out.write(0xFF)
        out.write(0x0B)
        out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        out.write(0x03)
        out.write(0x01)
        writeShort(loopCount)
        out.write(0x00)
    }

    private fun writeShort(value: Int) {
        out.write(value and 0xFF)
        out.write((value shr 8) and 0xFF)
    }

    private fun mapPixelsNearest(argb: IntArray, palette: IntArray): ByteArray {
        val out = indexOut
        nearestCache.fill(-1)
        val cache = nearestCache
        for (i in argb.indices) {
            val c = argb[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val key = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
            var idx = cache[key]
            if (idx == -1) {
                idx = nearestColorIndex(r, g, b, palette)
                cache[key] = idx
            }
            out[i] = idx.toByte()
        }
        return out
    }

    private fun mapPixelsWithDithering(
        argb: IntArray,
        w: Int,
        h: Int,
        palette: IntArray
    ): ByteArray {
        val out = indexOut
        for (i in argb.indices) {
            val c = argb[i]
            rBuf[i] = (c shr 16) and 0xFF
            gBuf[i] = (c shr 8) and 0xFF
            bBuf[i] = c and 0xFF
        }

        ditherCache.fill(-1)
        val cache = ditherCache

        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                val p = rowOffset + x
                val r = rBuf[p].coerceIn(0, 255)
                val g = gBuf[p].coerceIn(0, 255)
                val b = bBuf[p].coerceIn(0, 255)

                val key = ((r shr 3) shl 10) or ((g shr 3) shl 5) or (b shr 3)
                var idx = cache[key]
                if (idx == -1) {
                    idx = nearestColorIndex(r, g, b, palette)
                    cache[key] = idx
                }
                out[p] = idx.toByte()

                val chosen = palette[idx]
                val er = r - ((chosen shr 16) and 0xFF)
                val eg = g - ((chosen shr 8) and 0xFF)
                val eb = b - (chosen and 0xFF)

                // Dampen error slightly (75%) to suppress grain in flat anime/photo areas
                if (x + 1 < w) {
                    val np = p + 1
                    rBuf[np] += (er * 7) / 20
                    gBuf[np] += (eg * 7) / 20
                    bBuf[np] += (eb * 7) / 20
                }
                if (y + 1 < h) {
                    val nextRow = p + w
                    if (x > 0) {
                        val np = nextRow - 1
                        rBuf[np] += (er * 3) / 20
                        gBuf[np] += (eg * 3) / 20
                        bBuf[np] += (eb * 3) / 20
                    }
                    rBuf[nextRow] += (er * 5) / 20
                    gBuf[nextRow] += (eg * 5) / 20
                    bBuf[nextRow] += (eb * 5) / 20
                    if (x + 1 < w) {
                        val np = nextRow + 1
                        rBuf[np] += er / 20
                        gBuf[np] += eg / 20
                        bBuf[np] += eb / 20
                    }
                }
            }
        }
        return out
    }

    private fun nearestColorIndex(r: Int, g: Int, b: Int, palette: IntArray): Int {
        var bestIdx = 0
        var bestDist = Int.MAX_VALUE
        for (i in palette.indices) {
            val c = palette[i]
            val dr = r - ((c shr 16) and 0xFF)
            val dg = g - ((c shr 8) and 0xFF)
            val db = b - (c and 0xFF)
            // Perceptual RGB weighting (green matters most to human eyes)
            val dist = dr * dr * 3 + dg * dg * 4 + db * db * 2
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = i
                if (dist == 0) break
            }
        }
        return bestIdx
    }

    private object MedianCutQuantizer {
        private class Box(val colors: IntArray) {
            val rMin: Int; val rMax: Int
            val gMin: Int; val gMax: Int
            val bMin: Int; val bMax: Int
            val widestChannel: Int
            val range: Int

            init {
                var r0 = 255; var r1 = 0
                var g0 = 255; var g1 = 0
                var b0 = 255; var b1 = 0
                for (c in colors) {
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    if (r < r0) r0 = r; if (r > r1) r1 = r
                    if (g < g0) g0 = g; if (g > g1) g1 = g
                    if (b < b0) b0 = b; if (b > b1) b1 = b
                }
                rMin = r0; rMax = r1
                gMin = g0; gMax = g1
                bMin = b0; bMax = b1
                val rr = (r1 - r0) * 3
                val gr = (g1 - g0) * 4
                val br = (b1 - b0) * 2
                when {
                    gr >= rr && gr >= br -> { widestChannel = 1; range = gr }
                    rr >= br -> { widestChannel = 0; range = rr }
                    else -> { widestChannel = 2; range = br }
                }
            }

            fun split(): Pair<Box, Box>? {
                if (colors.size < 2 || range == 0) return null
                val shift = when (widestChannel) {
                    0 -> 16
                    1 -> 8
                    else -> 0
                }
                val midValue = when (widestChannel) {
                    0 -> (rMin + rMax) / 2
                    1 -> (gMin + gMax) / 2
                    else -> (bMin + bMax) / 2
                }
                var left = 0
                var right = colors.lastIndex
                while (left <= right) {
                    val c = (colors[left] shr shift) and 0xFF
                    if (c <= midValue) {
                        left++
                    } else {
                        val tmp = colors[left]
                        colors[left] = colors[right]
                        colors[right] = tmp
                        right--
                    }
                }
                if (left == 0 || left == colors.size) {
                    left = colors.size / 2
                }
                return Box(colors.copyOfRange(0, left)) to Box(colors.copyOfRange(left, colors.size))
            }

            fun averageColor(): Int {
                var rSum = 0L; var gSum = 0L; var bSum = 0L
                for (c in colors) {
                    rSum += (c shr 16) and 0xFF
                    gSum += (c shr 8) and 0xFF
                    bSum += c and 0xFF
                }
                val n = colors.size.coerceAtLeast(1)
                val r = (rSum / n).toInt().coerceIn(0, 255)
                val g = (gSum / n).toInt().coerceIn(0, 255)
                val b = (bSum / n).toInt().coerceIn(0, 255)
                return (r shl 16) or (g shl 8) or b
            }
        }

        fun buildPalette(argbPixels: IntArray, maxColors: Int): IntArray {
            // Subsample very large frames for fast quantization while keeping full color diversity
            val step = (argbPixels.size / 24_000).coerceAtLeast(1)
            val sampled = IntArray((argbPixels.size + step - 1) / step)
            var idx = 0
            var p = 0
            while (p < argbPixels.size && idx < sampled.size) {
                sampled[idx++] = argbPixels[p] and 0xFFFFFF
                p += step
            }
            val initial = if (idx == sampled.size) sampled else sampled.copyOf(idx)
            val boxes = ArrayList<Box>(maxColors)
            boxes.add(Box(initial))

            while (boxes.size < maxColors) {
                var splitIdx = -1
                var bestScore = -1
                for (i in boxes.indices) {
                    val box = boxes[i]
                    if (box.colors.size < 2 || box.range <= 0) continue
                    val score = box.range * kotlin.math.min(box.colors.size, 64)
                    if (score > bestScore) {
                        bestScore = score
                        splitIdx = i
                    }
                }
                if (splitIdx == -1) break
                val parts = boxes[splitIdx].split() ?: break
                boxes[splitIdx] = parts.first
                boxes.add(parts.second)
            }

            val palette = IntArray(boxes.size) { i -> boxes[i].averageColor() }
            return if (palette.isEmpty()) intArrayOf(0) else palette
        }
    }

    /**
     * Standard GIF variable-length LZW compressor (code size 9..12, sub-blocks of max 255 bytes).
     */
    private class LzwEncoder(
        private val out: OutputStream,
        private val colorDepth: Int
    ) {
        private val initCodeSize = colorDepth.coerceAtLeast(2)
        private val clearCode = 1 shl initCodeSize
        private val eofCode = clearCode + 1
        private val maxMaxCode = 1 shl 12
        private val hashSize = 5003

        private val htab = IntArray(hashSize)
        private val codetab = IntArray(hashSize)
        private val accum = ByteArray(256)
        private var aCount = 0

        private var nBits = initCodeSize + 1
        private var maxCode = (1 shl nBits) - 1
        private var freeEnt = clearCode + 2
        private var clearFlg = false
        private var curAccum = 0
        private var curBits = 0

        fun encode(pixels: ByteArray) {
            out.write(initCodeSize)
            clearTable()
            outputCode(clearCode)

            if (pixels.isNotEmpty()) {
                var ent = pixels[0].toInt() and 0xFF
                val hshift = run {
                    var fcode = hashSize
                    var s = 0
                    while (fcode < 65536) { s++; fcode *= 2 }
                    8 - s
                }
                for (pos in 1 until pixels.size) {
                    val c = pixels[pos].toInt() and 0xFF
                    val fcode = (c shl 12) + ent
                    var i = (c shl hshift) xor ent
                    if (htab[i] == fcode) {
                        ent = codetab[i]
                        continue
                    }
                    if (htab[i] >= 0) {
                        var disp = hashSize - i
                        if (i == 0) disp = 1
                        var hit = false
                        while (true) {
                            i -= disp
                            if (i < 0) i += hashSize
                            if (htab[i] == fcode) {
                                ent = codetab[i]
                                hit = true
                                break
                            }
                            if (htab[i] < 0) break
                        }
                        if (hit) continue
                    }
                    outputCode(ent)
                    ent = c
                    if (freeEnt < maxMaxCode) {
                        codetab[i] = freeEnt++
                        htab[i] = fcode
                    } else {
                        clearTable()
                        freeEnt = clearCode + 2
                        clearFlg = true
                        outputCode(clearCode)
                    }
                }
                outputCode(ent)
            }
            outputCode(eofCode)
            flushChar()
            out.write(0x00) // block terminator
        }

        private fun clearTable() {
            htab.fill(-1)
        }

        private fun outputCode(code: Int) {
            curAccum = if (curBits > 0) curAccum or (code shl curBits) else code
            curBits += nBits
            while (curBits >= 8) {
                charOut((curAccum and 0xFF).toByte())
                curAccum = curAccum shr 8
                curBits -= 8
            }
            if (freeEnt > maxCode || clearFlg) {
                if (clearFlg) {
                    nBits = initCodeSize + 1
                    maxCode = (1 shl nBits) - 1
                    clearFlg = false
                } else {
                    nBits++
                    maxCode = if (nBits == 12) maxMaxCode else (1 shl nBits) - 1
                }
            }
            if (code == eofCode) {
                while (curBits > 0) {
                    charOut((curAccum and 0xFF).toByte())
                    curAccum = curAccum shr 8
                    curBits -= 8
                }
                flushChar()
            }
        }

        private fun charOut(c: Byte) {
            accum[aCount++] = c
            if (aCount >= 254) flushChar()
        }

        private fun flushChar() {
            if (aCount > 0) {
                out.write(aCount)
                out.write(accum, 0, aCount)
                aCount = 0
            }
        }
    }
}
