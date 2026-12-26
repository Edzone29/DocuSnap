package com.edzone.docusnap.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.edzone.docusnap.data.BlockKind
import com.edzone.docusnap.data.DocBlock
import com.edzone.docusnap.data.DocFormat
import com.edzone.docusnap.data.ScannedPage
import com.edzone.docusnap.data.SignatureItem
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

object OcrProcessor {

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    fun decodeBitmap(context: Context, uri: Uri, maxDim: Int = 2200): Bitmap? {
        return context.contentResolver.openInputStream(uri)?.use { stream ->
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(stream, null, bounds)
            val sample = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
            context.contentResolver.openInputStream(uri)?.use { stream2 ->
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeStream(stream2, null, opts)
            }
        }?.let { bmp ->
            val w = bmp.width
            val h = bmp.height
            if (max(w, h) > maxDim) {
                val scale = maxDim.toFloat() / max(w, h).toFloat()
                Bitmap.createScaledBitmap(bmp, (w * scale).toInt(), (h * scale).toInt(), true)
            } else bmp
        }
    }

    /** Render all pages (up to 10) of an imported PDF file into Bitmaps for conversion/OCR. */
    fun renderPdfPages(context: Context, uri: Uri, maxPages: Int = 10): List<Bitmap> {
        val result = mutableListOf<Bitmap>()
        val tempFile = File(context.cacheDir, "import_${System.currentTimeMillis()}.pdf")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output -> input.copyTo(output) }
            } ?: return emptyList()
            val pfd = ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY)
            val renderer = PdfRenderer(pfd)
            val count = min(renderer.pageCount, maxPages)
            for (i in 0 until count) {
                val page = renderer.openPage(i)
                val targetW = min(2000, max(1200, page.width * 2))
                val targetH = (page.height.toFloat() * targetW / page.width.toFloat()).toInt()
                val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                Canvas(bmp).drawColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                page.close()
                result.add(bmp)
            }
            renderer.close()
            pfd.close()
        } catch (_: Exception) {
        } finally {
            tempFile.delete()
        }
        return result
    }

    private fun computeInSampleSize(w: Int, h: Int, req: Int): Int {
        var sample = 1
        while (w / sample > req * 1.6 || h / sample > req * 1.6) {
            sample *= 2
        }
        return sample
    }

    fun saveBitmap(dir: File, prefix: String, bmp: Bitmap, asPng: Boolean = false): String {
        dir.mkdirs()
        val ext = if (asPng) "png" else "jpg"
        val file = File(dir, "${prefix}_${UUID.randomUUID().toString().take(8)}.$ext")
        FileOutputStream(file).use { out ->
            if (asPng) bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            else bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
        return file.absolutePath
    }

    /** Gently whiten paper shadows & boost text contrast for sharper ML Kit accuracy. */
    private fun enhanceForOcr(src: Bitmap): Bitmap {
        return try {
            val w = src.width
            val h = src.height
            val pixels = IntArray(w * h)
            src.getPixels(pixels, 0, w, 0, 0, w, h)

            val hist = IntArray(256)
            for (p in pixels) {
                val lum = (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
                hist[lum]++
            }
            val total = w * h
            var acc = 0
            var whitePt = 228
            for (v in 255 downTo 0) {
                acc += hist[v]
                if (acc >= total * 0.16) {
                    whitePt = v.coerceAtLeast(155)
                    break
                }
            }
            val blackPt = (whitePt - 120).coerceIn(0, 95)
            val span = (whitePt - blackPt).coerceAtLeast(40).toFloat()

            for (i in pixels.indices) {
                val p = pixels[i]
                val lum = (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100f
                val norm = ((lum - blackPt) / span).coerceIn(0f, 1f)
                val curved = when {
                    norm > 0.80f -> 1f
                    norm < 0.28f -> 0f
                    else -> (norm - 0.28f) / 0.52f
                }
                val g = (curved * 255f).toInt().coerceIn(0, 255)
                pixels[i] = Color.rgb(g, g, g)
            }
            Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        } catch (_: Exception) {
            src
        }
    }

    /** Process a single page Bitmap with bundled offline ML Kit OCR + region extraction. */
    suspend fun processBitmap(bmp: Bitmap, scansDir: File): ScannedPage {
        val pageImagePath = saveBitmap(scansDir, "page", bmp, asPng = false)
        val enhanced = enhanceForOcr(bmp)
        val input = InputImage.fromBitmap(enhanced, 0)
        val visionText: Text = try {
            recognizer.process(input).await()
        } finally {
            if (enhanced !== bmp) enhanced.recycle()
        }

        val allLines = visionText.textBlocks
            .flatMap { it.lines }
            .filter { it.boundingBox != null && it.text.isNotBlank() }
            .sortedWith(compareBy({ it.boundingBox!!.centerY() }, { it.boundingBox!!.left }))

        val visualRows = groupVisualRows(allLines)
        val rawText = cleanText(visualRows.joinToString("\n") { row ->
            row.sortedBy { it.boundingBox!!.left }.joinToString("  ") { it.text.trim() }
        })

        // Extract left/right letterhead logos from top band of original color photo
        val (leftLogoPath, rightLogoPath) = extractLetterheadLogos(bmp, visualRows, scansDir)

        // Extract cleaned ink signature crops above signature labels
        val sigLabels = findSignatureLabels(visualRows, bmp.height)
        val sigPaths = extractSignatureCrops(bmp, sigLabels, scansDir)

        // Build real table grid from element horizontal coordinates
        val tableRows = buildTableRows(visualRows, bmp.width)
        val docType = detectDocType(rawText)
        val (format, reason) = detectFormat(rawText, tableRows)
        val blocks = buildBlocks(visualRows, bmp.width, bmp.height, sigLabels, sigPaths)

        return ScannedPage(
            imagePath = pageImagePath,
            leftLogoPath = leftLogoPath,
            rightLogoPath = rightLogoPath,
            signaturePaths = sigPaths,
            rawText = rawText,
            blocks = blocks,
            tableRows = tableRows,
            detectedFormat = format,
            detectedDocType = docType,
            reason = reason,
            width = bmp.width,
            height = bmp.height
        )
    }

    fun suggestFilename(docType: String, rawText: String): String {
        val lines = rawText.lines().map { it.trim() }.filter { it.isNotBlank() }
        val heading = lines.firstOrNull { line ->
            val letters = line.filter { it.isLetter() }
            letters.length in 6..58 && letters.all { it.isUpperCase() }
        }
        val dateStamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val base = when {
            heading != null -> heading.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                .split('_')
                .take(5)
                .joinToString("_") { it.replaceFirstChar { c -> c.uppercaseChar() } }
            docType.isNotBlank() && docType != "Document" -> "${docType.replace(" ", "_")}_$dateStamp"
            else -> "DocuSnap_$dateStamp"
        }
        return base.ifEmpty { "DocuSnap_$dateStamp" }
    }

    private fun groupVisualRows(lines: List<Text.Line>): List<List<Text.Line>> {
        if (lines.isEmpty()) return emptyList()
        val heights = lines.map { it.boundingBox!!.height() }.sorted()
        val medH = heights[heights.size / 2].coerceAtLeast(12)
        val tol = max(10, (medH * 0.62f).toInt())

        val rows = mutableListOf<MutableList<Text.Line>>()
        val centers = mutableListOf<Float>()
        for (line in lines) {
            val cy = line.boundingBox!!.exactCenterY()
            val matchIdx = centers.indexOfFirst { abs(it - cy) <= tol }
            if (matchIdx >= 0) {
                rows[matchIdx].add(line)
                centers[matchIdx] = rows[matchIdx].map { it.boundingBox!!.exactCenterY() }.average().toFloat()
            } else {
                rows.add(mutableListOf(line))
                centers.add(cy)
            }
        }
        return rows.map { it.sortedBy { ln -> ln.boundingBox!!.left } }
            .sortedBy { it.first().boundingBox!!.exactCenterY() }
    }

    private fun cleanText(raw: String): String {
        return raw.replace("\r\n", "\n")
            .lines()
            .map { line ->
                var s = line.trim()
                s = s.replace(Regex("^(?:e@|@|©|®|●|▪|◦|■|►|\\*|·)\\s*"), "• ")
                s = s.replace(Regex("\\bproved\\s+By\\b", RegexOption.IGNORE_CASE), "Approved By")
                s
            }
            .joinToString("\n")
            .trim()
    }

    private fun detectDocType(text: String): String {
        val low = text.lowercase(Locale.US)
        return when {
            Regex("\\bpurchase\\s+order\\b|\\bp\\.o\\.").containsMatchIn(low) -> "PO"
            Regex("\\bpurchase\\s+request\\b|\\bp\\.r\\.").containsMatchIn(low) -> "PR"
            Regex("\\baccomplishment\\s+report\\b|\\bactivity\\s+report\\b|\\backnowledg(?:e)?ment\\s+receipt\\b").containsMatchIn(low) -> "AR"
            Regex("\\bofficial\\s+receipt\\b|\\binvoice\\b|\\bsubtotal\\b|\\btotal\\s+due\\b").containsMatchIn(low) -> "Receipt"
            Regex("\\bmemorandum\\b|\\bsubject\\s*:").containsMatchIn(low) -> "Memo"
            Regex("\\bprogress\\s+report\\b|\\binspection\\s+report\\b").containsMatchIn(low) -> "Report"
            else -> "Document"
        }
    }

    private fun isBulletOnly(s: String): Boolean =
        Regex("^(?:•|●|▪|◦|■|►|@|e@|©|®|-|\\*|·|\\d+[.)])$").matches(s.trim())

    private fun buildTableRows(rows: List<List<Text.Line>>, pageW: Int): List<List<String>> {
        if (rows.isEmpty()) return emptyList()
        val cellRows = rows.map { row ->
            row.map { it.boundingBox!!.left to it.text.trim() }
                .filter { it.second.isNotBlank() && !isBulletOnly(it.second) }
        }.filter { it.isNotEmpty() }

        val multiRows = cellRows.filter { it.size >= 2 }
        if (multiRows.isEmpty()) return cellRows.map { listOf(it.joinToString(" ") { c -> c.second }) }

        // Cluster X-left anchors into columns
        val lefts = multiRows.flatMap { r -> r.map { it.first } }.sorted()
        val colTol = max(36, (pageW * 0.055f).toInt())
        val anchors = mutableListOf<MutableList<Int>>()
        for (lx in lefts) {
            val last = anchors.lastOrNull()
            if (last == null || abs(lx - last.average()) > colTol) {
                anchors.add(mutableListOf(lx))
            } else {
                last.add(lx)
            }
        }
        val colMeans = anchors.map { it.average().toFloat() }.take(12)
        if (colMeans.isEmpty()) return emptyList()

        return cellRows.map { row ->
            val out = MutableList(colMeans.size) { "" }
            for ((x, txt) in row) {
                val best = colMeans.indices.minByOrNull { abs(x - colMeans[it]) } ?: 0
                out[best] = if (out[best].isEmpty()) txt else "${out[best]} $txt"
            }
            out
        }
    }

    private fun detectFormat(text: String, tableRows: List<List<String>>): Pair<DocFormat, String> {
        if (text.isBlank()) return DocFormat.PDF to "No clear text found; saved as PDF image layout."
        val bulletLines = Regex("^\\s*•\\s+", RegexOption.MULTILINE).findAll(text).count()
        val currencyHits = Regex("(?:₱|PHP|USD|\\$|\\d{1,3}(?:,\\d{3})+\\.\\d{2}|\\d+\\.\\d{2})", RegexOption.IGNORE_CASE).findAll(text).count()
        val multiRows = tableRows.count { row -> row.count { it.isNotBlank() } >= 2 }
        val cols = tableRows.maxOfOrNull { it.size } ?: 1

        if (bulletLines >= 2 && currencyHits < 2) {
            return DocFormat.DOCX to "Bulleted report detected ($bulletLines items) — best as Word (.docx) or PDF."
        }
        if ((multiRows >= 3 && cols >= 2 && bulletLines == 0) || (currencyHits >= 3 && multiRows >= 2)) {
            return DocFormat.XLSX to "Table detected ($multiRows rows × $cols cols) — best as Excel (.xlsx) or CSV."
        }
        return DocFormat.DOCX to "Text document detected — best as editable Word (.docx) or PDF."
    }

    private data class SigLabel(val role: String, val name: String, val rect: Rect)

    private fun findSignatureLabels(rows: List<List<Text.Line>>, pageH: Int): List<SigLabel> {
        val roleRegex = Regex("(Employee|Approved\\s+By|Prepared\\s+By|Reviewed\\s+By|Noted\\s+By|Checked\\s+By|Received\\s+By|Certified\\s+By)", RegexOption.IGNORE_CASE)
        val out = mutableListOf<SigLabel>()
        for (row in rows) {
            for (line in row) {
                val box = line.boundingBox ?: continue
                if (box.top < pageH * 0.62) continue
                val m = roleRegex.find(line.text) ?: continue
                out.add(SigLabel(role = m.value.trim(), name = "", rect = box))
            }
        }
        // Attach nearby uppercase printed/handwritten name directly above each role line
        return out.map { sig ->
            val candidate = rows.flatten().firstOrNull { ln ->
                val b = ln.boundingBox ?: return@firstOrNull false
                b.bottom <= sig.rect.top + 12 &&
                    sig.rect.top - b.bottom < 140 &&
                    abs(b.centerX() - sig.rect.centerX()) < 260 &&
                    !roleRegex.containsMatchIn(ln.text) &&
                    ln.text.length in 3..42
            }
            sig.copy(name = candidate?.text?.trim() ?: "")
        }
    }

    private fun buildBlocks(
        rows: List<List<Text.Line>>,
        pageW: Int,
        pageH: Int,
        sigLabels: List<SigLabel>,
        sigPaths: List<String>
    ): List<DocBlock> {
        val blocks = mutableListOf<DocBlock>()
        val bulletBuf = mutableListOf<String>()
        val numBuf = mutableListOf<String>()
        val paraBuf = mutableListOf<String>()
        val sigTextSet = sigLabels.flatMap { listOf(it.role.lowercase(Locale.US), it.name.lowercase(Locale.US)) }
            .filter { it.isNotBlank() }.toSet()

        fun flush() {
            if (paraBuf.isNotEmpty()) {
                blocks.add(DocBlock(BlockKind.PARAGRAPH, text = paraBuf.joinToString(" ")))
                paraBuf.clear()
            }
            if (bulletBuf.isNotEmpty()) {
                blocks.add(DocBlock(BlockKind.BULLET_LIST, items = bulletBuf.toList()))
                bulletBuf.clear()
            }
            if (numBuf.isNotEmpty()) {
                blocks.add(DocBlock(BlockKind.NUMBERED_LIST, items = numBuf.toList()))
                numBuf.clear()
            }
        }

        val letterheadRe = Regex("^(republic of|province of|city of|municipality of|barangay|brgy\\.?|office of|department of|college|university|bureau of)", RegexOption.IGNORE_CASE)

        for (row in rows) {
            val joined = row.joinToString(" ") { it.text.trim() }.trim()
            if (joined.isBlank()) {
                flush()
                continue
            }
            val topY = row.minOf { it.boundingBox!!.top }
            val leftX = row.minOf { it.boundingBox!!.left }
            val rightX = row.maxOf { it.boundingBox!!.right }
            val isCentered = abs(((leftX + rightX) / 2f) - (pageW / 2f)) < pageW * 0.14f

            // Skip signature labels/names from body (added cleanly as signature block below)
            if (topY > pageH * 0.62 && sigTextSet.any { joined.lowercase(Locale.US).contains(it) }) {
                continue
            }
            // Skip tiny seal text trapped inside logo margin band
            if (topY < pageH * 0.22 && (rightX < pageW * 0.24 || leftX > pageW * 0.76)) {
                continue
            }

            if (topY < pageH * 0.24 && (letterheadRe.containsMatchIn(joined) || isCentered && row.size == 1 && joined.length <= 64)) {
                flush()
                blocks.add(DocBlock(BlockKind.LETTERHEAD, text = joined, centered = true, bold = joined.all { !it.isLetter() || it.isUpperCase() } || joined.contains("Brgy")))
                continue
            }

            val bMatch = Regex("^(?:[•●▪◦■►]|e@|@|©|®|\\*|-)\\s+(.+)$").find(joined)
            if (bMatch != null) {
                if (paraBuf.isNotEmpty() || numBuf.isNotEmpty()) flush()
                bulletBuf.add(bMatch.groupValues[1].trim())
                continue
            }
            val nMatch = Regex("^\\d{1,2}[.)]\\s+(.+)$").find(joined)
            if (nMatch != null) {
                if (paraBuf.isNotEmpty() || bulletBuf.isNotEmpty()) flush()
                numBuf.add(nMatch.groupValues[1].trim())
                continue
            }

            val letters = joined.filter { it.isLetter() }
            val isHeading = letters.length >= 5 && letters.all { it.isUpperCase() } && joined.length <= 92
            if (isHeading) {
                flush()
                blocks.add(DocBlock(BlockKind.HEADING, text = joined, centered = isCentered, bold = true))
                continue
            }

            if (bulletBuf.isNotEmpty() || numBuf.isNotEmpty()) flush()
            paraBuf.add(joined)
        }
        flush()

        if (sigLabels.isNotEmpty()) {
            val sigItems = sigLabels.mapIndexed { idx, s ->
                SignatureItem(name = s.name, role = s.role, imagePath = sigPaths.getOrNull(idx))
            }
            blocks.add(DocBlock(BlockKind.SIGNATURES, signatures = sigItems))
        }
        return blocks
    }

    private fun extractLetterheadLogos(
        bmp: Bitmap,
        rows: List<List<Text.Line>>,
        scansDir: File
    ): Pair<String?, String?> {
        val fw = bmp.width
        val fh = bmp.height
        val bandBottom = (fh * 0.24f).toInt().coerceAtLeast(100)
        val topCenterWords = rows.flatten().filter { ln ->
            val b = ln.boundingBox ?: return@filter false
            b.top < bandBottom && b.left > fw * 0.20 && b.right < fw * 0.80
        }
        val minTextX = topCenterWords.minOfOrNull { it.boundingBox!!.left } ?: (fw * 0.27f).toInt()
        val maxTextX = topCenterWords.maxOfOrNull { it.boundingBox!!.right } ?: (fw * 0.73f).toInt()

        val leftCrop = cropInkRegion(bmp, Rect((fw * 0.02f).toInt(), (fh * 0.01f).toInt(), max(40, minTextX - 12), bandBottom), removeBg = true)
        val rightCrop = cropInkRegion(bmp, Rect(min(fw - 40, maxTextX + 12), (fh * 0.01f).toInt(), (fw * 0.98f).toInt(), bandBottom), removeBg = true)

        val leftPath = leftCrop?.let { saveBitmap(scansDir, "logo_l", it, asPng = true) }
        val rightPath = rightCrop?.let { saveBitmap(scansDir, "logo_r", it, asPng = true) }
        return leftPath to rightPath
    }

    private fun extractSignatureCrops(
        bmp: Bitmap,
        sigLabels: List<SigLabel>,
        scansDir: File
    ): List<String> {
        val out = mutableListOf<String>()
        for (sig in sigLabels) {
            val top = max(0, sig.rect.top - 150)
            val bottom = min(bmp.height, sig.rect.top + 8)
            val left = max(0, sig.rect.centerX() - 180)
            val right = min(bmp.width, sig.rect.centerX() + 180)
            val crop = cropInkRegion(bmp, Rect(left, top, right, bottom), removeBg = true, minInkRatio = 0.008f)
            if (crop != null) {
                out.add(saveBitmap(scansDir, "sig", crop, asPng = true))
            } else {
                out.add("")
            }
        }
        return out
    }

    /** Tightly crops non-paper ink/color pixels inside a region and optionally makes paper transparent. */
    private fun cropInkRegion(
        src: Bitmap,
        region: Rect,
        removeBg: Boolean,
        minInkRatio: Float = 0.02f
    ): Bitmap? {
        val rx = region.left.coerceIn(0, src.width - 1)
        val ry = region.top.coerceIn(0, src.height - 1)
        val rw = (region.right - rx).coerceAtLeast(1).coerceAtMost(src.width - rx)
        val rh = (region.bottom - ry).coerceAtLeast(1).coerceAtMost(src.height - ry)
        if (rw < 32 || rh < 28) return null

        val pixels = IntArray(rw * rh)
        src.getPixels(pixels, 0, rw, rx, ry, rw, rh)

        // Sample average corner paper color
        var bgR = 0L; var bgG = 0L; var bgB = 0L; var cnt = 0L
        val sample = min(6, min(rw, rh) / 4)
        for (dy in 0 until sample) for (dx in 0 until sample) {
            for (p in intArrayOf(
                pixels[dy * rw + dx],
                pixels[dy * rw + (rw - 1 - dx)],
                pixels[(rh - 1 - dy) * rw + dx],
                pixels[(rh - 1 - dy) * rw + (rw - 1 - dx)]
            )) {
                bgR += Color.red(p); bgG += Color.green(p); bgB += Color.blue(p); cnt++
            }
        }
        if (cnt > 0) { bgR /= cnt; bgG /= cnt; bgB /= cnt }

        var minX = rw; var minY = rh; var maxX = 0; var maxY = 0; var ink = 0
        for (y in 0 until rh) for (x in 0 until rw) {
            val p = pixels[y * rw + x]
            val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
            val dist = abs(r - bgR) + abs(g - bgG) + abs(b - bgB)
            val sat = max(r, max(g, b)) - min(r, min(g, b))
            if (dist > 64 || sat > 36) {
                ink++
                if (x < minX) minX = x
                if (y < minY) minY = y
                if (x > maxX) maxX = x
                if (y > maxY) maxY = y
            } else if (removeBg) {
                pixels[y * rw + x] = Color.TRANSPARENT
            }
        }

        if (ink < max(90, (rw * rh * minInkRatio).toInt())) return null
        val bw = maxX - minX + 1
        val bh = maxY - minY + 1
        if (bw < 24 || bh < 18) return null

        val cleaned = Bitmap.createBitmap(pixels, rw, rh, Bitmap.Config.ARGB_8888)
        val pad = 4
        val cx = max(0, minX - pad)
        val cy = max(0, minY - pad)
        val cw = min(rw - cx, bw + pad * 2)
        val ch = min(rh - cy, bh + pad * 2)
        return Bitmap.createBitmap(cleaned, cx, cy, cw, ch)
    }
}
