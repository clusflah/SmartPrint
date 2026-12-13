package com.smartprint.app.driver.encoder

import android.graphics.Bitmap
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Mopria PCLm (application/PCLm) encoder.
 * PCLm is a constrained PDF 1.7 container where each page consists of JPEG-compressed horizontal strips.
 * Widely supported across Mopria-certified HP, Canon, Epson, Brother, and Pantum printers.
 */
object PclmEncoder {

    private const val STRIP_HEIGHT = 64

    fun encode(
        pages: List<Bitmap>,
        output: OutputStream,
        dpi: Int,
        jpegQuality: Int = 88,
        onPageEncoded: ((Int, Int) -> Unit)? = null
    ) {
        val out = CountingOutputStream(BufferedOutputStream(output, 32 * 1024))
        val objectOffsets = mutableMapOf<Int, Long>()
        var nextObjId = 3 // 1 = Catalog, 2 = Pages

        fun writeAscii(text: String) {
            out.write(text.toByteArray(StandardCharsets.US_ASCII))
        }

        fun beginObj(id: Int) {
            objectOffsets[id] = out.bytesWritten
            writeAscii("$id 0 obj\n")
        }

        fun endObj() {
            writeAscii("endobj\n")
        }

        // PCLm / PDF 1.7 Header
        writeAscii("%PDF-1.7\n%PCLm 1.0\n")

        val pageObjectIds = mutableListOf<Int>()
        val scale = 72.0 / dpi.toDouble()

        pages.forEachIndexed { pageIndex, bitmap ->
            val pageWidthPts = bitmap.width * scale
            val pageHeightPts = bitmap.height * scale

            val stripEntries = mutableListOf<Triple<String, Int, Pair<Int, Int>>>() // name, objId, (yStart, stripH)
            var y = 0
            var stripNum = 0
            while (y < bitmap.height) {
                val h = STRIP_HEIGHT.coerceAtMost(bitmap.height - y)
                val stripBmp = Bitmap.createBitmap(bitmap, 0, y, bitmap.width, h)
                val jpegBytes = ByteArrayOutputStream().use { baos ->
                    stripBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, baos)
                    baos.toByteArray()
                }
                if (stripBmp !== bitmap) stripBmp.recycle()

                val imgObjId = nextObjId++
                beginObj(imgObjId)
                writeAscii(
                    "<< /Type /XObject /Subtype /Image " +
                        "/Width ${bitmap.width} /Height $h " +
                        "/ColorSpace /DeviceRGB /BitsPerComponent 8 " +
                        "/Filter /DCTDecode /Length ${jpegBytes.size} >>\nstream\n"
                )
                out.write(jpegBytes)
                writeAscii("\nendstream\n")
                endObj()

                stripEntries.add(Triple("Image$stripNum", imgObjId, y to h))
                stripNum++
                y += h
            }

            // Content stream drawing strips from top to bottom in PDF coordinate space (origin bottom-left)
            val contentStream = buildString {
                append(String.format(Locale.US, "%.6f 0 0 %.6f 0 0 cm\n", scale, scale))
                for ((name, _, pos) in stripEntries) {
                    val (yTop, stripH) = pos
                    val pdfY = bitmap.height - yTop - stripH
                    append("q\n")
                    append("${bitmap.width} 0 0 $stripH 0 $pdfY cm\n")
                    append("/$name Do\n")
                    append("Q\n")
                }
            }.toByteArray(StandardCharsets.US_ASCII)

            val contentObjId = nextObjId++
            beginObj(contentObjId)
            writeAscii("<< /Length ${contentStream.size} >>\nstream\n")
            out.write(contentStream)
            writeAscii("\nendstream\n")
            endObj()

            val pageObjId = nextObjId++
            pageObjectIds.add(pageObjId)
            val xObjDict = stripEntries.joinToString(" ") { (name, id, _) -> "/$name $id 0 R" }
            beginObj(pageObjId)
            writeAscii(
                String.format(
                    Locale.US,
                    "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 %.2f %.2f] " +
                        "/Resources << /XObject << %s >> >> /Contents %d 0 R >>\n",
                    pageWidthPts,
                    pageHeightPts,
                    xObjDict,
                    contentObjId
                )
            )
            endObj()

            onPageEncoded?.invoke(pageIndex + 1, pages.size)
        }

        // Object 2: Pages
        val kidsStr = pageObjectIds.joinToString(" ") { "$it 0 R" }
        beginObj(2)
        writeAscii("<< /Type /Pages /Count ${pageObjectIds.size} /Kids [ $kidsStr ] >>\n")
        endObj()

        // Object 1: Catalog
        beginObj(1)
        writeAscii("<< /Type /Catalog /Pages 2 0 R >>\n")
        endObj()

        // Cross-reference table
        val xrefOffset = out.bytesWritten
        val totalObjs = nextObjId
        writeAscii("xref\n0 $totalObjs\n")
        writeAscii("0000000000 65535 f \n")
        for (id in 1 until totalObjs) {
            val offset = objectOffsets[id] ?: 0L
            writeAscii(String.format(Locale.US, "%010d 00000 n \n", offset))
        }

        writeAscii("trailer\n<< /Size $totalObjs /Root 1 0 R >>\n")
        writeAscii("startxref\n$xrefOffset\n%%EOF\n")
        out.flush()
    }

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            bytesWritten += len
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }
}
