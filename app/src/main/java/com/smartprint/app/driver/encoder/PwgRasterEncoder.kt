package com.smartprint.app.driver.encoder

import android.graphics.Bitmap
import com.smartprint.app.model.DuplexMode
import com.smartprint.app.model.PaperSize
import com.smartprint.app.model.PrintQuality
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * PWG 5102.4 compliant IPP Everywhere PWG Raster (RaS2) encoder.
 * Supports 24-bit sRGB (colorSpace=19) and 8-bit sGray (colorSpace=18) with PWG PackBits compression.
 */
object PwgRasterEncoder {

    private const val HEADER_SIZE = 1796
    private const val COLOR_SPACE_SGRAY = 18
    private const val COLOR_SPACE_SRGB = 19

    fun encode(
        pages: List<Bitmap>,
        output: OutputStream,
        dpi: Int,
        paperSize: PaperSize,
        color: Boolean,
        duplexMode: DuplexMode,
        quality: PrintQuality,
        onPageEncoded: ((Int, Int) -> Unit)? = null
    ) {
        val bos = BufferedOutputStream(output, 32 * 1024)
        // PWG Raster sync word: "RaS2" (Big-Endian)
        bos.write(byteArrayOf('R'.code.toByte(), 'a'.code.toByte(), 'S'.code.toByte(), '2'.code.toByte()))

        val bpp = if (color) 3 else 1
        pages.forEachIndexed { pageIndex, bitmap ->
            val header = buildPageHeader(
                widthPx = bitmap.width,
                heightPx = bitmap.height,
                dpi = dpi,
                paperSize = paperSize,
                color = color,
                duplexMode = duplexMode,
                quality = quality,
                totalPages = pages.size
            )
            bos.write(header)
            encodeRasterBitmap(bitmap, bpp, bos)
            onPageEncoded?.invoke(pageIndex + 1, pages.size)
        }
        bos.flush()
    }

