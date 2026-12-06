package com.infinitecloner.core.clone

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin, Android-ART-safe (zero java.awt / javax.imageio) launcher icon compositor.
 * Decodes source app PNG icons, normalizes to 192x192 RGBA, overlays a high-contrast
 * slot badge ("#1", "#2", "#12", ...) in the bottom-right corner, and encodes RFC 2083 PNG bytes.
 */
internal object IconBadgeCompositor {
    const val OUTPUT_SIZE = 192

    private const val BADGE_FILL_ARGB = 0xFFDC2626.toInt() // High-contrast crimson red
    private const val BADGE_BORDER_ARGB = 0xFFFFFFFF.toInt() // Crisp white outer ring
    private const val BADGE_TEXT_ARGB = 0xFFFFFFFF.toInt() // Crisp white text
    private const val BADGE_SHADOW_ARGB = 0x55000000 // Subtle shadow for light backgrounds

    fun composite(sourceIconPng: ByteArray?, slotNumber: Int): ByteArray {
        require(slotNumber >= 1) { "分身槽位必须大于等于 1，当前为 $slotNumber" }
        val base = sourceIconPng
            ?.let { runCatching { decodePng(it) }.getOrNull() }
            ?.let { resizeBilinear(it, OUTPUT_SIZE, OUTPUT_SIZE) }
            ?: createFallbackBaseIcon(OUTPUT_SIZE)

        drawSlotBadge(base, "#$slotNumber")
        return encodePng(base)
    }

    private fun createFallbackBaseIcon(size: Int): RgbaImage {
        val pixels = IntArray(size * size)
        val radius = size * 0.22f
        val margin = size * 0.06f
        val left = margin
        val top = margin
        val right = size - margin
        val bottom = size - margin
        val cx = size / 2f
        val cy = size / 2f
        val outerRing = size * 0.27f
        val innerRing = size * 0.16f

        for (y in 0 until size) {
            for (x in 0 until size) {
                val sd = signedDistanceRoundedRect(x + 0.5f, y + 0.5f, left, top, right, bottom, radius)
                val alpha = coverageFromSignedDistance(sd)
                if (alpha <= 0f) continue
                val t = y.toFloat() / size.toFloat()
                val r = (29 + (37 - 29) * t).roundToInt()
                val g = (78 + (99 - 78) * t).roundToInt()
                val b = (216 + (235 - 216) * t).roundToInt()
                var argb = packArgb((alpha * 255f).roundToInt(), r, g, b)

                val dist = sqrt((x + 0.5f - cx) * (x + 0.5f - cx) + (y + 0.5f - cy) * (y + 0.5f - cy))
                val ringAlpha = coverageFromSignedDistance(abs(dist - (outerRing + innerRing) / 2f) - (outerRing - innerRing) / 2f)
                if (ringAlpha > 0f) {
                    argb = blendOver(argb, packArgb((ringAlpha * 235f).roundToInt(), 255, 255, 255))
                }
                pixels[y * size + x] = argb
            }
        }
        return RgbaImage(size, size, pixels)
    }

    private fun drawSlotBadge(image: RgbaImage, label: String) {
        val size = image.width
        val charCount = label.length
        val glyphScale = when {
            charCount <= 2 -> 6
            charCount == 3 -> 5
            charCount == 4 -> 4
            else -> 3
        }
        val glyphWidth = 5 * glyphScale
        val glyphHeight = 7 * glyphScale
        val charSpacing = max(2, glyphScale)
        val totalTextWidth = charCount * glyphWidth + (charCount - 1) * charSpacing

        val padX = max(14, glyphScale * 3)
        val padY = max(12, glyphScale * 2 + 2)
        val borderWidth = 5f
        val pillHeight = max(glyphHeight + padY * 2, 68).toFloat()
        val pillWidth = max(totalTextWidth + padX * 2, pillHeight.toInt()).toFloat().coerceAtMost(size - 16f)

        val marginRight = 6f
        val marginBottom = 6f
        val right = size - marginRight
        val bottom = size - marginBottom
        val left = (right - pillWidth).coerceAtLeast(6f)
        val top = (bottom - pillHeight).coerceAtLeast(6f)
        val cornerRadius = (bottom - top) / 2f

        // 1. Subtle drop shadow for contrast on light-colored icons
        fillRoundedRect(
            image = image,
            left = left + 1f,
            top = top + 3f,
            right = right + 1f,
            bottom = bottom + 3f,
            radius = cornerRadius,
            argb = BADGE_SHADOW_ARGB,
        )

        // 2. Crisp white outer ring
        fillRoundedRect(
            image = image,
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            radius = cornerRadius,
            argb = BADGE_BORDER_ARGB,
        )

        // 3. High-contrast inner badge pill
        fillRoundedRect(
            image = image,
            left = left + borderWidth,
            top = top + borderWidth,
            right = right - borderWidth,
            bottom = bottom - borderWidth,
            radius = max(1f, cornerRadius - borderWidth),
            argb = BADGE_FILL_ARGB,
        )

        // 4. Crisp white slot text ("#1", "#12", ...) centered inside pill
        val innerCenterX = (left + right) / 2f
        val innerCenterY = (top + bottom) / 2f
        var cursorX = (innerCenterX - totalTextWidth / 2f).roundToInt()
        val startY = (innerCenterY - glyphHeight / 2f).roundToInt()
        for (ch in label) {
            drawGlyph(image, ch, cursorX, startY, glyphScale, BADGE_TEXT_ARGB)
            cursorX += glyphWidth + charSpacing
        }
    }

