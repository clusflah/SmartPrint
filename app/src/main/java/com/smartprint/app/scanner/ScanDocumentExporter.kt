package com.smartprint.app.scanner

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.smartprint.app.model.DocumentQuad
import com.smartprint.app.model.PaperSize
import com.smartprint.app.model.ScanOutputFormat
import com.smartprint.app.model.ScannedPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Processes scanned pages (EXIF orientation fix, automatic document boundary detection,
 * perspective rectification/crop, rotation, adaptive shadow-removal document enhancement),
 * builds crisp A4 PDFs or JPEGs, exports them to Downloads/SmartPrint, and provides FileProvider URIs.
 */
class ScanDocumentExporter(private val context: Context) {

    private val scanWorkDir: File
        get() = File(context.cacheDir, "smartprint_scans").apply { mkdirs() }

    fun createCameraCaptureFile(): Pair<File, Uri> {
        val file = File(scanWorkDir, "cam_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return file to uri
    }

    /**
     * Automatically detects the 4 corners of the document in [imageFile] (in EXIF-upright normalized coords)
     * using the Hybrid Cascade engine (Tier 1: DocAligner LCNet100 ONNX -> Tier 2: DocumentRectifier CV fallback).
     */
    suspend fun detectDocumentQuad(imageFile: File): DocumentQuad? =
        detectDocumentQuadWithDetails(imageFile).quad

    /**
     * Detailed detection returning both the normalized [DocumentQuad] and engine provenance
     * ([DetectionEngine.ENGINE_ONNX] / [DetectionEngine.ENGINE_CV_FALLBACK] / [DetectionEngine.NONE]).
     */
    suspend fun detectDocumentQuadWithDetails(imageFile: File): DocumentDetectionResult =
        withContext(Dispatchers.Default) {
            val preview = decodeUprightScaled(imageFile, maxDim = 960)
                ?: return@withContext DocumentDetectionResult(
                    quad = null,
                    engine = DetectionEngine.NONE,
                    detail = "Failed to decode image preview"
                )
            try {
                HybridDocumentDetector.detectDocumentQuad(context, preview)
            } finally {
                if (!preview.isRecycled) preview.recycle()
            }
        }

    /**
     * Applies non-destructive pipeline on [page.originalFile]:
     * EXIF upright -> perspective rectification (if [cropQuad] is set) -> rotation -> adaptive enhancement.
     */
    suspend fun processPage(
        page: ScannedPage,
        newRotationDeg: Int,
        enhance: Boolean,
        cropQuad: DocumentQuad? = page.cropQuad,
        autoDetectedQuad: DocumentQuad? = page.autoDetectedQuad
    ): ScannedPage = withContext(Dispatchers.IO) {
        val normalizedRot = ((newRotationDeg % 360) + 360) % 360
        val effectiveQuad = cropQuad?.takeIf { !it.isFullPage(0.008f) && it.isConvex() }
        val exifNeedsFix = readExifRotation(page.originalFile) != 0

        if (normalizedRot == 0 && !enhance && effectiveQuad == null && !exifNeedsFix) {
            return@withContext page.copy(
                displayFile = page.originalFile,
                rotationDeg = 0,
                enhanced = false,
                cropQuad = null,
                autoDetectedQuad = autoDetectedQuad
            )
        }

        val src = decodeUprightScaled(page.originalFile, maxDim = 2400) ?: return@withContext page
        var working = src
        try {
            if (effectiveQuad != null) {
                val rectified = DocumentRectifier.rectifyBitmap(working, effectiveQuad, maxOutputDim = 2400)
                if (rectified !== working) working.recycle()
                working = rectified
            }
            if (normalizedRot != 0) {
                val matrix = Matrix().apply { postRotate(normalizedRot.toFloat()) }
                val rotated = Bitmap.createBitmap(working, 0, 0, working.width, working.height, matrix, true)
                if (rotated !== working) working.recycle()
                working = rotated
            }
            if (enhance) {
                val enhancedBmp = enhanceDocumentBitmap(working)
                if (enhancedBmp !== working) working.recycle()
                working = enhancedBmp
            }
            val outFile = File(scanWorkDir, "proc_${System.currentTimeMillis()}.jpg")
            FileOutputStream(outFile).use { fos ->
                working.compress(Bitmap.CompressFormat.JPEG, 92, fos)
            }
            page.copy(
                displayFile = outFile,
                rotationDeg = normalizedRot,
                enhanced = enhance,
                cropQuad = effectiveQuad,
                autoDetectedQuad = autoDetectedQuad
            )
        } finally {
            if (!working.isRecycled) working.recycle()
        }
    }

    suspend fun buildMergedPdf(pages: List<ScannedPage>): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(pages.isNotEmpty()) { "没有可导出的扫描页面" }
            val pdfDoc = PdfDocument()
            val a4W = PaperSize.A4.widthPoints
            val a4H = PaperSize.A4.heightPoints
            val margin = 12f
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

            pages.forEachIndexed { idx, page ->
                val bmp = decodeUprightScaled(page.displayFile, maxDim = 2480)
                    ?: throw IOException("无法解码第 ${idx + 1} 页扫描图像")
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
                    c.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh), paint)
                    pdfDoc.finishPage(pdfPage)
                } finally {
                    bmp.recycle()
                }
            }

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(scanWorkDir, "SmartPrint_Scan_$stamp.pdf")
            FileOutputStream(outFile).use { pdfDoc.writeTo(it) }
            pdfDoc.close()
            outFile
        }
    }

    /**
     * Exports scanned pages to system Downloads/SmartPrint as PDF or JPEG (no storage permission needed on API 29+).
     */
    suspend fun exportToDevice(
        pages: List<ScannedPage>,
        format: ScanOutputFormat
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(pages.isNotEmpty()) { "没有可保存的扫描页面" }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            if (format == ScanOutputFormat.PDF) {
                val pdfFile = buildMergedPdf(pages).getOrThrow()
                val fileName = "SmartPrint_Scan_$stamp.pdf"
                saveToDownloads(pdfFile, fileName, "application/pdf")
                "已保存到「下载/SmartPrint/$fileName」"
            } else {
                pages.forEachIndexed { idx, page ->
                    val fileName = if (pages.size == 1) {
                        "SmartPrint_Scan_$stamp.jpg"
                    } else {
                        "SmartPrint_Scan_${stamp}_P${idx + 1}.jpg"
                    }
                    saveToDownloads(page.displayFile, fileName, "image/jpeg")
                }
                "已保存 ${pages.size} 张 JPEG 到「下载/SmartPrint」"
            }
        }
    }

    fun getShareUri(file: File): Uri {
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    private fun saveToDownloads(sourceFile: File, displayName: String, mimeType: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SmartPrint")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("无法创建保存文件")
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            } ?: throw IOException("无法写入保存文件")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            val targetDir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "SmartPrint").apply { mkdirs() }
            val target = File(targetDir, displayName)
            sourceFile.copyTo(target, overwrite = true)
        }
    }

    /**
     * Adaptive illumination-normalized document enhancement:
     * Estimates smooth local paper background brightness (erasing dark text at low resolution),
     * divides out shadows/uneven lighting (such as book-spine shadows), and stretches text contrast
     * to produce crisp white paper with sharp dark ink.
     */
    private fun enhanceDocumentBitmap(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height

        // 1. Estimate smooth local background luminance on a tiny downscaled copy
        val bgW = max(24, (w / 18f).roundToInt()).coerceAtMost(140)
        val bgH = max(24, (h / 18f).roundToInt()).coerceAtMost(140)
        val tiny = Bitmap.createScaledBitmap(source, bgW, bgH, true)
        val tinyPx = IntArray(bgW * bgH)
        tiny.getPixels(tinyPx, 0, bgW, 0, 0, bgW, bgH)
        tiny.recycle()

        val bgLum = FloatArray(bgW * bgH) { i ->
            val c = tinyPx[i]
            0.299f * ((c ushr 16) and 0xFF) + 0.587f * ((c ushr 8) and 0xFF) + 0.114f * (c and 0xFF)
        }
        // Small dilation (radius 2) removes dark text strokes from the background map, then blur smooths it
        val bgDilated = dilateSeparable(bgLum, bgW, bgH, radius = 2)
        val bgSmooth = blurSeparable(blurSeparable(bgDilated, bgW, bgH, radius = 3), bgW, bgH, radius = 3)

        val bgPixels = IntArray(bgW * bgH) { i ->
            val v = bgSmooth[i].roundToInt().coerceIn(24, 255)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val bgSmallBmp = Bitmap.createBitmap(bgPixels, bgW, bgH, Bitmap.Config.ARGB_8888)
        val bgFullBmp = Bitmap.createScaledBitmap(bgSmallBmp, w, h, true)
        bgSmallBmp.recycle()

        val srcRow = IntArray(w)
        val bgRow = IntArray(w)
        val outRow = IntArray(w)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

        try {
            for (y in 0 until h) {
                source.getPixels(srcRow, 0, w, 0, y, w, 1)
                bgFullBmp.getPixels(bgRow, 0, w, 0, y, w, 1)
                for (x in 0 until w) {
                    val c = srcRow[x]
                    val r = (c ushr 16) and 0xFF
                    val g = (c ushr 8) and 0xFF
                    val b = c and 0xFF
                    val lum = 0.299f * r + 0.587f * g + 0.114f * b
                    val bg = max(32f, (bgRow[x] and 0xFF).toFloat())

                    // Shadow-normalized ratio: paper background maps near 1.0, dark text maps much lower
                    val ratio = (lum / bg).coerceIn(0f, 1.15f)
                    // Stretch contrast: ratios >= 0.88 snap to clean white, dark ink deepens smoothly
                    val stretched = ((ratio - 0.22f) / 0.66f).coerceIn(0f, 1f)
                    val v = (stretched * 255f).roundToInt().coerceIn(0, 255)
                    outRow[x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                }
                out.setPixels(outRow, 0, w, 0, y, w, 1)
            }
        } finally {
            bgFullBmp.recycle()
        }
        return out
    }

    private fun dilateSeparable(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val tmp = FloatArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var m = 0f
                for (k in max(0, x - radius)..min(w - 1, x + radius)) {
                    val v = src[row + k]
                    if (v > m) m = v
                }
                tmp[row + x] = m
            }
        }
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var m = 0f
                for (k in max(0, y - radius)..min(h - 1, y + radius)) {
                    val v = tmp[k * w + x]
                    if (v > m) m = v
                }
                out[y * w + x] = m
            }
        }
        return out
    }

    private fun blurSeparable(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val tmp = FloatArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var sum = 0f
                var cnt = 0
                for (k in max(0, x - radius)..min(w - 1, x + radius)) {
                    sum += src[row + k]
                    cnt++
                }
                tmp[row + x] = sum / cnt
            }
        }
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var sum = 0f
                var cnt = 0
                for (k in max(0, y - radius)..min(h - 1, y + radius)) {
                    sum += tmp[k * w + x]
                    cnt++
                }
                out[y * w + x] = sum / cnt
            }
        }
        return out
    }

    companion object {
        fun readExifRotation(file: File): Int {
            return runCatching {
                val exif = ExifInterface(file.absolutePath)
                when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            }.getOrDefault(0)
        }

        /**
         * Decodes an image file scaled down to fit within [maxDim], automatically applying EXIF orientation
         * so portrait camera photos are always upright.
         */
        fun decodeUprightScaled(file: File, maxDim: Int): Bitmap? {
            if (!file.exists()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            val rot = readExifRotation(file)
            if (rot == 0) return raw
            val matrix = Matrix().apply { postRotate(rot.toFloat()) }
            val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            if (upright !== raw) raw.recycle()
            return upright
        }
    }
}
