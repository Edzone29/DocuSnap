package com.edzone.docusnap.export

import android.graphics.BitmapFactory
import com.edzone.docusnap.data.AppSettings
import com.edzone.docusnap.data.BlockKind
import com.edzone.docusnap.data.DocFormat
import com.edzone.docusnap.data.ScanDocument
import com.edzone.docusnap.data.ScannedPage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure-Kotlin OOXML (.docx) generator — ZERO bloated dependencies.
 * Builds real Word documents with embedded PNG logos/signatures, centered letterhead,
 * headings, bullets, tables, multi-page breaks, and subtle "edzone" footer watermark.
 */
object DocxExporter {

    private fun esc(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun emu(px: Int, targetPt: Float): Long = (targetPt * 12700f).toLong()

    fun export(doc: ScanDocument, settings: AppSettings): ByteArray {
        val baos = ByteArrayOutputStream()
        val media = mutableListOf<Pair<String, ByteArray>>() // name in word/media/, png bytes
        val rels = mutableListOf<Pair<String, String>>() // rId, target
        var nextImgId = 1

        fun embedPng(path: String?): Pair<String, Pair<Int, Int>>? {
            if (path.isNullOrBlank()) return null
            val f = File(path)
            if (!f.exists()) return null
            val bytes = runCatching { f.readBytes() }.getOrNull() ?: return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val rId = "rIdImg$nextImgId"
            val name = "image$nextImgId.png"
            nextImgId++
            media.add(name to bytes)
            rels.add(rId to "media/$name")
            return rId to (bounds.outWidth to bounds.outHeight)
        }

        val wm = if (settings.showWatermark) settings.watermarkText.ifBlank { "edzone" } else ""
        val bodyXml = StringBuilder()

        doc.pages.forEachIndexed { pageIdx, page ->
            if (pageIdx > 0) {
                bodyXml.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
            }
            val useSaved = settings.useSavedLetterhead && settings.savedLetterheadLines.isNotEmpty()
            val leftPath = if (!page.useLogos) null else if (useSaved) settings.savedLeftLogoPath else page.leftLogoPath
            val rightPath = if (!page.useLogos) null else if (useSaved) settings.savedRightLogoPath else page.rightLogoPath
            val leftImg = embedPng(leftPath)
            val rightImg = embedPng(rightPath)

            val fontFamily = if (page.detectedFormat == DocFormat.XLSX || page.forceTable) "Calibri" else "Times New Roman"

            val lhLines = if (useSaved) settings.savedLetterheadLines
            else page.blocks.filter { it.kind == BlockKind.LETTERHEAD }.map { it.text }

            if (lhLines.isNotEmpty() || leftImg != null || rightImg != null) {
                bodyXml.append(buildLetterheadTable(lhLines, leftImg, rightImg, fontFamily))
            }

            if (page.forceTable && page.tableRows.isNotEmpty()) {
                bodyXml.append(buildDataTable(page.tableRows, fontFamily))
            } else {
                for (block in page.blocks) {
                    if (block.kind == BlockKind.LETTERHEAD) continue
                    when (block.kind) {
                        BlockKind.HEADING -> {
                            bodyXml.append(paragraphXml(block.text, fontFamily, sizeHalfPt = 24, bold = true, center = block.centered, spaceBefore = 240, spaceAfter = 180))
                        }
                        BlockKind.PARAGRAPH -> {
                            bodyXml.append(paragraphXml(block.text, fontFamily, sizeHalfPt = 22, bold = block.bold, center = block.centered, spaceAfter = 120))
                        }
                        BlockKind.BULLET_LIST -> {
                            block.items.forEach { item ->
                                bodyXml.append(bulletXml("•  ", item, fontFamily))
                            }
                        }
                        BlockKind.NUMBERED_LIST -> {
                            block.items.forEachIndexed { idx, item ->
                                bodyXml.append(bulletXml("${idx + 1}.  ", item, fontFamily))
                            }
                        }
                        BlockKind.TABLE -> {
                            if (block.rows.isNotEmpty()) bodyXml.append(buildDataTable(block.rows, fontFamily))
                        }
                        BlockKind.SIGNATURES -> {
                            val sigImgs = block.signatures.map { sig ->
                                if (page.useSignatures) embedPng(sig.imagePath) else null
                            }
                            bodyXml.append(buildSignatureTable(block.signatures, sigImgs, fontFamily))
                        }
                        else -> Unit
                    }
                }
            }
        }

        // Subtle watermark footer paragraph
        if (wm.isNotBlank()) {
            bodyXml.append(
                "<w:p><w:pPr><w:spacing w:before=\"360\"/><w:jc w:val=\"right\"/></w:pPr>" +
                    "<w:r><w:rPr><w:color w:val=\"94A3B8\"/><w:sz w:val=\"16\"/></w:rPr>" +
                    "<w:t xml:space=\"preserve\">${esc("$wm · DocuSnap")}</w:t></w:r></w:p>"
            )
        }

        val sectPr = "<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/>" +
            "<w:pgMar w:top=\"1080\" w:right=\"1152\" w:bottom=\"1080\" w:left=\"1152\"/></w:sectPr>"

        val documentXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
            xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
            xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
            xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture">
  <w:body>$bodyXml$sectPr</w:body>
</w:document>"""

        val docRelsXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
            for ((rId, target) in rels) {
                append("""<Relationship Id="$rId" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="$target"/>""")
            }
            append("</Relationships>")
        }

        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Default Extension="png" ContentType="image/png"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>"""

        val rootRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""

        ZipOutputStream(baos).use { zos ->
            fun put(entry: String, data: ByteArray) {
                zos.putNextEntry(ZipEntry(entry))
                zos.write(data)
                zos.closeEntry()
            }
            put("[Content_Types].xml", contentTypes.toByteArray(Charsets.UTF_8))
            put("_rels/.rels", rootRels.toByteArray(Charsets.UTF_8))
            put("word/document.xml", documentXml.toByteArray(Charsets.UTF_8))
            put("word/_rels/document.xml.rels", docRelsXml.toByteArray(Charsets.UTF_8))
            for ((name, bytes) in media) {
                put("word/media/$name", bytes)
            }
        }
        return baos.toByteArray()
    }

    private fun paragraphXml(
        text: String,
        font: String,
        sizeHalfPt: Int = 22,
        bold: Boolean = false,
        center: Boolean = false,
        spaceBefore: Int = 0,
        spaceAfter: Int = 100
    ): String {
        val jc = if (center) "<w:jc w:val=\"center\"/>" else ""
        val b = if (bold) "<w:b/>" else ""
        return "<w:p><w:pPr><w:spacing w:before=\"$spaceBefore\" w:after=\"$spaceAfter\" w:line=\"276\" w:lineRule=\"auto\"/>$jc</w:pPr>" +
            "<w:r><w:rPr><w:rFonts w:ascii=\"$font\" w:hAnsi=\"$font\"/>$b<w:sz w:val=\"$sizeHalfPt\"/></w:rPr>" +
            "<w:t xml:space=\"preserve\">${esc(text)}</w:t></w:r></w:p>"
    }

    private fun bulletXml(prefix: String, text: String, font: String): String {
        return "<w:p><w:pPr><w:ind w:left=\"540\" w:hanging=\"260\"/><w:spacing w:after=\"120\" w:line=\"276\" w:lineRule=\"auto\"/></w:pPr>" +
            "<w:r><w:rPr><w:rFonts w:ascii=\"$font\" w:hAnsi=\"$font\"/><w:b/><w:sz w:val=\"22\"/></w:rPr>" +
            "<w:t xml:space=\"preserve\">${esc(prefix)}</w:t></w:r>" +
            "<w:r><w:rPr><w:rFonts w:ascii=\"$font\" w:hAnsi=\"$font\"/><w:sz w:val=\"22\"/></w:rPr>" +
            "<w:t xml:space=\"preserve\">${esc(text)}</w:t></w:r></w:p>"
    }

    private fun imageRunXml(rId: String, w: Int, h: Int, targetPtW: Float): String {
        val cx = (targetPtW * 12700f).toLong()
        val cy = ((targetPtW * h.toFloat() / w.toFloat()) * 12700f).toLong().coerceAtMost(emu(h, 72f))
        return """<w:r><w:drawing><wp:inline distT="0" distB="0" distL="0" distR="0">
<wp:extent cx="$cx" cy="$cy"/><wp:docPr id="${rId.hashCode().and(0x7FFF)}" name="$rId"/>
<a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture">
<pic:pic><pic:nvPicPr><pic:cNvPr id="0" name="$rId"/><pic:cNvPicPr/></pic:nvPicPr>
<pic:blipFill><a:blip r:embed="$rId"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>
<pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="$cx" cy="$cy"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr>
</pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r>"""
    }

    private fun buildLetterheadTable(
        lines: List<String>,
        leftImg: Pair<String, Pair<Int, Int>>?,
        rightImg: Pair<String, Pair<Int, Int>>?,
        font: String
    ): String {
        val noBorders = "<w:tblBorders><w:top w:val=\"none\"/><w:left w:val=\"none\"/><w:bottom w:val=\"none\"/><w:right w:val=\"none\"/><w:insideH w:val=\"none\"/><w:insideV w:val=\"none\"/></w:tblBorders>"
        val leftCell = leftImg?.let { "<w:p><w:pPr><w:jc w:val=\"left\"/></w:pPr>${imageRunXml(it.first, it.second.first, it.second.second, 56f)}</w:p>" } ?: "<w:p/>"
        val rightCell = rightImg?.let { "<w:p><w:pPr><w:jc w:val=\"right\"/></w:pPr>${imageRunXml(it.first, it.second.first, it.second.second, 56f)}</w:p>" } ?: "<w:p/>"
        val centerCell = if (lines.isEmpty()) "<w:p/>" else lines.joinToString("") { ln ->
            val bold = ln.any { it.isUpperCase() } && (ln.count { it.isUpperCase() } > ln.count { it.isLowerCase() } || ln.contains("Brgy"))
            paragraphXml(ln, font, sizeHalfPt = 21, bold = bold, center = true, spaceAfter = 40)
        }
        return "<w:tbl><w:tblPr><w:tblW w:w=\"9600\" w:type=\"dxa\"/>$noBorders</w:tblPr>" +
            "<w:tr>" +
            "<w:tc><w:tcPr><w:tcW w:w=\"1500\" w:type=\"dxa\"/><w:vAlign w:val=\"center\"/></w:tcPr>$leftCell</w:tc>" +
            "<w:tc><w:tcPr><w:tcW w:w=\"6600\" w:type=\"dxa\"/><w:vAlign w:val=\"center\"/></w:tcPr>$centerCell</w:tc>" +
            "<w:tc><w:tcPr><w:tcW w:w=\"1500\" w:type=\"dxa\"/><w:vAlign w:val=\"center\"/></w:tcPr>$rightCell</w:tc>" +
            "</w:tr></w:tbl><w:p><w:pPr><w:spacing w:after=\"120\"/></w:pPr></w:p>"
    }

    private fun buildDataTable(rows: List<List<String>>, font: String): String {
        val cols = (rows.maxOfOrNull { it.size } ?: 1).coerceAtLeast(1)
        val colW = 9600 / cols
        val borders = "<w:tblBorders>" +
            "<w:top w:val=\"single\" w:sz=\"4\" w:color=\"CBD5E1\"/>" +
            "<w:left w:val=\"single\" w:sz=\"4\" w:color=\"CBD5E1\"/>" +
            "<w:bottom w:val=\"single\" w:sz=\"4\" w:color=\"CBD5E1\"/>" +
            "<w:right w:val=\"single\" w:sz=\"4\" w:color=\"CBD5E1\"/>" +
            "<w:insideH w:val=\"single\" w:sz=\"4\" w:color=\"CBD5E1\"/>" +
            "<w:insideV w:val=\"single\" w:sz=\"4\" w:color=\"CBD5E1\"/>" +
            "</w:tblBorders>"
        return buildString {
            append("<w:tbl><w:tblPr><w:tblW w:w=\"9600\" w:type=\"dxa\"/>$borders</w:tblPr>")
            rows.forEachIndexed { ri, row ->
                append("<w:tr>")
                val fill = if (ri == 0) "2563EB" else if (ri % 2 == 0) "F8FAFC" else "FFFFFF"
                val color = if (ri == 0) "FFFFFF" else "0F172A"
                for (c in 0 until cols) {
                    val txt = row.getOrNull(c) ?: ""
                    append("<w:tc><w:tcPr><w:tcW w:w=\"$colW\" w:type=\"dxa\"/><w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"$fill\"/></w:tcPr>")
                    append("<w:p><w:pPr><w:spacing w:before=\"40\" w:after=\"40\"/></w:pPr><w:r><w:rPr><w:rFonts w:ascii=\"$font\" w:hAnsi=\"$font\"/>")
                    if (ri == 0) append("<w:b/>")
                    append("<w:color w:val=\"$color\"/><w:sz w:val=\"20\"/></w:rPr><w:t xml:space=\"preserve\">${esc(txt)}</w:t></w:r></w:p></w:tc>")
                }
                append("</w:tr>")
            }
            append("</w:tbl><w:p/>")
        }
    }

    private fun buildSignatureTable(
        sigs: List<com.edzone.docusnap.data.SignatureItem>,
        sigImgs: List<Pair<String, Pair<Int, Int>>?>,
        font: String
    ): String {
        val count = sigs.size.coerceAtLeast(1)
        val colW = 9600 / count
        val noBorders = "<w:tblBorders><w:top w:val=\"none\"/><w:left w:val=\"none\"/><w:bottom w:val=\"none\"/><w:right w:val=\"none\"/><w:insideH w:val=\"none\"/><w:insideV w:val=\"none\"/></w:tblBorders>"
        return buildString {
            append("<w:p><w:pPr><w:spacing w:before=\"420\"/></w:pPr></w:p>")
            append("<w:tbl><w:tblPr><w:tblW w:w=\"9600\" w:type=\"dxa\"/>$noBorders</w:tblPr><w:tr>")
            sigs.forEachIndexed { idx, s ->
                val img = sigImgs.getOrNull(idx)
                append("<w:tc><w:tcPr><w:tcW w:w=\"$colW\" w:type=\"dxa\"/><w:vAlign w:val=\"bottom\"/></w:tcPr>")
                if (img != null) {
                    append("<w:p><w:pPr><w:jc w:val=\"center\"/><w:spacing w:after=\"0\"/></w:pPr>${imageRunXml(img.first, img.second.first, img.second.second, 110f)}</w:p>")
                }
                if (s.name.isNotBlank()) {
                    append(paragraphXml(s.name, font, sizeHalfPt = 20, bold = true, center = true, spaceAfter = 20))
                }
                append("<w:p><w:pPr><w:jc w:val=\"center\"/><w:pBdr><w:top w:val=\"single\" w:sz=\"6\" w:space=\"4\" w:color=\"0F172A\"/></w:pBdr><w:spacing w:before=\"20\" w:after=\"0\"/></w:pPr>")
                append("<w:r><w:rPr><w:rFonts w:ascii=\"$font\" w:hAnsi=\"$font\"/><w:sz w:val=\"20\"/></w:rPr><w:t>${esc(s.role)}</w:t></w:r></w:p>")
                append("</w:tc>")
            }
            append("</w:tr></w:tbl>")
        }
    }
}
