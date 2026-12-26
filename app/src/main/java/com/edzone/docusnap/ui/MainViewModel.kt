package com.edzone.docusnap.ui

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.edzone.docusnap.data.AppSettings
import com.edzone.docusnap.data.BlockKind
import com.edzone.docusnap.data.DocFormat
import com.edzone.docusnap.data.ScanDocument
import com.edzone.docusnap.data.ScannedPage
import com.edzone.docusnap.data.StorageRepository
import com.edzone.docusnap.export.OtherExporters
import com.edzone.docusnap.export.PdfExporter
import com.edzone.docusnap.ocr.DocumentImporter
import com.edzone.docusnap.ocr.OcrProcessor
import com.edzone.docusnap.util.FileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = StorageRepository(app)

    var settings by mutableStateOf(repo.loadSettings())
        private set
    var history by mutableStateOf(repo.loadHistory())
        private set
    var activeDoc by mutableStateOf<ScanDocument?>(null)
        private set
    var convertDocs by mutableStateOf<List<ScanDocument>>(emptyList())
        private set
    var convertTargetFormat by mutableStateOf(DocFormat.PDF)
    var isScanning by mutableStateOf(false)
        private set
    var isConverting by mutableStateOf(false)
        private set
    var statusMessage by mutableStateOf<String?>(null)
        private set
    var lastSavedFile by mutableStateOf<Pair<Uri, String>?>(null)
        private set

    fun clearMessage() { statusMessage = null }

    fun clearConvertQueue() { convertDocs = emptyList() }

    fun removeConvertDoc(id: String) {
        convertDocs = convertDocs.filterNot { it.id == id }
    }

    fun openDocInConvert(doc: ScanDocument) {
        convertDocs = listOf(doc)
        convertTargetFormat = doc.recommendedFormat
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        settings = transform(settings)
        repo.saveSettings(settings)
    }

    private suspend fun readUriToPages(ctx: Application, uri: Uri): Pair<String, List<ScannedPage>> {
        val mime = (ctx.contentResolver.getType(uri) ?: "").lowercase(Locale.US)
        val path = uri.toString().lowercase(Locale.US)
        val displayName = resolveDisplayName(ctx, uri)
        val pages = when {
            mime.contains("wordprocessingml") || path.endsWith(".docx") || displayName.lowercase(Locale.US).endsWith(".docx") ->
                DocumentImporter.importDocx(ctx, uri)
            mime.contains("spreadsheetml") || path.endsWith(".xlsx") || displayName.lowercase(Locale.US).endsWith(".xlsx") ->
                DocumentImporter.importXlsx(ctx, uri)
            mime == "application/pdf" || path.endsWith(".pdf") || displayName.lowercase(Locale.US).endsWith(".pdf") ->
                OcrProcessor.renderPdfPages(ctx, uri).map { bmp ->
                    try { OcrProcessor.processBitmap(bmp, repo.scansDir) } finally { bmp.recycle() }
                }
            else -> {
                val bmp = OcrProcessor.decodeBitmap(ctx, uri)
                if (bmp != null) {
                    try { listOf(OcrProcessor.processBitmap(bmp, repo.scansDir)) } finally { bmp.recycle() }
                } else emptyList()
            }
        }
        return displayName to pages
    }

    private fun resolveDisplayName(ctx: Application, uri: Uri): String {
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: ""
            }
        }
        return uri.lastPathSegment ?: ""
    }

    /** Dedicated Convert page loader: accepts Photos, PDF, Word (.docx), and Excel (.xlsx). */
    fun loadConvertUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            isConverting = true
            statusMessage = "Reading ${uris.size} file(s)..."
            try {
                val loaded = withContext(Dispatchers.IO) {
                    uris.mapNotNull { uri ->
                        val (displayName, pages) = readUriToPages(ctx, uri)
                        if (pages.isEmpty()) return@mapNotNull null
                        val first = pages.first()
                        val cleanName = displayName.substringBeforeLast('.').trim()
                        val title = cleanName.ifEmpty { OcrProcessor.suggestFilename(first.detectedDocType, first.rawText) }
                        ScanDocument(
                            title = title,
                            docType = first.detectedDocType,
                            date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()),
                            pages = pages,
                            recommendedFormat = first.detectedFormat
                        )
                    }
                }
                if (loaded.isEmpty()) {
                    statusMessage = "Could not read selected file(s). Use JPG, PNG, PDF, DOCX, or XLSX."
                    return@launch
                }
                convertDocs = loaded
                // Smart default target format pre-selected in the dropdown
                convertTargetFormat = loaded.first().recommendedFormat
                var curHist = history
                withContext(Dispatchers.IO) {
                    loaded.forEach { curHist = repo.saveDocument(it) }
                }
                history = curHist
                statusMessage = "Loaded ${loaded.size} file(s). Pick output format and tap Convert."
            } catch (e: Exception) {
                statusMessage = "Load failed: ${e.message}"
            } finally {
                isConverting = false
            }
        }
    }

    fun runBatchConvert(format: DocFormat = convertTargetFormat) {
        if (convertDocs.isEmpty()) return
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            isConverting = true
            var count = 0
            var last: Pair<Uri, String>? = null
            var lastName = ""
            withContext(Dispatchers.IO) {
                convertDocs.forEach { doc ->
                    runCatching {
                        val bytes = OtherExporters.exportByFormat(doc, format, settings)
                        val name = FileUtils.safeFilename(doc.title, format)
                        val uri = FileUtils.saveToDownloads(ctx, name, format.mime, bytes)
                        if (uri != null) {
                            count++
                            last = uri to format.mime
                            lastName = name
                        }
                    }
                }
            }
            isConverting = false
            lastSavedFile = last
            statusMessage = when {
                count == 1 -> "Saved to Downloads/$lastName"
                count > 1 -> "Saved to Downloads/ ($count ${format.label} files)"
                else -> "Conversion failed."
            }
        }
    }

    fun scanUris(uris: List<Uri>, appendToActive: Boolean = false) {
        if (uris.isEmpty()) return
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            isScanning = true
            statusMessage = "Scanning ${uris.size} page(s) offline..."
            try {
                val newPages = withContext(Dispatchers.IO) {
                    uris.flatMap { uri -> readUriToPages(ctx, uri).second }
                }
                if (newPages.isEmpty()) {
                    statusMessage = "Could not read selected file(s)."
                    return@launch
                }
                val baseDoc = if (appendToActive && activeDoc != null) activeDoc!! else null
                val mergedPages = (baseDoc?.pages ?: emptyList()) + newPages
                val first = mergedPages.first()
                val title = baseDoc?.title ?: OcrProcessor.suggestFilename(first.detectedDocType, first.rawText)
                val doc = (baseDoc ?: ScanDocument(
                    title = title,
                    docType = first.detectedDocType,
                    date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                )).copy(
                    pages = mergedPages,
                    recommendedFormat = first.detectedFormat,
                    updatedAt = System.currentTimeMillis()
                )
                activeDoc = doc
                history = withContext(Dispatchers.IO) { repo.saveDocument(doc) }
                statusMessage = "Scanned ${mergedPages.size} page(s). Ready to export!"
            } catch (e: Exception) {
                statusMessage = "Scan error: ${e.message}"
            } finally {
                isScanning = false
            }
        }
    }

    fun updateActiveTitle(newTitle: String) {
        val d = activeDoc ?: return
        val updated = d.copy(title = newTitle)
        activeDoc = updated
        history = repo.saveDocument(updated)
    }

    fun updatePageToggle(pageId: String, useLogos: Boolean? = null, useSignatures: Boolean? = null, forceTable: Boolean? = null) {
        val d = activeDoc ?: return
        val pages = d.pages.map { p ->
            if (p.id != pageId) p else p.copy(
                useLogos = useLogos ?: p.useLogos,
                useSignatures = useSignatures ?: p.useSignatures,
                forceTable = forceTable ?: p.forceTable
            )
        }
        val updated = d.copy(pages = pages)
        activeDoc = updated
        history = repo.saveDocument(updated)
    }

    fun updatePageText(pageId: String, newText: String) {
        val d = activeDoc ?: return
        val pages = d.pages.map { p ->
            if (p.id != pageId) p else p.copy(rawText = newText)
        }
        val updated = d.copy(pages = pages)
        activeDoc = updated
        history = repo.saveDocument(updated)
    }

    fun movePage(index: Int, delta: Int) {
        val d = activeDoc ?: return
        val target = index + delta
        if (target !in d.pages.indices) return
        val mutable = d.pages.toMutableList()
        val tmp = mutable[index]
        mutable[index] = mutable[target]
        mutable[target] = tmp
        val updated = d.copy(pages = mutable)
        activeDoc = updated
        history = repo.saveDocument(updated)
    }

    fun removePage(pageId: String) {
        val d = activeDoc ?: return
        val remaining = d.pages.filterNot { it.id == pageId }
        activeDoc = if (remaining.isEmpty()) null else d.copy(pages = remaining)
        if (activeDoc != null) history = repo.saveDocument(activeDoc!!)
    }

    fun saveLetterheadFromPage(page: ScannedPage) {
        val lhLines = page.blocks.filter { it.kind == BlockKind.LETTERHEAD }.map { it.text }
        updateSettings {
            it.copy(
                savedLeftLogoPath = page.leftLogoPath ?: it.savedLeftLogoPath,
                savedRightLogoPath = page.rightLogoPath ?: it.savedRightLogoPath,
                savedLetterheadLines = if (lhLines.isNotEmpty()) lhLines else it.savedLetterheadLines,
                useSavedLetterhead = true
            )
        }
        statusMessage = "Saved reusable letterhead & logos!"
    }

    fun openFromHistory(doc: ScanDocument) {
        activeDoc = doc
    }

    fun clearActiveDoc() {
        activeDoc = null
    }

    fun deleteDoc(docId: String) {
        history = repo.deleteDocument(docId)
        if (activeDoc?.id == docId) activeDoc = null
        statusMessage = "Deleted scan."
    }

    fun clearAllHistory() {
        history = repo.clearHistory()
        activeDoc = null
        statusMessage = "History cleared."
    }

    fun exportAndSave(doc: ScanDocument, format: DocFormat) {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            try {
                val (fileName, uri) = withContext(Dispatchers.IO) {
                    val bytes = OtherExporters.exportByFormat(doc, format, settings)
                    val name = FileUtils.safeFilename(doc.title, format)
                    name to FileUtils.saveToDownloads(ctx, name, format.mime, bytes)
                }
                if (uri != null) {
                    lastSavedFile = uri to format.mime
                    statusMessage = "Saved to Downloads/$fileName"
                } else {
                    statusMessage = "Failed to save $fileName"
                }
            } catch (e: Exception) {
                statusMessage = "Export failed: ${e.message}"
            }
        }
    }

    fun exportAllFormats(doc: ScanDocument) {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            var count = 0
            var last: Pair<Uri, String>? = null
            withContext(Dispatchers.IO) {
                DocFormat.entries.forEach { fmt ->
                    runCatching {
                        val bytes = OtherExporters.exportByFormat(doc, fmt, settings)
                        val name = FileUtils.safeFilename(doc.title, fmt)
                        val uri = FileUtils.saveToDownloads(ctx, name, fmt.mime, bytes)
                        if (uri != null) {
                            count++
                            last = uri to fmt.mime
                        }
                    }
                }
            }
            lastSavedFile = last
            statusMessage = "Saved $count format(s) to Downloads/"
        }
    }

    fun batchShareDocs(docs: List<ScanDocument>, format: DocFormat) {
        if (docs.isEmpty()) return
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            val uris = withContext(Dispatchers.IO) {
                docs.mapNotNull { doc ->
                    runCatching {
                        val bytes = OtherExporters.exportByFormat(doc, format, settings)
                        val name = FileUtils.safeFilename(doc.title, format)
                        FileUtils.writeToShareCache(ctx, name, bytes)
                    }.getOrNull()
                }
            }
            if (uris.isNotEmpty()) {
                FileUtils.shareUris(ctx, uris, format.mime)
            } else {
                statusMessage = "Nothing to share."
            }
        }
    }

    fun batchExportDocs(docs: List<ScanDocument>, format: DocFormat) {
        if (docs.isEmpty()) return
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            var count = 0
            withContext(Dispatchers.IO) {
                docs.forEach { doc ->
                    runCatching {
                        val bytes = OtherExporters.exportByFormat(doc, format, settings)
                        val name = FileUtils.safeFilename(doc.title, format)
                        if (FileUtils.saveToDownloads(ctx, name, format.mime, bytes) != null) count++
                    }
                }
            }
            statusMessage = "Exported $count ${format.label} file(s) to Downloads/"
        }
    }

    fun printDoc(doc: ScanDocument) {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val bytes = PdfExporter.export(doc, settings)
                    File(repo.exportsCacheDir, "print_${doc.id}.pdf").apply { writeBytes(bytes) }
                }
                FileUtils.printPdfFile(ctx, file, doc.title.ifBlank { "DocuSnap" })
            } catch (e: Exception) {
                statusMessage = "Print failed: ${e.message}"
            }
        }
    }

    fun openLastSaved() {
        val (uri, mime) = lastSavedFile ?: return
        runCatching { FileUtils.openUri(getApplication(), uri, mime) }
            .onFailure { statusMessage = "No app found to open this file." }
    }
}
