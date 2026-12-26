package com.edzone.docusnap.export

import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import com.edzone.docusnap.data.AppSettings
import com.edzone.docusnap.data.BlockKind
import com.edzone.docusnap.data.ScanDocument
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Native Android PdfDocument exporter mirroring letterhead, logos, headings, bullets,
 * tables, ink signatures, multi-page breaks, and diagonal "edzone" watermark.
 */
object PdfExporter {

    private const val PAGE_W = 595 // A4 pt
    private const val PAGE_H = 842
    private const val MARGIN = 44f

    fun export(doc: ScanDocument, settings: AppSettings): ByteArray {
        val pdf = PdfDocument()
        val wm = if (settings.showWatermark) settings.watermarkText.ifBlank { "edzone" } else ""
        val contentW = PAGE_W - MARGIN * 2

        doc.pages.forEachIndexed { pageIdx, scannedPage ->
            val pageInfo = PdfDocument.PageInfo.Builder(PAGE_W, PAGE_H, pageIdx + 1).create()
            val page = pdf.startPage(pageInfo)
            val canvas = page.canvas
            canvas.drawColor(Color.WHITE)

            // Diagonal subtle watermark behind content
            if (wm.isNotBlank()) {
                val wmPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.argb(30, 100, 116, 139)
                    textSize = 58f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    textAlign = Paint.Align.CENTER
                }
                canvas.save()
                canvas.rotate(-34f, PAGE_W / 2f, PAGE_H / 2f)
                canvas.drawText(wm, PAGE_W / 2f, PAGE_H / 2f, wmPaint)
                canvas.restore()
            }

            var y = MARGIN

            val useSaved = settings.useSavedLetterhead && settings.savedLetterheadLines.isNotEmpty()
            val leftPath = if (!scannedPage.useLogos) null else if (useSaved) settings.savedLeftLogoPath else scannedPage.leftLogoPath
            val rightPath = if (!scannedPage.useLogos) null else if (useSaved) settings.savedRightLogoPath else scannedPage.rightLogoPath
            val lhLines = if (useSaved) settings.savedLetterheadLines
            else scannedPage.blocks.filter { it.kind == BlockKind.LETTERHEAD }.map { it.text }

            // Draw letterhead with optional left/right seals
            if (lhLines.isNotEmpty() || leftPath != null || rightPath != null) {
                val logoSize = 54f
                drawLogo(canvas, leftPath, MARGIN, y, logoSize)
                drawLogo(canvas, rightPath, PAGE_W - MARGIN - logoSize, y, logoSize)
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(15, 23, 42)
                    textSize = 10.5f
                    textAlign = Paint.Align.CENTER
                }
                var ly = y + 12f
                for (ln in lhLines) {
                    p.typeface = Typeface.create(Typeface.SERIF, if (ln.any { it.isUpperCase() }) Typeface.BOLD else Typeface.NORMAL)
                    canvas.drawText(ln, PAGE_W / 2f, ly, p)
                    ly += 14f
                }
                y = maxOf(y + logoSize + 10f, ly + 10f)
            }

