package com.smartprint.app.driver.encoder

import android.graphics.Bitmap
import com.smartprint.app.model.DuplexMode
import com.smartprint.app.model.PrintQuality
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Apple AirPrint URF (UNIRAST) encoder.
 * Widely supported by virtually all Wi-Fi HP, Canon, Epson, Brother printers manufactured since 2012.
 */
object UrfEncoder {

    fun encode(
        pages: List<Bitmap>,
        output: OutputStream,
        dpi: Int,
        color: Boolean,
        duplexMode: DuplexMode,
        quality: PrintQuality,
        onPageEncoded: ((Int, Int) -> Unit)? = null
    ) {
        val bos = BufferedOutputStream(output, 32 * 1024)

        // 12-byte UNIRAST file header: "UNIRAST\0" + pageCount (uint32 BE)
        val fileHeader = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        fileHeader.put("UNIRAST".toByteArray(Charsets.US_ASCII))
        fileHeader.put(0)
        fileHeader.putInt(pages.size)
        bos.write(fileHeader.array())

        val bpp = if (color) 3 else 1
        pages.forEachIndexed { idx, bitmap ->
            val pageHeader = buildPageHeader(
                widthPx = bitmap.width,
                heightPx = bitmap.height,
                dpi = dpi,
                color = color,
                duplexMode = duplexMode,
                quality = quality
            )
            bos.write(pageHeader)
            encodePageBody(bitmap, bpp, bos)
            onPageEncoded?.invoke(idx + 1, pages.size)
        }
        bos.flush()
    }

    internal fun buildPageHeader(
        widthPx: Int,
        heightPx: Int,
        dpi: Int,
        color: Boolean,
        duplexMode: DuplexMode,
        quality: PrintQuality
    ): ByteArray {
        val buf = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        buf.put(0, if (color) 24.toByte() else 8.toByte()) // bits per pixel
        buf.put(1, if (color) 1.toByte() else 0.toByte())  // 1=sRGB, 0=sGray
        val duplexByte = when (duplexMode) {
            DuplexMode.ONE_SIDED -> 0
            DuplexMode.TWO_SIDED_SHORT_EDGE -> 1
            DuplexMode.TWO_SIDED_LONG_EDGE -> 2
        }
        buf.put(2, duplexByte.toByte())
        buf.put(3, quality.ippEnum.toByte())
        // bytes 4..11 reserved zeros
        buf.putInt(12, widthPx)
        buf.putInt(16, heightPx)
        buf.putInt(20, dpi)
        // bytes 24..31 reserved zeros
        return buf.array()
    }

    private fun encodePageBody(bitmap: Bitmap, bpp: Int, out: OutputStream) {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width)
        var prevLine = ByteArray(width * bpp)
        var currLine = ByteArray(width * bpp)
        var hasPrev = false
        var repeatCount = 0

        for (y in 0 until height) {
            bitmap.getPixels(pixels, 0, width, 0, y, width, 1)
            PwgRasterEncoder.convertPixelsToScanline(pixels, currLine, bpp)

            if (hasPrev && prevLine.contentEquals(currLine) && repeatCount < 255) {
                repeatCount++
            } else {
                if (hasPrev) {
                    out.write(repeatCount and 0xFF)
                    out.write(PwgRasterEncoder.compressPackBitsLine(prevLine, width, bpp))
                }
                val tmp = prevLine
                prevLine = currLine
                currLine = tmp
                hasPrev = true
                repeatCount = 0
            }
        }
        if (hasPrev) {
            out.write(repeatCount and 0xFF)
            out.write(PwgRasterEncoder.compressPackBitsLine(prevLine, width, bpp))
        }
    }
}
