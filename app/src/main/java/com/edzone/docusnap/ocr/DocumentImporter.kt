package com.edzone.docusnap.ocr

import android.content.Context
import android.net.Uri
import android.util.Xml
import com.edzone.docusnap.data.BlockKind
import com.edzone.docusnap.data.DocBlock
import com.edzone.docusnap.data.DocFormat
import com.edzone.docusnap.data.ScannedPage
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Pure-Kotlin OOXML reader for importing real Word (.docx) and Excel (.xlsx) files
 * directly with ZERO OCR mistakes.
 */
object DocumentImporter {

    fun importDocx(context: Context, uri: Uri): List<ScannedPage> {
        var docXml: ByteArray? = null
        context.contentResolver.openInputStream(uri)?.use { stream ->
            ZipInputStream(stream).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (entry.name == "word/document.xml") {
                        docXml = zis.readBytes()
                        break
                    }
                    entry = zis.nextEntry
                }
            }
        }
        val bytes = docXml ?: return emptyList()
        val blocks = mutableListOf<DocBlock>()
        val rawLines = mutableListOf<String>()
        val allTableRows = mutableListOf<List<String>>()

        val parser = Xml.newPullParser()
        parser.setInput(bytes.inputStream(), "UTF-8")

        var inTable = false
        var inParagraph = false
        var inText = false
        var isBold = false
        var isCentered = false
        val paraBuf = StringBuilder()
        var currentRow: MutableList<String>? = null
        val cellBuf = StringBuilder()
        var currentTable = mutableListOf<List<String>>()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name?.substringAfter(':') ?: ""
                    when (name) {
                        "tbl" -> {
                            inTable = true
                            currentTable = mutableListOf()
                        }
                        "tr" -> if (inTable) currentRow = mutableListOf()
                        "tc" -> if (inTable) cellBuf.clear()
                        "p" -> {
                            inParagraph = true
                            paraBuf.clear()
                            isBold = false
                            isCentered = false
                        }
                        "b" -> if (inParagraph) isBold = true
                        "jc" -> {
                            val v = parser.getAttributeValue(null, "w:val")
                                ?: parser.getAttributeValue(null, "val")
                            if (v == "center") isCentered = true
                        }
                        "t" -> inText = true
                        "tab" -> {
                            if (inTable) cellBuf.append(" ")
                            else if (inParagraph) paraBuf.append("\t")
                        }
                        "br" -> {
                            if (inTable) cellBuf.append(" ")
                            else if (inParagraph) paraBuf.append("\n")
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inText) {
                        val txt = parser.text ?: ""
                        if (inTable) cellBuf.append(txt)
                        else if (inParagraph) paraBuf.append(txt)
                    }
                }
                XmlPullParser.END_TAG -> {
                    val name = parser.name?.substringAfter(':') ?: ""
                    when (name) {
                        "t" -> inText = false
                        "p" -> {
                            if (inTable) {
                                if (cellBuf.isNotEmpty()) cellBuf.append(" ")
                            } else {
                                val text = paraBuf.toString().trim()
                                if (text.isNotEmpty()) {
                                    rawLines.add(text)
                                    val letters = text.filter { it.isLetter() }
                                    val kind = when {
                                        isCentered && text.length <= 72 -> BlockKind.LETTERHEAD
                                        letters.length >= 5 && letters.all { it.isUpperCase() } && text.length <= 96 -> BlockKind.HEADING
                                        text.startsWith("•") || text.startsWith("- ") -> BlockKind.BULLET_LIST
                                        else -> BlockKind.PARAGRAPH
                                    }
                                    if (kind == BlockKind.BULLET_LIST) {
                                        val cleanItem = text.removePrefix("•").removePrefix("-").trim()
                                        blocks.add(DocBlock(BlockKind.BULLET_LIST, items = listOf(cleanItem)))
                                    } else {
                                        blocks.add(DocBlock(kind, text = text, centered = isCentered, bold = isBold))
                                    }
                                }
                            }
                            inParagraph = false
                        }
                        "tc" -> if (inTable) currentRow?.add(cellBuf.toString().trim())
                        "tr" -> if (inTable) {
                            currentRow?.takeIf { r -> r.any { it.isNotBlank() } }?.let {
                                currentTable.add(it)
                                allTableRows.add(it)
                                rawLines.add(it.joinToString(" | "))
                            }
                            currentRow = null
                        }
                        "tbl" -> {
                            if (currentTable.isNotEmpty()) {
                                blocks.add(DocBlock(BlockKind.TABLE, rows = currentTable.toList()))
                            }
                            inTable = false
                        }
                    }
                }
            }
            event = parser.next()
        }

        val fullText = rawLines.joinToString("\n").trim()
        return listOf(
            ScannedPage(
                rawText = fullText,
                blocks = blocks,
                tableRows = allTableRows.ifEmpty { rawLines.map { listOf(it) } },
                detectedFormat = DocFormat.PDF,
                detectedDocType = "Word",
                reason = "Imported directly from .docx (zero OCR error) — ready to convert.",
                useLogos = false,
                useSignatures = false
            )
        )
    }

    fun importXlsx(context: Context, uri: Uri): List<ScannedPage> {
        val entries = mutableMapOf<String, ByteArray>()
        context.contentResolver.openInputStream(uri)?.use { stream ->
            ZipInputStream(stream).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val n = entry.name
                    if (n == "xl/sharedStrings.xml" || (n.startsWith("xl/worksheets/sheet") && n.endsWith(".xml"))) {
                        entries[n] = zis.readBytes()
                    }
                    entry = zis.nextEntry
                }
            }
        }
        val sharedStrings = entries["xl/sharedStrings.xml"]?.let { parseSharedStrings(it.inputStream()) } ?: emptyList()
        val sheetKeys = entries.keys.filter { it.startsWith("xl/worksheets/sheet") }.sorted()
        if (sheetKeys.isEmpty()) return emptyList()

        return sheetKeys.mapIndexed { idx, key ->
            val rows = parseWorksheet(entries[key]!!.inputStream(), sharedStrings)
            val rawText = rows.joinToString("\n") { it.joinToString(" | ") }
            val blocks = if (rows.isNotEmpty()) listOf(DocBlock(BlockKind.TABLE, rows = rows)) else emptyList()
            ScannedPage(
                rawText = rawText,
                blocks = blocks,
                tableRows = rows,
                detectedFormat = DocFormat.PDF,
                detectedDocType = if (sheetKeys.size > 1) "Excel (Sheet ${idx + 1})" else "Excel",
                reason = "Imported directly from .xlsx (${rows.size} row(s), zero OCR error).",
                useLogos = false,
                useSignatures = false,
                forceTable = true
            )
        }
    }

    private fun parseSharedStrings(stream: InputStream): List<String> {
        val list = mutableListOf<String>()
        val parser = Xml.newPullParser()
        parser.setInput(stream, "UTF-8")
        var inSi = false
        var inT = false
        val buf = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val n = parser.name?.substringAfter(':') ?: ""
                    if (n == "si") { inSi = true; buf.clear() }
                    else if (n == "t" && inSi) inT = true
                }
                XmlPullParser.TEXT -> if (inT) buf.append(parser.text ?: "")
                XmlPullParser.END_TAG -> {
                    val n = parser.name?.substringAfter(':') ?: ""
                    if (n == "t") inT = false
                    else if (n == "si") { list.add(buf.toString()); inSi = false }
                }
            }
            event = parser.next()
        }
        return list
    }

    private fun colIndexFromRef(ref: String?): Int {
        if (ref.isNullOrBlank()) return -1
        var col = 0
        for (ch in ref) {
            if (ch.isLetter()) col = col * 26 + (ch.uppercaseChar() - 'A' + 1)
            else break
        }
        return col - 1
    }

    private fun parseWorksheet(stream: InputStream, sharedStrings: List<String>): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val parser = Xml.newPullParser()
        parser.setInput(stream, "UTF-8")
        var currentRow: MutableList<String>? = null
        var cellType = ""
        var cellCol = -1
        var inVal = false
        val valBuf = StringBuilder()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val n = parser.name?.substringAfter(':') ?: ""
                    when (n) {
                        "row" -> currentRow = mutableListOf()
                        "c" -> {
                            cellType = parser.getAttributeValue(null, "t") ?: ""
                            cellCol = colIndexFromRef(parser.getAttributeValue(null, "r"))
                            valBuf.clear()
                        }
                        "v", "t" -> inVal = true
                    }
                }
                XmlPullParser.TEXT -> if (inVal) valBuf.append(parser.text ?: "")
                XmlPullParser.END_TAG -> {
                    val n = parser.name?.substringAfter(':') ?: ""
                    when (n) {
                        "v", "t" -> inVal = false
                        "c" -> {
                            val row = currentRow
                            if (row != null) {
                                val raw = valBuf.toString()
                                val text = if (cellType == "s") {
                                    raw.toIntOrNull()?.let { sharedStrings.getOrNull(it) } ?: raw
                                } else raw
                                if (cellCol >= 0) {
                                    while (row.size <= cellCol) row.add("")
                                    row[cellCol] = text.trim()
                                } else {
                                    row.add(text.trim())
                                }
                            }
                        }
                        "row" -> {
                            currentRow?.takeIf { r -> r.any { it.isNotBlank() } }?.let { rows.add(it) }
                            currentRow = null
                        }
                    }
                }
            }
            event = parser.next()
        }
        return rows
    }
}
