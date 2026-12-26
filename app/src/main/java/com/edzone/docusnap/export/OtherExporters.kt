package com.edzone.docusnap.export

import android.util.Base64
import com.edzone.docusnap.data.AppSettings
import com.edzone.docusnap.data.BlockKind
import com.edzone.docusnap.data.DocFormat
import com.edzone.docusnap.data.ScanDocument
import java.io.File

object OtherExporters {

    private fun esc(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun csvCell(s: String): String =
        if (s.contains(',') || s.contains('"') || s.contains('\n')) "\"${s.replace("\"", "\"\"")}\"" else s

    private fun pngDataUri(path: String?): String? {
        if (path.isNullOrBlank()) return null
        val f = File(path)
        if (!f.exists()) return null
        return runCatching {
            "data:image/png;base64," + Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
        }.getOrNull()
    }

    fun exportCsv(doc: ScanDocument): ByteArray {
        val sb = StringBuilder("\uFEFF")
        doc.pages.forEachIndexed { idx, p ->
            if (doc.pages.size > 1) sb.append("--- Page ${idx + 1} ---\r\n")
            val rows = if (p.tableRows.isNotEmpty()) p.tableRows
            else p.rawText.lines().filter { it.isNotBlank() }.map { listOf(it) }
            rows.forEach { row ->
                sb.append(row.joinToString(",") { csvCell(it) }).append("\r\n")
            }
        }
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    fun exportTxt(doc: ScanDocument, settings: AppSettings): ByteArray {
        val wm = if (settings.showWatermark) settings.watermarkText.ifBlank { "edzone" } else ""
        val sb = StringBuilder("\uFEFF")
        doc.pages.forEachIndexed { idx, p ->
            if (idx > 0) sb.append("\n\n========== PAGE ${idx + 1} ==========\n\n")
            sb.append(p.rawText.trim())
        }
        if (wm.isNotBlank()) sb.append("\n\n---\n$wm · DocuSnap")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    fun exportHtml(doc: ScanDocument, settings: AppSettings): ByteArray {
        val wm = if (settings.showWatermark) settings.watermarkText.ifBlank { "edzone" } else ""
        val pagesHtml = doc.pages.joinToString("<div style=\"page-break-after:always;\"></div>") { p ->
            val useSaved = settings.useSavedLetterhead && settings.savedLetterheadLines.isNotEmpty()
            val leftUri = if (p.useLogos) pngDataUri(if (useSaved) settings.savedLeftLogoPath else p.leftLogoPath) else null
            val rightUri = if (p.useLogos) pngDataUri(if (useSaved) settings.savedRightLogoPath else p.rightLogoPath) else null
            val lhLines = if (useSaved) settings.savedLetterheadLines else p.blocks.filter { it.kind == BlockKind.LETTERHEAD }.map { it.text }
            val sb = StringBuilder("<div class=\"sheet\">")
            if (lhLines.isNotEmpty() || leftUri != null || rightUri != null) {
                sb.append("<table class=\"lh\"><tr>")
                sb.append("<td class=\"logo\">${leftUri?.let { "<img src=\"$it\"/>" } ?: ""}</td>")
                sb.append("<td class=\"center\">${lhLines.joinToString("") { "<div>${esc(it)}</div>" }}</td>")
                sb.append("<td class=\"logo right\">${rightUri?.let { "<img src=\"$it\"/>" } ?: ""}</td>")
                sb.append("</tr></table>")
            }
            if (p.forceTable && p.tableRows.isNotEmpty()) {
                sb.append(tableHtml(p.tableRows))
            } else {
                p.blocks.filter { it.kind != BlockKind.LETTERHEAD }.forEach { b ->
                    when (b.kind) {
                        BlockKind.HEADING -> sb.append("<h2 style=\"text-align:${if (b.centered) "center" else "left"};\">${esc(b.text)}</h2>")
                        BlockKind.PARAGRAPH -> sb.append("<p>${esc(b.text)}</p>")
                        BlockKind.BULLET_LIST -> sb.append("<ul>${b.items.joinToString("") { "<li>${esc(it)}</li>" }}</ul>")
                        BlockKind.NUMBERED_LIST -> sb.append("<ol>${b.items.joinToString("") { "<li>${esc(it)}</li>" }}</ol>")
                        BlockKind.TABLE -> if (b.rows.isNotEmpty()) sb.append(tableHtml(b.rows))
                        BlockKind.SIGNATURES -> {
                            sb.append("<table class=\"sigs\"><tr>")
                            b.signatures.forEach { s ->
                                val sigImg = if (p.useSignatures) pngDataUri(s.imagePath) else null
                                sb.append("<td>${sigImg?.let { "<img src=\"$it\" style=\"max-height:52px;display:block;margin:0 auto 2px;\"/>" } ?: ""}")
                                sb.append("<div class=\"name\">${esc(s.name)}</div><div class=\"role\">${esc(s.role)}</div></td>")
                            }
                            sb.append("</tr></table>")
                        }
                        else -> Unit
                    }
                }
            }
            if (wm.isNotBlank()) sb.append("<footer>${esc("$wm · DocuSnap")}</footer>")
            sb.append("</div>").toString()
        }
        val html = """<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"/><title>${esc(doc.title)}</title>
<style>body{font-family:"Times New Roman",Georgia,Arial,sans-serif;background:#f1f5f9;margin:0;padding:18px;color:#0f172a;}
.sheet{max-width:790px;margin:0 auto 20px;background:#fff;padding:34px 42px;border-radius:6px;box-shadow:0 4px 16px rgba(15,23,42,.08);}
.lh{width:100%;border-collapse:collapse;margin-bottom:16px;} .lh .logo{width:76px;vertical-align:middle;}
.lh .logo img{max-width:68px;max-height:68px;} .lh .right{text-align:right;} .lh .center{text-align:center;font-weight:bold;line-height:1.4;}
h2{font-size:16px;margin:18px 0 12px;} p,li{font-size:14.5px;line-height:1.55;} li{margin-bottom:6px;}
table.data{width:100%;border-collapse:collapse;font-family:Arial,sans-serif;font-size:12.5px;margin:12px 0;}
table.data th{background:#2563eb;color:#fff;padding:6px 8px;border:1px solid #1d4ed8;text-align:left;}
table.data td{padding:5px 8px;border:1px solid #cbd5e1;} table.data tr:nth-child(even) td{background:#f8fafc;}
.sigs{width:100%;border-collapse:collapse;margin-top:42px;text-align:center;} .sigs td{vertical-align:bottom;padding:0 18px;}
.sigs .name{font-weight:bold;min-height:18px;} .sigs .role{border-top:1px solid #0f172a;padding-top:4px;margin-top:2px;}
footer{margin-top:28px;border-top:1px solid #e2e8f0;padding-top:6px;text-align:right;font-size:11px;color:#94a3b8;}
@media print{body{background:#fff;padding:0;}.sheet{box-shadow:none;margin:0;}}</style></head><body>$pagesHtml</body></html>"""
        return html.toByteArray(Charsets.UTF_8)
    }

    private fun tableHtml(rows: List<List<String>>): String {
        val cols = (rows.maxOfOrNull { it.size } ?: 1).coerceAtLeast(1)
        val hdr = (0 until cols).joinToString("") { "<th>${esc(rows.first().getOrNull(it) ?: "")}</th>" }
        val body = rows.drop(1).joinToString("") { r ->
            "<tr>${(0 until cols).joinToString("") { "<td>${esc(r.getOrNull(it) ?: "")}</td>" }}</tr>"
        }
        return "<table class=\"data\"><thead><tr>$hdr</tr></thead><tbody>$body</tbody></table>"
    }

    fun exportByFormat(doc: ScanDocument, format: DocFormat, settings: AppSettings): ByteArray = when (format) {
        DocFormat.DOCX -> DocxExporter.export(doc, settings)
        DocFormat.XLSX -> XlsxExporter.export(doc, settings)
        DocFormat.PDF -> PdfExporter.export(doc, settings)
        DocFormat.CSV -> exportCsv(doc)
        DocFormat.HTML -> exportHtml(doc, settings)
        DocFormat.TXT -> exportTxt(doc, settings)
    }
}
