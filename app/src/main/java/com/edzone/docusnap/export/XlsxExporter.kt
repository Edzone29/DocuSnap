package com.edzone.docusnap.export

import com.edzone.docusnap.data.AppSettings
import com.edzone.docusnap.data.ScanDocument
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure-Kotlin OOXML (.xlsx) generator — real Excel workbook with one sheet per scanned page,
 * styled navy title banner, blue column headers, borders, auto column widths, numeric detection,
 * and subtle "edzone" watermark row.
 */
object XlsxExporter {

    private fun esc(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun colName(index: Int): String {
        var i = index
        val sb = StringBuilder()
        while (i >= 0) {
            sb.insert(0, ('A' + (i % 26)))
            i = (i / 26) - 1
        }
        return sb.toString()
    }

    fun export(doc: ScanDocument, settings: AppSettings): ByteArray {
        val baos = ByteArrayOutputStream()
        val wm = if (settings.showWatermark) settings.watermarkText.ifBlank { "edzone" } else ""
        val sheets = doc.pages.mapIndexed { idx, p ->
            val rows = if (p.tableRows.isNotEmpty()) p.tableRows
            else p.rawText.lines().filter { it.isNotBlank() }.map { listOf(it) }.ifEmpty { listOf(listOf("")) }
            val sheetName = if (doc.pages.size == 1) "Scan" else "Page ${idx + 1}"
            sheetName to rows
        }.ifEmpty { listOf("Scan" to listOf(listOf(""))) }

        val contentTypes = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""")
            append("""<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""")
            append("""<Default Extension="xml" ContentType="application/xml"/>""")
            append("""<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""")
            append("""<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>""")
            sheets.indices.forEach { i ->
                append("""<Override PartName="/xl/worksheets/sheet${i + 1}.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""")
            }
            append("</Types>")
        }

        val rootRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

        val workbookXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets>""")
            sheets.forEachIndexed { i, (name, _) ->
                append("""<sheet name="${esc(name)}" sheetId="${i + 1}" r:id="rId${i + 1}"/>""")
            }
            append("</sheets></workbook>")
        }

        val workbookRels = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
            sheets.indices.forEach { i ->
                append("""<Relationship Id="rId${i + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${i + 1}.xml"/>""")
            }
            append("""<Relationship Id="rIdStyles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>""")
            append("</Relationships>")
        }

        // Style indexes: 0=default, 1=title banner, 2=header blue, 3=data border, 4=watermark muted
        val stylesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <fonts count="4">
    <font><sz val="11"/><name val="Calibri"/></font>
    <font><b/><sz val="13"/><color rgb="FFFFFFFF"/><name val="Calibri"/></font>
    <font><b/><sz val="11"/><color rgb="FFFFFFFF"/><name val="Calibri"/></font>
    <font><i/><sz val="9"/><color rgb="FF64748B"/><name val="Calibri"/></font>
  </fonts>
  <fills count="4">
    <fill><patternFill patternType="none"/></fill>
    <fill><patternFill patternType="gray125"/></fill>
    <fill><patternFill patternType="solid"><fgColor rgb="FF1E293B"/></patternFill></fill>
    <fill><patternFill patternType="solid"><fgColor rgb="FF2563EB"/></patternFill></fill>
  </fills>
  <borders count="2">
    <border><left/><right/><top/><bottom/><diagonal/></border>
    <border>
      <left style="thin"><color rgb="FFCBD5E1"/></left>
      <right style="thin"><color rgb="FFCBD5E1"/></right>
      <top style="thin"><color rgb="FFCBD5E1"/></top>
      <bottom style="thin"><color rgb="FFCBD5E1"/></bottom>
      <diagonal/>
    </border>
  </borders>
  <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
  <cellXfs count="5">
    <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
    <xf numFmtId="0" fontId="1" fillId="2" borderId="0" xfId="0" applyFont="1" applyFill="1"/>
    <xf numFmtId="0" fontId="2" fillId="3" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1"/>
    <xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0" applyBorder="1" applyAlignment="1"><alignment wrapText="1" vertical="top"/></xf>
    <xf numFmtId="0" fontId="3" fillId="0" borderId="0" xfId="0" applyFont="1"/>
  </cellXfs>
</styleSheet>"""

        ZipOutputStream(baos).use { zos ->
            fun put(entry: String, data: String) {
                zos.putNextEntry(ZipEntry(entry))
                zos.write(data.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            put("[Content_Types].xml", contentTypes)
            put("_rels/.rels", rootRels)
            put("xl/workbook.xml", workbookXml)
            put("xl/_rels/workbook.xml.rels", workbookRels)
            put("xl/styles.xml", stylesXml)

            sheets.forEachIndexed { idx, (_, rows) ->
                val maxCols = (rows.maxOfOrNull { it.size } ?: 1).coerceAtLeast(1)
                val colWidths = IntArray(maxCols) { c ->
                    val maxLen = rows.maxOfOrNull { it.getOrNull(c)?.length ?: 0 } ?: 12
                    maxLen.coerceIn(12, 46) + 4
                }
                val sheetXml = buildString {
                    append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
                    append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><cols>""")
                    colWidths.forEachIndexed { c, w ->
                        append("""<col min="${c + 1}" max="${c + 1}" width="$w" customWidth="1"/>""")
                    }
                    append("</cols><sheetData>")
                    // Row 1: Title banner
                    append("""<row r="1" ht="24" customHeight="1"><c r="A1" s="1" t="inlineStr"><is><t>${esc("${doc.title} (${doc.docType})")}</t></is></c></row>""")
                    rows.forEachIndexed { ri, row ->
                        val rNum = ri + 2
                        val style = if (ri == 0) 2 else 3
                        append("""<row r="$rNum">""")
                        for (c in 0 until maxCols) {
                            val raw = row.getOrNull(c)?.trim() ?: ""
                            val ref = "${colName(c)}$rNum"
                            val numVal = raw.replace(",", "").toDoubleOrNull()
                            if (ri > 0 && numVal != null && raw.matches(Regex("-?\\d[\\d,]*(\\.\\d+)?"))) {
                                append("""<c r="$ref" s="$style"><v>$numVal</v></c>""")
                            } else {
                                append("""<c r="$ref" s="$style" t="inlineStr"><is><t xml:space="preserve">${esc(raw)}</t></is></c>""")
                            }
                        }
                        append("</row>")
                    }
                    if (wm.isNotBlank()) {
                        val wr = rows.size + 3
                        append("""<row r="$wr"><c r="A$wr" s="4" t="inlineStr"><is><t>${esc("$wm · DocuSnap")}</t></is></c></row>""")
                    }
                    append("</sheetData>")
                    if (maxCols > 1) {
                        append("""<mergeCells count="1"><mergeCell ref="A1:${colName(maxCols - 1)}1"/></mergeCells>""")
                    }
                    append("</worksheet>")
                }
                put("xl/worksheets/sheet${idx + 1}.xml", sheetXml)
            }
        }
        return baos.toByteArray()
    }
}
