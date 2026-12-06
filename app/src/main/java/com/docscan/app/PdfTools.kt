package com.docscan.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import androidx.core.content.res.ResourcesCompat
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.multipdf.Splitter
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.util.Matrix
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/** Standard PDF page sizes, in points (1 pt = 1/72 inch). */
enum class PdfPageSize(val label: String, val widthPt: Int, val heightPt: Int) {
    A4("A4", 595, 842),
    A3("A3", 842, 1191),
    LETTER("Letter", 612, 792),
    LEGAL("Legal", 612, 1008),
}

/** Result of [PdfTools.compressPdf]: the new size and how many page images
 *  could not be recompressed (they were left untouched). */
data class PdfCompressResult(val sizeBytes: Long, val skippedImages: Int)
data class PdfOptions(
    val pageSize: PdfPageSize = PdfPageSize.A4,
    val landscape: Boolean = false,
    val marginPt: Int = 36,
    val jpegQuality: Int = 92,
    val password: String? = null,
    val watermark: String? = null,
)

/**
 * PDF tools: create from images (Android PdfDocument), merge / split /
 * reorder / rotate / compress / password-protect / watermark (pdfbox-android
 * 2.0.27.0, Apache-2.0). All functions do blocking I/O: call from
 * Dispatchers.IO. Every function throws on failure — callers show the
 * message to the user.
 */
object PdfTools {

    private var pdfBoxReady = false

    /** pdfbox-android needs its assets initialised once per process. */
    @Synchronized
    fun ensurePdfBox(context: Context) {
        if (!pdfBoxReady) {
            PDFBoxResourceLoader.init(context.applicationContext)
            pdfBoxReady = true
        }
    }

    /** Page width/height in points after applying [options] orientation. */
    fun pageDimensions(options: PdfOptions): Pair<Int, Int> =
        if (options.landscape) options.pageSize.heightPt to options.pageSize.widthPt
        else options.pageSize.widthPt to options.pageSize.heightPt