    private fun fillRoundedRect(
        image: RgbaImage,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radius: Float,
        argb: Int,
    ) {
        val srcA = (argb ushr 24) and 0xFF
        val srcR = (argb ushr 16) and 0xFF
        val srcG = (argb ushr 8) and 0xFF
        val srcB = argb and 0xFF

        val minX = max(0, (left - 2f).toInt())
        val maxX = min(image.width - 1, (right + 2f).toInt())
        val minY = max(0, (top - 2f).toInt())
        val maxY = min(image.height - 1, (bottom + 2f).toInt())

        for (y in minY..maxY) {
            val rowOffset = y * image.width
            for (x in minX..maxX) {
                val sd = signedDistanceRoundedRect(x + 0.5f, y + 0.5f, left, top, right, bottom, radius)
                val cov = coverageFromSignedDistance(sd)
                if (cov <= 0f) continue
                val effA = (srcA * cov).roundToInt().coerceIn(0, 255)
                if (effA == 0) continue
                image.pixels[rowOffset + x] = blendOver(
                    dst = image.pixels[rowOffset + x],
                    src = packArgb(effA, srcR, srcG, srcB),
                )
            }
        }
    }

    private fun signedDistanceRoundedRect(
        px: Float,
        py: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radius: Float,
    ): Float {
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        val halfW = (right - left) / 2f
        val halfH = (bottom - top) / 2f
        val r = min(radius, min(halfW, halfH))
        val dx = abs(px - cx) - (halfW - r)
        val dy = abs(py - cy) - (halfH - r)
        val outside = sqrt(max(dx, 0f) * max(dx, 0f) + max(dy, 0f) * max(dy, 0f))
        val inside = min(max(dx, dy), 0f)
        return outside + inside - r
    }

    private fun coverageFromSignedDistance(sd: Float): Float = (0.5f - sd).coerceIn(0f, 1f)

    private fun drawGlyph(
        image: RgbaImage,
        ch: Char,
        originX: Int,
        originY: Int,
        scale: Int,
        argb: Int,
    ) {
        val pattern = GLYPHS[ch] ?: return
        for (row in pattern.indices) {
            val line = pattern[row]
            for (col in line.indices) {
                if (line[col] != '1') continue
                val px0 = originX + col * scale
                val py0 = originY + row * scale
                for (dy in 0 until scale) {
                    val y = py0 + dy
                    if (y !in 0 until image.height) continue
                    val rowOff = y * image.width
                    for (dx in 0 until scale) {
                        val x = px0 + dx
                        if (x !in 0 until image.width) continue
                        image.pixels[rowOff + x] = blendOver(image.pixels[rowOff + x], argb)
                    }
                }
            }
        }
    }

