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
    var isScanning by mutableStateOf(false)
        private set
    var statusMessage by mutableStateOf<String?>(null)
        private set
    var lastSavedFile by mutableStateOf<Pair<Uri, String>?>(null)
        private set

    fun clearMessage() { statusMessage = null }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        settings = transform(settings)
        repo.saveSettings(settings)
    }

    fun scanUris(uris: List<Uri>, appendToActive: Boolean = false) {
        if (uris.isEmpty()) return
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            isScanning = true
            statusMessage = "Scanning ${uris.size} item(s) offline..."
            try {
                val newPages = withContext(Dispatchers.IO) {
                    val collected = mutableListOf<ScannedPage>()
                    for (uri in uris) {
                        val mime = ctx.contentResolver.getType(uri) ?: ""
                        if (mime == "application/pdf" || uri.toString().lowercase(Locale.US).endsWith(".pdf")) {
                            val pdfBitmaps = OcrProcessor.renderPdfPages(ctx, uri)
                            for (bmp in pdfBitmaps) {
                                collected.add(OcrProcessor.processBitmap(bmp, repo.scansDir))
                                bmp.recycle()
                            }
                        } else {
                            val bmp = OcrProcessor.decodeBitmap(ctx, uri) ?: continue
                            collected.add(OcrProcessor.processBitmap(bmp, repo.scansDir))
                            bmp.recycle()
                        }
                    }
                    collected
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