    /**
     * Create a PDF from [pageFiles] (image files, in order) and write it to
     * [outFile]. One image per page, fitted inside the margins. If
     * [options.password] is set, the result is encrypted afterwards.
     */
    fun imagesToPdf(context: Context, pageFiles: List<File>, outFile: File, options: PdfOptions) {
        require(pageFiles.isNotEmpty()) { "No pages to export" }
        // Warm theme (Theme Push 2): the watermark used to render in
        // Typeface.DEFAULT — the phone's font on the user's device — so
        // exported PDFs carried the cursive face. The bundled Roboto
        // Bold (fetched at build time) is used instead; the fallback
        // keeps exports working if the font ever fails to load.
        val watermarkTypeface = runCatching {
            ResourcesCompat.getFont(context, R.font.roboto_bold)
        }.getOrNull()
        val (pageW, pageH) = pageDimensions(options)
        val doc = PdfDocument()
        try {
            pageFiles.forEachIndexed { index, file ->
                val bitmap = Bitmaps.loadForEdit(context, file.absolutePath, 2500)
                    ?: throw IllegalStateException("Could not load ${file.name}")
                try {
                    val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, index + 1).create()
                    val page = doc.startPage(pageInfo)
                    val canvas = page.canvas
                    canvas.drawColor(Color.WHITE)
                    val m = options.marginPt.coerceIn(0, 144).toFloat()
                    val contentW = pageW - 2 * m
                    val contentH = pageH - 2 * m
                    val scale = minOf(contentW / bitmap.width, contentH / bitmap.height)
                    val dw = bitmap.width * scale
                    val dh = bitmap.height * scale
                    val left = m + (contentW - dw) / 2f
                    val top = m + (contentH - dh) / 2f
                    canvas.drawBitmap(bitmap, null, android.graphics.RectF(left, top, left + dw, top + dh), null)
                    options.watermark?.takeIf { it.isNotBlank() }?.let { text ->
                        drawWatermarkOnCanvas(
                            canvas, pageW.toFloat(), pageH.toFloat(), text, watermarkTypeface,
                        )
                    }
                    doc.finishPage(page)
                } finally {
                    bitmap.recycle()
                }
            }
            FileOutputStream(outFile).use { out -> doc.writeTo(out) }
        } finally {
            doc.close()
        }
        options.password?.takeIf { it.isNotBlank() }?.let { password ->
            protectPdfInPlace(context, outFile, password)
        }
    }

    /** Diagonal semi-transparent watermark text on an Android canvas. */
    private fun drawWatermarkOnCanvas(
        canvas: Canvas, pageW: Float, pageH: Float, text: String, typeface: Typeface? = null,
    ) {
        val paint = Paint().apply {
            color = Color.GRAY
            alpha = 70
            isAntiAlias = true
            this.typeface = typeface
                ?: Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        // Shrink the font until the text fits the page diagonal — never draw
        // text that runs off the page edge.
        val maxWidth = 0.85f * kotlin.math.hypot(pageW, pageH)
        var textSize = minOf(pageW, pageH) * 0.09f
        paint.textSize = textSize
        while (textSize > 10f && paint.measureText(text) > maxWidth) {
            textSize *= 0.9f
            paint.textSize = textSize
        }
        canvas.save()
        canvas.rotate(-30f, pageW / 2f, pageH / 2f)
        canvas.drawText(text, pageW / 2f, pageH / 2f, paint)
        canvas.restore()
    }

    /** Encrypt [file] in place with [password] (user + owner password). */
    fun protectPdfInPlace(context: Context, file: File, password: String) {
        ensurePdfBox(context)
        val tmp = File(file.parentFile, file.name + ".tmp")
        PDDocument.load(file).use { doc ->
            val policy = StandardProtectionPolicy(password, password, AccessPermission())
            policy.encryptionKeyLength = 128
            doc.protect(policy)
            doc.save(tmp)
        }
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    /** Merge [inputs] (PDF files, in order) into [outFile]. */
    fun mergePdfs(context: Context, inputs: List<File>, outFile: File) {
        require(inputs.size >= 2) { "Pick at least two PDFs to merge" }
        ensurePdfBox(context)
        val merger = PDFMergerUtility()
        inputs.forEach { merger.addSource(it) }
        merger.destinationFileName = outFile.absolutePath
        merger.mergeDocuments(MemoryUsageSetting.setupTempFileOnly())
    }

    /**
     * Split [input] into one PDF per page (or one file per [pagesPerFile]
     * pages) inside [outDir]. Returns the created files, in page order.
     */
    fun splitPdf(context: Context, input: File, outDir: File, pagesPerFile: Int = 1): List<File> {
        require(pagesPerFile >= 1) { "Pages per file must be at least 1" }
        ensurePdfBox(context)
        outDir.mkdirs()
        val base = input.nameWithoutExtension
        val created = mutableListOf<File>()
        PDDocument.load(input).use { doc ->
            val total = doc.numberOfPages
            var start = 0
            var part = 1
            while (start < total) {
                val end = minOf(start + pagesPerFile, total)
                PDDocument().use { partDoc ->
                    for (i in start until end) partDoc.importPage(doc.getPage(i))
                    val out = File(outDir, "%s_part%02d.pdf".format(base, part))
                    partDoc.save(out)
                    created.add(out)
                }
                part++
                start = end
            }
        }
        return created
    }

    /**
     * Reorder the pages of [input] into [newOrder] (0-based page indices)
     * and write the result to [outFile].
     */
    fun reorderPdf(context: Context, input: File, newOrder: List<Int>, outFile: File) {
        ensurePdfBox(context)
        PDDocument.load(input).use { src ->
            require(newOrder.size == src.numberOfPages) { "Page order must list every page once" }
            PDDocument().use { dst ->
                newOrder.forEach { index -> dst.importPage(src.getPage(index)) }
                dst.save(outFile)
            }
        }
    }

    /** Rotate pages: [rotations] maps 0-based page index to degrees (90/180/270). */
    fun rotatePdf(context: Context, input: File, rotations: Map<Int, Int>, outFile: File) {
        ensurePdfBox(context)
        PDDocument.load(input).use { doc ->
            rotations.forEach { (index, degrees) ->
                require(degrees % 90 == 0) { "Rotation must be a multiple of 90" }
                val page = doc.getPage(index)
                page.rotation = (page.rotation + degrees) % 360
            }
            doc.save(outFile)
        }
    }

    /**
     * Compress [input] into [outFile]: page images are downscaled to at most
     * [maxImageDim] px and re-encoded as JPEG at [quality], document metadata
     * is cleared. Returns the new file size and how many images were skipped
     * (left untouched because they could not be decoded or re-encoded).
     */
    fun compressPdf(context: Context, input: File, outFile: File, quality: Int = 70, maxImageDim: Int = 1600): PdfCompressResult {
        ensurePdfBox(context)
        var skipped = 0
        PDDocument.load(input).use { doc ->
            doc.documentInformation.title = ""
            doc.documentInformation.author = ""
            doc.documentInformation.creator = ""
            doc.documentInformation.producer = ""
            for (page in doc.pages) {
                val resources = page.resources ?: continue
                for (name in resources.xObjectNames) {
                    val obj = runCatching { resources.getXObject(name) }.getOrNull() ?: continue
                    if (obj !is PDImageXObject) continue
                    val bitmap: Bitmap? = try {
                        obj.image
                    } catch (e: Exception) {
                        skipped++
                        null
                    }
                    if (bitmap == null) {
                        skipped++
                        continue
                    }
                    try {
                        val longest = maxOf(bitmap.width, bitmap.height)
                        val scaled = if (longest > maxImageDim) {
                            val s = maxImageDim.toFloat() / longest
                            Bitmap.createScaledBitmap(
                                bitmap,
                                (bitmap.width * s).toInt().coerceAtLeast(1),
                                (bitmap.height * s).toInt().coerceAtLeast(1),
                                true,
                            )
                        } else {
                            bitmap
                        }
                        val bytes = ByteArrayOutputStream().also { out ->
                            scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 95), out)
                        }.toByteArray()
                        if (scaled !== bitmap) scaled.recycle()
                        val replacement = PDImageXObject.createFromByteArray(doc, bytes, name.name)
                        resources.put(name, replacement)
                    } catch (e: Exception) {
                        // Leave this image untouched — never fail the whole file for one image.
                        skipped++
                    } finally {
                        // Every decoded page bitmap is recycled on all paths.
                        bitmap.recycle()
                    }
                }
            }
            doc.save(outFile)
        }
        return PdfCompressResult(outFile.length(), skipped)
    }

    /** Number of pages in [file], or -1 if it is not a readable PDF. */
    fun pdfPageCount(context: Context, file: File): Int {
        ensurePdfBox(context)
        return try {
            PDDocument.load(file).use { it.numberOfPages }
        } catch (e: Exception) {
            -1
        }
    }

    /**
     * Render every page of [input] to an image file inside [outDir]
     * (created if needed). [format] is JPEG or PNG; [dpi] is the render
     * resolution (72–300, default 150); [jpegQuality] applies to JPEG
     * only (10–100). Returns the created files in page order, named
     * `<name>_page01.jpg` etc. On any failure the partial files are
     * deleted and the exception is rethrown — callers never see a
     * half-converted folder. Pages render one at a time and every
     * rendered bitmap is recycled on all paths, so peak memory is one
     * page. The 2-argument renderImageWithDPI renders RGB onto a white
     * background (never ARGB), so JPEGs never go black.
     */
    fun pdfToImages(
        context: Context,
        input: File,
        outDir: File,
        format: Bitmap.CompressFormat,
        dpi: Float = 150f,
        jpegQuality: Int = 90,
    ): List<File> {
        require(format == Bitmap.CompressFormat.JPEG || format == Bitmap.CompressFormat.PNG) {
            "Format must be JPEG or PNG"
        }
        require(dpi in 72f..300f) { "DPI must be 72–300" }
        ensurePdfBox(context)
        outDir.mkdirs()
        val base = input.nameWithoutExtension
        val ext = if (format == Bitmap.CompressFormat.PNG) "png" else "jpg"
        val created = mutableListOf<File>()
        try {
            PDDocument.load(input).use { doc ->
                val renderer = PDFRenderer(doc)
                for (i in 0 until doc.numberOfPages) {
                    val bitmap = renderer.renderImageWithDPI(i, dpi)
                    try {
                        val out = File(outDir, "%s_page%02d.%s".format(base, i + 1, ext))
                        FileOutputStream(out).use { fos ->
                            bitmap.compress(
                                format,
                                if (format == Bitmap.CompressFormat.PNG) 100
                                else jpegQuality.coerceIn(10, 100),
                                fos,
                            )
                        }
                        created.add(out)
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        } catch (e: Exception) {
            created.forEach { it.delete() }
            throw e
        }
        return created
    }

    /**
     * True when every character of [text] can be drawn with the built-in
     * Helvetica font (WinAnsi). Anything else (e.g. Devanagari) would throw
     * inside pdfbox — callers must reject it with a clear message first.
     */
    fun isWinAnsiText(text: String): Boolean = text.all { ch ->
        val code = ch.code
        (code in 0x20..0x7E) || (code in 0xA1..0xFF && code != 0xAD)
    }

    /**
     * Draw a diagonal watermark on every page of [input] and write the
     * result to [outFile]. Leaves the input untouched. The font shrinks
     * until the text fits the page — long text is never clipped. Throws
     * [IllegalArgumentException] for text the PDF font cannot draw.
     */
    fun watermarkPdf(context: Context, input: File, outFile: File, text: String) {
        require(text.isNotBlank()) { "Watermark text is empty" }
        require(isWinAnsiText(text)) {
            context.getString(R.string.error_watermark_language)
        }
        ensurePdfBox(context)
        PDDocument.load(input).use { doc ->
            for (page in doc.pages) {
                val box: PDRectangle = page.mediaBox
                val cx = box.width / 2f
                val cy = box.height / 2f
                val gs = PDExtendedGraphicsState().apply { nonStrokingAlphaConstant = 0.25f }
                // Shrink-to-fit: measure the text and lower the font size
                // until it fits 85% of the page diagonal, then truncate with
                // an ellipsis if even the smallest readable size is too wide.
                var fontSize = 56f
                var shown = text
                val maxWidth = 0.85f * kotlin.math.hypot(box.width, box.height)
                fun textWidth(t: String, size: Float): Float =
                    PDType1Font.HELVETICA_BOLD.getStringWidth(t) / 1000f * size
                while (fontSize > 10f && textWidth(shown, fontSize) > maxWidth) {
                    fontSize *= 0.9f
                }
                while (shown.length > 1 && textWidth(shown, fontSize) > maxWidth) {
                    shown = shown.dropLast(1)
                }
                if (shown != text && shown.length > 1) shown = shown.dropLast(1) + "…"
                PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                    cs.setGraphicsStateParameters(gs)
                    cs.setNonStrokingColor(120, 120, 120)
                    cs.setFont(PDType1Font.HELVETICA_BOLD, fontSize)
                    cs.beginText()
                    cs.setTextMatrix(Matrix.getRotateInstance(Math.toRadians(-35.0), cx, cy))
                    cs.showText(shown)
                    cs.endText()
                }
            }
            doc.save(outFile)
        }
    }
}
