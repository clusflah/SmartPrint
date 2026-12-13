package com.smartprint.app.driver.encoder

import android.graphics.Bitmap
import com.smartprint.app.model.DuplexMode
import com.smartprint.app.model.PaperSize
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

/**
 * Standard PJL + PCL 5e / PCL 3 Raster encoder for USB & Port 9100 office printers
 * (HP LaserJet/OfficeJet, Brother HL/DCP/MFC, Samsung, Xerox, Lenovo, Ricoh, Kyocera, etc.).
 * Uses Floyd-Steinberg error-diffusion dithering and PCL Mode 2 (TIFF PackBits) row compression.
 */
object PclRasterEncoder {

    private const val ESC = "\u001B"
    private const val UEL = "\u001B%-12345X"

    fun encode(
        pages: List<Bitmap>,
        output: OutputStream,
        dpi: Int,
        paperSize: PaperSize,
        copies: Int,
        duplexMode: DuplexMode,
        onPageEncoded: ((Int, Int) -> Unit)? = null
    ) {
        val bos = BufferedOutputStream(output, 32 * 1024)

        fun writeCmd(cmd: String) {
            bos.write(cmd.toByteArray(StandardCharsets.US_ASCII))
        }

        val safeCopies = copies.coerceIn(1, 99)
        // When duplex + multiple copies, collate in software so page 1 & page 2 stay front/back on each sheet
        val collateCopiesInHost = duplexMode != DuplexMode.ONE_SIDED && safeCopies > 1
        val pclCopies = if (collateCopiesInHost) 1 else safeCopies
        val hostLoops = if (collateCopiesInHost) safeCopies else 1

        // PJL Job Header
        writeCmd(UEL)
        writeCmd("@PJL JOB NAME=\"SmartPrint\"\r\n")
        writeCmd("@PJL SET RESOLUTION=$dpi\r\n")
        writeCmd("@PJL SET COPIES=$pclCopies\r\n")
        when (duplexMode) {
            DuplexMode.ONE_SIDED -> writeCmd("@PJL SET DUPLEX=OFF\r\n")
            DuplexMode.TWO_SIDED_LONG_EDGE -> {
                writeCmd("@PJL SET DUPLEX=ON\r\n")
                writeCmd("@PJL SET BINDING=LONGEDGE\r\n")
            }
            DuplexMode.TWO_SIDED_SHORT_EDGE -> {
                writeCmd("@PJL SET DUPLEX=ON\r\n")
                writeCmd("@PJL SET BINDING=SHORTEDGE\r\n")
            }
        }
        writeCmd("@PJL ENTER LANGUAGE=PCL\r\n")

        // PCL Printer Reset & Global Page Setup (duplex set immediately after reset before paper/raster)
        writeCmd("${ESC}E")
        val duplexCode = when (duplexMode) {
            DuplexMode.ONE_SIDED -> 0
            DuplexMode.TWO_SIDED_LONG_EDGE -> 1
            DuplexMode.TWO_SIDED_SHORT_EDGE -> 2
        }
        writeCmd("${ESC}&l${duplexCode}S")
        writeCmd("${ESC}&l${pclPaperCode(paperSize)}A")
        writeCmd("${ESC}&l0O") // Portrait (pages are already rotated during rendering)
        writeCmd("${ESC}&l${pclCopies}X")
        writeCmd("${ESC}&l0E") // Top margin = 0
        writeCmd("${ESC}*t${dpi}R") // Raster resolution

        val totalWorkPages = pages.size * hostLoops
        var encodedSoFar = 0
        for (copyIdx in 0 until hostLoops) {
            pages.forEachIndexed { _, bitmap ->
                writeCmd("${ESC}*p0x0Y") // Cursor at (0,0)
                writeCmd("${ESC}*r1A")   // Start raster graphics at current cursor
                writeCmd("${ESC}*b2M")   // Compression method 2: TIFF PackBits

                val monoRows = ditherToMonoRows(bitmap)
                for (row in monoRows) {
                    val compressed = compressTiffPackBits(row)
                    writeCmd("${ESC}*b${compressed.size}W")
                    bos.write(compressed)
                }

                writeCmd("${ESC}*rC") // End raster graphics
                bos.write(0x0C)       // Form Feed
                encodedSoFar++
                onPageEncoded?.invoke(encodedSoFar, totalWorkPages)
            }
        }

        // PCL Reset + PJL End Job
        writeCmd("${ESC}E")
        writeCmd(UEL)
        writeCmd("@PJL EOJ\r\n")
        writeCmd(UEL)
        bos.flush()
    }

