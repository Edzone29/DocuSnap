package com.edzone.docusnap.data

import java.util.UUID

enum class DocFormat(val label: String, val ext: String, val mime: String) {
    DOCX("Word", "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    XLSX("Excel", "xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    PDF("PDF", "pdf", "application/pdf"),
    CSV("CSV", "csv", "text/csv"),
    HTML("HTML", "html", "text/html"),
    TXT("TXT", "txt", "text/plain")
}

enum class BlockKind {
    LETTERHEAD,
    HEADING,
    PARAGRAPH,
    BULLET_LIST,
    NUMBERED_LIST,
    TABLE,
    SIGNATURES
}

data class SignatureItem(
    val name: String = "",
    val role: String = "",
    val imagePath: String? = null
)

data class DocBlock(
    val kind: BlockKind,
    val text: String = "",
    val items: List<String> = emptyList(),
    val rows: List<List<String>> = emptyList(),
    val signatures: List<SignatureItem> = emptyList(),
    val centered: Boolean = false,
    val bold: Boolean = false
)

data class ScannedPage(
    val id: String = UUID.randomUUID().toString(),
    val imagePath: String = "",
    val leftLogoPath: String? = null,
    val rightLogoPath: String? = null,
    val signaturePaths: List<String> = emptyList(),
    val rawText: String = "",
    val blocks: List<DocBlock> = emptyList(),
    val tableRows: List<List<String>> = emptyList(),
    val detectedFormat: DocFormat = DocFormat.DOCX,
    val detectedDocType: String = "Document",
    val reason: String = "",
    val useLogos: Boolean = true,
    val useSignatures: Boolean = true,
    val forceTable: Boolean = false,
    val width: Int = 1000,
    val height: Int = 1400
)

data class ScanDocument(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "Scanned_Document",
    val docType: String = "Document",
    val date: String = "",
    val pages: List<ScannedPage> = emptyList(),
    val recommendedFormat: DocFormat = DocFormat.DOCX,
    val updatedAt: Long = System.currentTimeMillis()
)

data class AppSettings(
    val showWatermark: Boolean = true,
    val watermarkText: String = "edzone",
    val darkMode: Boolean = false,
    val useSavedLetterhead: Boolean = false,
    val savedLeftLogoPath: String? = null,
    val savedRightLogoPath: String? = null,
    val savedLetterheadLines: List<String> = emptyList()
)