    internal fun buildPageHeader(
        widthPx: Int,
        heightPx: Int,
        dpi: Int,
        paperSize: PaperSize,
        color: Boolean,
        duplexMode: DuplexMode,
        quality: PrintQuality,
        totalPages: Int
    ): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)

        // 0..63: MediaClass = "PwgRaster"
        val magic = "PwgRaster".toByteArray(StandardCharsets.US_ASCII)
        buf.position(0)
        buf.put(magic)

        // 256: Duplex (0 = one-sided, 1 = two-sided)
        buf.putInt(256, if (duplexMode == DuplexMode.ONE_SIDED) 0 else 1)
        // 272: Tumble (1 = short-edge)
        buf.putInt(272, if (duplexMode == DuplexMode.TWO_SIDED_SHORT_EDGE) 1 else 0)
        // 276, 280: HWResolution[2]
        buf.putInt(276, dpi)
        buf.putInt(280, dpi)
        // 352, 356: PageSize[2] in points
        buf.putInt(352, paperSize.widthPoints)
        buf.putInt(356, paperSize.heightPoints)
        // 372, 376: cupsWidth, cupsHeight
        buf.putInt(372, widthPx)
        buf.putInt(376, heightPx)
        // 384: cupsBitsPerColor = 8
        buf.putInt(384, 8)
        // 388: cupsBitsPerPixel = 24 (sRGB) or 8 (sGray)
        val bytesPerPixel = if (color) 3 else 1
        buf.putInt(388, bytesPerPixel * 8)
        // 392: cupsBytesPerLine
        buf.putInt(392, widthPx * bytesPerPixel)
        // 396: cupsColorOrder = 0 (chunky)
        buf.putInt(396, 0)
        // 400: cupsColorSpace
        buf.putInt(400, if (color) COLOR_SPACE_SRGB else COLOR_SPACE_SGRAY)
        // 420: cupsNumColors
        buf.putInt(420, bytesPerPixel)
        // 428: TotalPageCount
        buf.putInt(428, totalPages)
        // 432, 436: CrossFeedTransform, FeedTransform
        buf.putInt(432, 1)
        buf.putInt(436, 1)
        // 456: PrintQuality
        buf.putInt(456, quality.ippEnum)

        return buf.array()
    }

    private fun encodeRasterBitmap(bitmap: Bitmap, bytesPerPixel: Int, out: OutputStream) {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width)
        var prevLine = ByteArray(width * bytesPerPixel)
        var currLine = ByteArray(width * bytesPerPixel)
        var hasPrev = false
        var repeatCount = 0

        for (y in 0 until height) {
            bitmap.getPixels(pixels, 0, width, 0, y, width, 1)
            convertPixelsToScanline(pixels, currLine, bytesPerPixel)

            if (hasPrev && prevLine.contentEquals(currLine) && repeatCount < 255) {
                repeatCount++
            } else {
                if (hasPrev) {
                    writeCompressedLine(prevLine, width, bytesPerPixel, repeatCount, out)
                }
                val tmp = prevLine
                prevLine = currLine
                currLine = tmp
                hasPrev = true
                repeatCount = 0
            }
        }
        if (hasPrev) {
            writeCompressedLine(prevLine, width, bytesPerPixel, repeatCount, out)
        }
    }

    internal fun convertPixelsToScanline(pixels: IntArray, dest: ByteArray, bytesPerPixel: Int) {
        if (bytesPerPixel == 3) {
            var di = 0
            for (px in pixels) {
                dest[di++] = ((px ushr 16) and 0xFF).toByte()
                dest[di++] = ((px ushr 8) and 0xFF).toByte()
                dest[di++] = (px and 0xFF).toByte()
            }
        } else {
            for (i in pixels.indices) {
                val px = pixels[i]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val lum = (77 * r + 150 * g + 29 * b) ushr 8
                dest[i] = lum.toByte()
            }
        }
    }

    /**
     * PWG PackBits compression for a single scanline with repeat count (0..255 => 1..256 lines).
     */
    internal fun compressPackBitsLine(line: ByteArray, widthPx: Int, bpp: Int): ByteArray {
        val out = ByteArrayOutputStream(line.size / 2 + 16)
        var x = 0
        while (x < widthPx) {
            // Count repeating pixels
            var run = 1
            while (x + run < widthPx && run < 128 && pixelsEqual(line, x, x + run, bpp)) {
                run++
            }
            if (run >= 2) {
                // Repeat run: control byte = (run - 1) in 0..127
                out.write(run - 1)
                out.write(line, x * bpp, bpp)
                x += run
            } else {
                // Literal sequence
                val startX = x
                var lit = 1
                while (startX + lit < widthPx && lit < 128) {
                    if (startX + lit + 1 < widthPx && pixelsEqual(line, startX + lit, startX + lit + 1, bpp)) {
                        break
                    }
                    lit++
                }
                // Control byte = 257 - lit (i.e., -lit + 1 unsigned, in 129..256 -> for lit=1 use repeat 0)
                if (lit == 1) {
                    out.write(0)
                    out.write(line, startX * bpp, bpp)
                } else {
                    out.write(257 - lit)
                    out.write(line, startX * bpp, lit * bpp)
                }
                x = startX + lit
            }
        }
        return out.toByteArray()
    }

    private fun writeCompressedLine(
        line: ByteArray,
        widthPx: Int,
        bpp: Int,
        repeatCount: Int,
        out: OutputStream
    ) {
        out.write(repeatCount and 0xFF)
        out.write(compressPackBitsLine(line, widthPx, bpp))
    }

    private fun pixelsEqual(line: ByteArray, pxA: Int, pxB: Int, bpp: Int): Boolean {
        val offA = pxA * bpp
        val offB = pxB * bpp
        for (i in 0 until bpp) {
            if (line[offA + i] != line[offB + i]) return false
        }
        return true
    }
}