    private fun resizeBilinear(src: RgbaImage, targetW: Int, targetH: Int): RgbaImage {
        if (src.width == targetW && src.height == targetH) {
            return RgbaImage(targetW, targetH, src.pixels.copyOf())
        }
        val dst = IntArray(targetW * targetH)
        val scaleX = src.width.toFloat() / targetW.toFloat()
        val scaleY = src.height.toFloat() / targetH.toFloat()
        for (y in 0 until targetH) {
            val fy = ((y + 0.5f) * scaleY - 0.5f).coerceIn(0f, (src.height - 1).toFloat())
            val y0 = fy.toInt()
            val y1 = min(y0 + 1, src.height - 1)
            val wy = fy - y0
            for (x in 0 until targetW) {
                val fx = ((x + 0.5f) * scaleX - 0.5f).coerceIn(0f, (src.width - 1).toFloat())
                val x0 = fx.toInt()
                val x1 = min(x0 + 1, src.width - 1)
                val wx = fx - x0

                val c00 = src.pixels[y0 * src.width + x0]
                val c10 = src.pixels[y0 * src.width + x1]
                val c01 = src.pixels[y1 * src.width + x0]
                val c11 = src.pixels[y1 * src.width + x1]

                val a = bilerp((c00 ushr 24) and 0xFF, (c10 ushr 24) and 0xFF, (c01 ushr 24) and 0xFF, (c11 ushr 24) and 0xFF, wx, wy)
                val r = bilerp((c00 ushr 16) and 0xFF, (c10 ushr 16) and 0xFF, (c01 ushr 16) and 0xFF, (c11 ushr 16) and 0xFF, wx, wy)
                val g = bilerp((c00 ushr 8) and 0xFF, (c10 ushr 8) and 0xFF, (c01 ushr 8) and 0xFF, (c11 ushr 8) and 0xFF, wx, wy)
                val b = bilerp(c00 and 0xFF, c10 and 0xFF, c01 and 0xFF, c11 and 0xFF, wx, wy)
                dst[y * targetW + x] = packArgb(a, r, g, b)
            }
        }
        return RgbaImage(targetW, targetH, dst)
    }

    private fun bilerp(v00: Int, v10: Int, v01: Int, v11: Int, wx: Float, wy: Float): Int {
        val top = v00 + (v10 - v00) * wx
        val bottom = v01 + (v11 - v01) * wx
        return (top + (bottom - top) * wy).roundToInt().coerceIn(0, 255)
    }

    private fun blendOver(dst: Int, src: Int): Int {
        val sa = ((src ushr 24) and 0xFF) / 255f
        if (sa <= 0f) return dst
        if (sa >= 1f) return src
        val da = ((dst ushr 24) and 0xFF) / 255f
        val outA = sa + da * (1f - sa)
        if (outA <= 0f) return 0

        val sr = (src ushr 16) and 0xFF
        val sg = (src ushr 8) and 0xFF
        val sb = src and 0xFF
        val dr = (dst ushr 16) and 0xFF
        val dg = (dst ushr 8) and 0xFF
        val db = dst and 0xFF

        val outR = ((sr * sa + dr * da * (1f - sa)) / outA).roundToInt().coerceIn(0, 255)
        val outG = ((sg * sa + dg * da * (1f - sa)) / outA).roundToInt().coerceIn(0, 255)
        val outB = ((sb * sa + db * da * (1f - sa)) / outA).roundToInt().coerceIn(0, 255)
        return packArgb((outA * 255f).roundToInt().coerceIn(0, 255), outR, outG, outB)
    }

    private fun packArgb(a: Int, r: Int, g: Int, b: Int): Int =
        ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    // --- Pure Kotlin RFC 2083 PNG Codec ---

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    internal fun encodePng(image: RgbaImage): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(PNG_SIGNATURE)

        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
        ihdr.putInt(image.width)
        ihdr.putInt(image.height)
        ihdr.put(8) // bit depth = 8
        ihdr.put(6) // color type = RGBA
        ihdr.put(0) // compression = deflate
        ihdr.put(0) // filter = adaptive
        ihdr.put(0) // interlace = none
        writePngChunk(out, "IHDR", ihdr.array())

        val rawScanlines = ByteArray(image.height * (1 + image.width * 4))
        var pos = 0
        for (y in 0 until image.height) {
            rawScanlines[pos++] = 0 // Filter type 0 (None)
            val rowOff = y * image.width
            for (x in 0 until image.width) {
                val argb = image.pixels[rowOff + x]
                rawScanlines[pos++] = ((argb ushr 16) and 0xFF).toByte()
                rawScanlines[pos++] = ((argb ushr 8) and 0xFF).toByte()
                rawScanlines[pos++] = (argb and 0xFF).toByte()
                rawScanlines[pos++] = ((argb ushr 24) and 0xFF).toByte()
            }
        }

