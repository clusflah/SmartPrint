package com.smartprint.app.ocr

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.smartprint.app.model.PaperSize
import com.smartprint.app.model.ScannedPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.min

/**
 * Exports offline OCR results into:
 * 1. Plain UTF-8 .txt
 * 2. Spec-compliant OOXML Word (.docx)
 * 3. Dual-layer Searchable PDF (original crisp scanned image + transparent selectable OCR text layer)
 */
class OcrDocumentExporter(private val context: Context) {

    private val workDir: File
        get() = File(context.cacheDir, "smartprint_ocr").apply { mkdirs() }

    suspend fun exportTxt(text: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(text.isNotBlank()) { "没有可导出的识别文本" }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val fileName = "SmartPrint_OCR_$stamp.txt"
            saveBytesToDownloads(
                bytes = text.toByteArray(StandardCharsets.UTF_8),
                displayName = fileName,
                mimeType = "text/plain"
            )
            "已导出文本到「下载/SmartPrint/$fileName」"
        }
    }

    suspend fun exportDocx(text: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(text.isNotBlank()) { "没有可导出的识别文本" }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val fileName = "SmartPrint_OCR_$stamp.docx"
            val docxBytes = buildDocxBytes(text)
            saveBytesToDownloads(
                bytes = docxBytes,
                displayName = fileName,
                mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            )
            "已导出 Word 文档到「下载/SmartPrint/$fileName」"
        }
    }

    /**
     * Generates a Dual-Layer Searchable PDF:
     * Bottom layer = original high-resolution scanned image;
     * Top layer = invisible selectable/searchable OCR text aligned precisely to each line's bounding box.
     */
    suspend fun exportSearchablePdf(
        pages: List<ScannedPage>,
        ocrResults: List<OcrPageResult>
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(pages.isNotEmpty()) { "没有可生成双层 PDF 的扫描页面" }
            val pdfDoc = PdfDocument()
            val a4W = PaperSize.A4.widthPoints
            val a4H = PaperSize.A4.heightPoints
            val margin = 12f
            val imgPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            val invisibleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                // Alpha = 1 preserves selectable PDF text stream while remaining visually invisible over the scan
                color = Color.argb(1, 0, 0, 0)
            }

            val ocrByPage = ocrResults.associateBy { it.pageIndex }

            pages.forEachIndexed { idx, page ->
                val bmp = decodeScaled(page.displayFile, maxDim = 2400)
                    ?: throw IOException("无法解码第 ${idx + 1} 页图像")
                try {
                    val landscape = bmp.width > bmp.height
                    val pageW = if (landscape) a4H else a4W
                    val pageH = if (landscape) a4W else a4H
                    val info = PdfDocument.PageInfo.Builder(pageW, pageH, idx + 1).create()
                    val pdfPage = pdfDoc.startPage(info)
                    val c = pdfPage.canvas
                    c.drawColor(Color.WHITE)

                    val availW = pageW - margin * 2
                    val availH = pageH - margin * 2
                    val scale = min(availW / bmp.width, availH / bmp.height)
                    val dw = bmp.width * scale
                    val dh = bmp.height * scale
                    val left = (pageW - dw) / 2f
                    val top = (pageH - dh) / 2f

                    // Layer 1: Original scan image
                    c.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh), imgPaint)

                    // Layer 2: Aligned invisible OCR text layer
                    val pageOcr = ocrByPage[idx]
                    if (pageOcr != null && pageOcr.imageWidth > 0 && pageOcr.imageHeight > 0) {
                        val scaleX = dw / pageOcr.imageWidth.toFloat()
                        val scaleY = dh / pageOcr.imageHeight.toFloat()
                        for (line in pageOcr.lines) {
                            val boxH = ((line.bottom - line.top) * scaleY).coerceIn(6f, 48f)
                            val boxW = ((line.right - line.left) * scaleX).coerceAtLeast(8f)
                            invisibleTextPaint.textSize = boxH * 0.85f
                            val measured = invisibleTextPaint.measureText(line.text).coerceAtLeast(1f)
                            invisibleTextPaint.textScaleX = (boxW / measured).coerceIn(0.4f, 2.0f)
                            val drawX = left + line.left * scaleX
                            val drawBaselineY = top + line.bottom * scaleY - boxH * 0.12f
                            c.drawText(line.text, drawX, drawBaselineY, invisibleTextPaint)
                        }
                    }

                    pdfDoc.finishPage(pdfPage)
                } finally {
                    bmp.recycle()
                }
            }

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val fileName = "SmartPrint_Searchable_$stamp.pdf"
            val tempFile = File(workDir, fileName)
            FileOutputStream(tempFile).use { pdfDoc.writeTo(it) }
            pdfDoc.close()

            saveBytesToDownloads(
                bytes = tempFile.readBytes(),
                displayName = fileName,
                mimeType = "application/pdf"
            )
            runCatching { tempFile.delete() }
            "已导出双层可搜索 PDF 到「下载/SmartPrint/$fileName」"
        }
    }

    private fun saveBytesToDownloads(bytes: ByteArray, displayName: String, mimeType: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SmartPrint")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("无法在下载目录创建文件")
            resolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw IOException("无法写入导出文件")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "SmartPrint").apply { mkdirs() }
            File(dir, displayName).writeBytes(bytes)
        }
    }

    private fun decodeScaled(file: File, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
        return BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample }
        )
    }

    companion object {
        /**
         * Builds a valid minimal OOXML .docx byte array from plain text lines (unit-testable on JVM).
         */
        fun buildDocxBytes(text: String): ByteArray {
            val paragraphsXml = buildString {
                for (line in text.lines()) {
                    val escaped = escapeXml(line)
                    append("<w:p><w:r><w:rPr><w:sz w:val=\"22\"/></w:rPr><w:t xml:space=\"preserve\">")
                    append(escaped)
                    append("</w:t></w:r></w:p>")
                }
            }

            val contentTypes = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                  <Default Extension="xml" ContentType="application/xml"/>
                  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
                </Types>
            """.trimIndent()

            val rootRels = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
                </Relationships>
            """.trimIndent()

            val documentXml = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    $paragraphsXml
                    <w:sectPr>
                      <w:pgSz w:w="11906" w:h="16838"/>
                      <w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/>
                    </w:sectPr>
                  </w:body>
                </w:document>
            """.trimIndent()

            val baos = ByteArrayOutputStream()
            ZipOutputStream(baos).use { zos ->
                writeEntry(zos, "[Content_Types].xml", contentTypes)
                writeEntry(zos, "_rels/.rels", rootRels)
                writeEntry(zos, "word/document.xml", documentXml)
            }
            return baos.toByteArray()
        }

        private fun writeEntry(zos: ZipOutputStream, name: String, xml: String) {
            zos.putNextEntry(ZipEntry(name))
            zos.write(xml.toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }

        private fun escapeXml(input: String): String = buildString(input.length) {
            for (ch in input) {
                when (ch) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> if (ch >= ' ' || ch == '\t') append(ch)
                }
            }
        }
    }
}