            val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(15, 23, 42)
                textSize = 10.5f
                typeface = Typeface.SERIF
            }

            if (scannedPage.forceTable && scannedPage.tableRows.isNotEmpty()) {
                y = drawTable(canvas, scannedPage.tableRows, MARGIN, y, contentW)
            } else {
                for (block in scannedPage.blocks) {
                    if (block.kind == BlockKind.LETTERHEAD) continue
                    when (block.kind) {
                        BlockKind.HEADING -> {
                            y += 8f
                            val hp = Paint(bodyPaint).apply {
                                textSize = 11.5f
                                typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
                                textAlign = if (block.centered) Paint.Align.CENTER else Paint.Align.LEFT
                            }
                            val x = if (block.centered) PAGE_W / 2f else MARGIN
                            wrapLines(block.text, hp, contentW).forEach { ln ->
                                canvas.drawText(ln, x, y, hp)
                                y += 16f
                            }
                            y += 8f
                        }
                        BlockKind.PARAGRAPH -> {
                            wrapLines(block.text, bodyPaint, contentW).forEach { ln ->
                                canvas.drawText(ln, MARGIN, y, bodyPaint)
                                y += 15f
                            }
                            y += 6f
                        }
                        BlockKind.BULLET_LIST -> {
                            val dotP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(15, 23, 42) }
                            block.items.forEach { item ->
                                val lines = wrapLines(item, bodyPaint, contentW - 22f)
                                lines.forEachIndexed { i, ln ->
                                    if (i == 0) canvas.drawCircle(MARGIN + 9f, y - 3.5f, 2.3f, dotP)
                                    canvas.drawText(ln, MARGIN + 20f, y, bodyPaint)
                                    y += 15f
                                }
                                y += 7f
                            }
                        }
                        BlockKind.NUMBERED_LIST -> {
                            block.items.forEachIndexed { idx, item ->
                                val lines = wrapLines(item, bodyPaint, contentW - 24f)
                                lines.forEachIndexed { i, ln ->
                                    if (i == 0) canvas.drawText("${idx + 1}.", MARGIN + 2f, y, bodyPaint)
                                    canvas.drawText(ln, MARGIN + 22f, y, bodyPaint)
                                    y += 15f
                                }
                                y += 7f
                            }
                        }
                        BlockKind.TABLE -> {
                            if (block.rows.isNotEmpty()) y = drawTable(canvas, block.rows, MARGIN, y, contentW)
                        }
                        BlockKind.SIGNATURES -> {
                            y = maxOf(y + 30f, PAGE_H - 138f)
                            val count = block.signatures.size.coerceAtLeast(1)
                            val colW = contentW / count
                            val lineP = Paint().apply { color = Color.rgb(15, 23, 42); strokeWidth = 1f }
                            val sigP = Paint(bodyPaint).apply { textAlign = Paint.Align.CENTER; textSize = 10f }
                            block.signatures.forEachIndexed { idx, sig ->
                                val cx = MARGIN + colW * idx + colW / 2f
                                if (scannedPage.useSignatures && !sig.imagePath.isNullOrBlank()) {
                                    drawLogo(canvas, sig.imagePath, cx - 50f, y - 42f, 100f, maxH = 42f)
                                }
                                if (sig.name.isNotBlank()) {
                                    sigP.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
                                    canvas.drawText(sig.name, cx, y - 4f, sigP)
                                }
                                canvas.drawLine(cx - colW * 0.36f, y + 2f, cx + colW * 0.36f, y + 2f, lineP)
                                sigP.typeface = Typeface.SERIF
                                canvas.drawText(sig.role, cx, y + 16f, sigP)
                            }
                        }
                        else -> Unit
                    }
                    if (y > PAGE_H - 64f) break
                }
            }

            // Footer
            val footerP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(100, 116, 139)
                textSize = 8f
            }
            if (wm.isNotBlank()) canvas.drawText("$wm · DocuSnap", MARGIN, PAGE_H - 22f, footerP)
            footerP.textAlign = Paint.Align.RIGHT
            canvas.drawText("Page ${pageIdx + 1} of ${doc.pages.size}", PAGE_W - MARGIN, PAGE_H - 22f, footerP)

            pdf.finishPage(page)
        }

        val baos = ByteArrayOutputStream()
        pdf.writeTo(baos)
        pdf.close()
        return baos.toByteArray()
    }

    private fun drawLogo(canvas: Canvas, path: String?, x: Float, y: Float, maxW: Float, maxH: Float = maxW) {
        if (path.isNullOrBlank()) return
        val f = File(path)
        if (!f.exists()) return
        val bmp = BitmapFactory.decodeFile(f.absolutePath) ?: return
        val scale = minOf(maxW / bmp.width, maxH / bmp.height)
        val dw = bmp.width * scale
        val dh = bmp.height * scale
        val dst = RectF(x + (maxW - dw) / 2f, y + (maxH - dh) / 2f, x + (maxW + dw) / 2f, y + (maxH + dh) / 2f)
        canvas.drawBitmap(bmp, null, dst, null)
        bmp.recycle()
    }

    private fun drawTable(canvas: Canvas, rows: List<List<String>>, startX: Float, startY: Float, width: Float): Float {
        val cols = (rows.maxOfOrNull { it.size } ?: 1).coerceAtLeast(1)
        val colW = width / cols
        val bgP = Paint()
        val borderP = Paint().apply { style = Paint.Style.STROKE; color = Color.rgb(203, 213, 225); strokeWidth = 0.7f }
        val textP = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9f; typeface = Typeface.SANS_SERIF }
        var y = startY
        rows.forEachIndexed { ri, row ->
            val h = 22f
            bgP.color = if (ri == 0) Color.rgb(37, 99, 235) else if (ri % 2 == 0) Color.rgb(248, 250, 252) else Color.WHITE
            textP.color = if (ri == 0) Color.WHITE else Color.rgb(15, 23, 42)
            textP.typeface = Typeface.create(Typeface.SANS_SERIF, if (ri == 0) Typeface.BOLD else Typeface.NORMAL)
            for (c in 0 until cols) {
                val rect = RectF(startX + c * colW, y, startX + (c + 1) * colW, y + h)
                canvas.drawRect(rect, bgP)
                canvas.drawRect(rect, borderP)
                val txt = row.getOrNull(c) ?: ""
                val clipped = wrapLines(txt, textP, colW - 8f).firstOrNull() ?: ""
                canvas.drawText(clipped, rect.left + 4f, rect.top + 14.5f, textP)
            }
            y += h
        }
        return y + 12f
    }

    private fun wrapLines(text: String, paint: Paint, maxWidth: Float): List<String> {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        val lines = mutableListOf<String>()
        var cur = ""
        for (w in words) {
            val cand = if (cur.isEmpty()) w else "$cur $w"
            if (paint.measureText(cand) <= maxWidth) cur = cand
            else {
                if (cur.isNotEmpty()) lines.add(cur)
                cur = w
            }
        }
        if (cur.isNotEmpty()) lines.add(cur)
        return lines
    }
}