        val compressed = deflateZlib(rawScanlines)
        writePngChunk(out, "IDAT", compressed)
        writePngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    internal fun decodePng(bytes: ByteArray): RgbaImage {
        require(bytes.size >= 8) { "PNG too short" }
        for (i in PNG_SIGNATURE.indices) {
            require(bytes[i] == PNG_SIGNATURE[i]) { "Invalid PNG signature" }
        }

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        var offset = 8
        var width = 0
        var height = 0
        var bitDepth = 0
        var colorType = -1
        var interlace = 0
        var palette: ByteArray? = null
        var trns: ByteArray? = null
        val idat = ByteArrayOutputStream()

        while (offset + 12 <= bytes.size) {
            val length = buf.getInt(offset)
            val type = String(bytes, offset + 4, 4, Charsets.US_ASCII)
            val dataStart = offset + 8
            val chunkEnd = dataStart.toLong() + length.toLong() + 4L
            require(length >= 0 && chunkEnd <= bytes.size.toLong()) { "Corrupt PNG chunk $type" }

            when (type) {
                "IHDR" -> {
                    require(length >= 13) { "Truncated PNG IHDR chunk ($length bytes)" }
                    width = buf.getInt(dataStart)
                    height = buf.getInt(dataStart + 4)
                    bitDepth = bytes[dataStart + 8].toInt() and 0xFF
                    colorType = bytes[dataStart + 9].toInt() and 0xFF
                    interlace = bytes[dataStart + 12].toInt() and 0xFF
                }
                "PLTE" -> palette = bytes.copyOfRange(dataStart, dataStart + length)
                "tRNS" -> trns = bytes.copyOfRange(dataStart, dataStart + length)
                "IDAT" -> idat.write(bytes, dataStart, length)
                "IEND" -> break
            }
            offset = chunkEnd.toInt()
        }

        require(width > 0 && height > 0 && width <= 4096 && height <= 4096) { "Unsupported PNG size ${width}x$height" }
        require(bitDepth == 8 && interlace == 0) { "Unsupported PNG bitDepth=$bitDepth interlace=$interlace" }

        val bpp = when (colorType) {
            0 -> 1 // Grayscale
            2 -> 3 // RGB
            3 -> 1 // Indexed palette
            4 -> 2 // Grayscale + Alpha
            6 -> 4 // RGBA
            else -> error("Unsupported PNG colorType=$colorType")
        }

        val stride = width * bpp
        val expectedRawSize = height.toLong() * (stride.toLong() + 1L)
        require(expectedRawSize <= MAX_DECODED_PNG_BYTES) { "PNG decoded size exceeds safety cap" }
        val inflated = inflateZlib(idat.toByteArray(), maxBytes = expectedRawSize.toInt() + 1024)
        require(inflated.size.toLong() >= expectedRawSize) { "Truncated PNG IDAT payload" }

        val prevRow = ByteArray(stride)
        val currRow = ByteArray(stride)
        val pixels = IntArray(width * height)

        var inPos = 0
        for (y in 0 until height) {
            val filterType = inflated[inPos++].toInt() and 0xFF
            for (i in 0 until stride) {
                val raw = inflated[inPos++].toInt() and 0xFF
                val a = if (i >= bpp) currRow[i - bpp].toInt() and 0xFF else 0
                val b = prevRow[i].toInt() and 0xFF
                val c = if (i >= bpp) prevRow[i - bpp].toInt() and 0xFF else 0
                val recon = when (filterType) {
                    0 -> raw
                    1 -> (raw + a) and 0xFF
                    2 -> (raw + b) and 0xFF
                    3 -> (raw + ((a + b) ushr 1)) and 0xFF
                    4 -> (raw + paethPredictor(a, b, c)) and 0xFF
                    else -> error("Unsupported PNG filter type $filterType")
                }
                currRow[i] = recon.toByte()
            }

            val rowOff = y * width
            for (x in 0 until width) {
                val idx = x * bpp
                pixels[rowOff + x] = when (colorType) {
                    0 -> {
                        val g = currRow[idx].toInt() and 0xFF
                        packArgb(255, g, g, g)
                    }
                    2 -> {
                        val r = currRow[idx].toInt() and 0xFF
                        val g = currRow[idx + 1].toInt() and 0xFF
                        val b = currRow[idx + 2].toInt() and 0xFF
                        packArgb(255, r, g, b)
                    }
                    3 -> {
                        val pal = requireNotNull(palette) { "Indexed PNG missing PLTE" }
                        val palIndex = currRow[idx].toInt() and 0xFF
                        val pOff = palIndex * 3
                        val r = pal[pOff].toInt() and 0xFF
                        val g = pal[pOff + 1].toInt() and 0xFF
                        val b = pal[pOff + 2].toInt() and 0xFF
                        val a = if (trns != null && palIndex < trns.size) trns[palIndex].toInt() and 0xFF else 255
                        packArgb(a, r, g, b)
                    }
                    4 -> {
                        val g = currRow[idx].toInt() and 0xFF
                        val a = currRow[idx + 1].toInt() and 0xFF
                        packArgb(a, g, g, g)
                    }
                    6 -> {
                        val r = currRow[idx].toInt() and 0xFF
                        val g = currRow[idx + 1].toInt() and 0xFF
                        val b = currRow[idx + 2].toInt() and 0xFF
                        val a = currRow[idx + 3].toInt() and 0xFF
                        packArgb(a, r, g, b)
                    }
                    else -> 0
                }
            }
            System.arraycopy(currRow, 0, prevRow, 0, stride)
        }
        return RgbaImage(width, height, pixels)
    }