    internal fun pclPaperCode(paperSize: PaperSize): Int = when (paperSize) {
        PaperSize.LETTER -> 2
        PaperSize.A5 -> 25
        PaperSize.A4 -> 26
        PaperSize.B5 -> 45
        PaperSize.PHOTO_4X6 -> 74
    }

    /**
     * Converts an ARGB Bitmap into 1-bit monochrome scanlines (1 = black ink, 0 = white paper)
     * using Floyd-Steinberg error diffusion dithering.
     */
    internal fun ditherToMonoRows(bitmap: Bitmap): List<ByteArray> {
        val w = bitmap.width
        val h = bitmap.height
        val rowBytesLen = (w + 7) / 8
        val pixels = IntArray(w)

        var errCurr = FloatArray(w + 2)
        var errNext = FloatArray(w + 2)
        val rows = ArrayList<ByteArray>(h)

        for (y in 0 until h) {
            bitmap.getPixels(pixels, 0, w, 0, y, w, 1)
            val packedRow = ByteArray(rowBytesLen)
            errNext.fill(0f)

            for (x in 0 until w) {
                val px = pixels[x]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val lum = (0.299f * r + 0.587f * g + 0.114f * b) + errCurr[x + 1]
                val isBlack = lum < 128f
                val quantErr = lum - (if (isBlack) 0f else 255f)

                if (isBlack) {
                    val byteIdx = x ushr 3
                    val bitMask = 0x80 ushr (x and 7)
                    packedRow[byteIdx] = (packedRow[byteIdx].toInt() or bitMask).toByte()
                }

                // Distribute Floyd-Steinberg error
                errCurr[x + 2] += quantErr * (7f / 16f)
                errNext[x] += quantErr * (3f / 16f)
                errNext[x + 1] += quantErr * (5f / 16f)
                errNext[x + 2] += quantErr * (1f / 16f)
            }

            // Trim trailing zero bytes to shrink payload dramatically
            var lastNonZero = packedRow.size - 1
            while (lastNonZero >= 0 && packedRow[lastNonZero].toInt() == 0) {
                lastNonZero--
            }
            val trimmed = if (lastNonZero < 0) ByteArray(0) else packedRow.copyOf(lastNonZero + 1)
            rows.add(trimmed)

            val tmp = errCurr
            errCurr = errNext
            errNext = tmp
        }

        return rows
    }

    /**
     * TIFF PackBits compression (PCL compression mode 2).
     */
    internal fun compressTiffPackBits(data: ByteArray): ByteArray {
        if (data.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream(data.size)
        var i = 0
        val n = data.size
        while (i < n) {
            var run = 1
            while (i + run < n && run < 128 && data[i + run] == data[i]) {
                run++
            }
            if (run >= 3) {
                // Repeat byte: control = (257 - run) i.e. -(run - 1)
                out.write((257 - run) and 0xFF)
                out.write(data[i].toInt() and 0xFF)
                i += run
            } else {
                val start = i
                var lit = 0
                while (i < n && lit < 128) {
                    var nextRun = 1
                    while (i + nextRun < n && nextRun < 3 && data[i + nextRun] == data[i]) {
                        nextRun++
                    }
                    if (nextRun >= 3 && lit > 0) break
                    i++
                    lit++
                }
                out.write((lit - 1) and 0xFF)
                out.write(data, start, lit)
            }
        }
        return out.toByteArray()
    }
}