    private fun paethPredictor(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = abs(p - a)
        val pb = abs(p - b)
        val pc = abs(p - c)
        return when {
            pa <= pb && pa <= pc -> a
            pb <= pc -> b
            else -> c
        }
    }

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val lenBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.size).array()
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value
        val crcBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc.toInt()).array()
        out.write(lenBuf)
        out.write(typeBytes)
        out.write(data)
        out.write(crcBuf)
    }

    private fun deflateZlib(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        try {
            deflater.setInput(input)
            deflater.finish()
            while (!deflater.finished()) {
                val count = deflater.deflate(buffer)
                if (count > 0) out.write(buffer, 0, count)
            }
        } finally {
            deflater.end()
        }
        return out.toByteArray()
    }

    private const val MAX_DECODED_PNG_BYTES = 64L * 1024L * 1024L

    private fun inflateZlib(input: ByteArray, maxBytes: Int): ByteArray {
        val inflater = Inflater()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var total = 0
        try {
            inflater.setInput(input)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count > 0) {
                    total += count
                    require(total <= maxBytes) { "PNG zlib stream exceeds limit ($maxBytes bytes)" }
                    out.write(buffer, 0, count)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
        } finally {
            inflater.end()
        }
        return out.toByteArray()
    }

    internal class RgbaImage(
        val width: Int,
        val height: Int,
        val pixels: IntArray,
    )

    // Clean 5x7 bold glyphs for '#' and '0'..'9'
    private val GLYPHS: Map<Char, List<String>> = mapOf(
        '#' to listOf(
            "01010",
            "01010",
            "11111",
            "01010",
            "11111",
            "01010",
            "01010",
        ),
        '0' to listOf(
            "01110",
            "11011",
            "11011",
            "11011",
            "11011",
            "11011",
            "01110",
        ),
        '1' to listOf(
            "00110",
            "01110",
            "11110",
            "00110",
            "00110",
            "00110",
            "11111",
        ),
        '2' to listOf(
            "01110",
            "11011",
            "00011",
            "00110",
            "01100",
            "11000",
            "11111",
        ),
        '3' to listOf(
            "01110",
            "11011",
            "00011",
            "00110",
            "00011",
            "11011",
            "01110",
        ),
        '4' to listOf(
            "00110",
            "01110",
            "11010",
            "11010",
            "11111",
            "00010",
            "00010",
        ),
        '5' to listOf(
            "11111",
            "11000",
            "11110",
            "00011",
            "00011",
            "11011",
            "01110",
        ),
        '6' to listOf(
            "01110",
            "11000",
            "11110",
            "11011",
            "11011",
            "11011",
            "01110",
        ),
        '7' to listOf(
            "11111",
            "00011",
            "00110",
            "00110",
            "01100",
            "01100",
            "01100",
        ),
        '8' to listOf(
            "01110",
            "11011",
            "11011",
            "01110",
            "11011",
            "11011",
            "01110",
        ),
        '9' to listOf(
            "01110",
            "11011",
            "11011",
            "01111",
            "00011",
            "11011",
            "01110",
        ),
    )
}
