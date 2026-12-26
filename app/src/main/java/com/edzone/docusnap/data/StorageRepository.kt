package com.edzone.docusnap.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.io.File

class StorageRepository(context: Context) {
    private val gson = Gson()
    private val prefs = context.getSharedPreferences("docusnap_prefs", Context.MODE_PRIVATE)
    private val historyFile = File(context.filesDir, "history.json")
    val scansDir: File = File(context.filesDir, "scans").apply { mkdirs() }
    val exportsCacheDir: File = File(context.cacheDir, "exports").apply { mkdirs() }

    fun loadSettings(): AppSettings {
        val raw = prefs.getString("settings", null) ?: return AppSettings()
        return runCatching { gson.fromJson(raw, AppSettings::class.java) ?: AppSettings() }
            .getOrDefault(AppSettings())
    }

    fun saveSettings(settings: AppSettings) {
        prefs.edit().putString("settings", gson.toJson(settings)).apply()
    }

    fun loadHistory(): List<ScanDocument> {
        if (!historyFile.exists()) return emptyList()
        return runCatching {
            val type = object : TypeToken<List<ScanDocument>>() {}.type
            gson.fromJson<List<ScanDocument>>(historyFile.readText(), type) ?: emptyList()
        }.getOrDefault(emptyList()).sortedByDescending { it.updatedAt }
    }

    fun saveDocument(doc: ScanDocument): List<ScanDocument> {
        val updated = loadHistory().toMutableList()
        val idx = updated.indexOfFirst { it.id == doc.id }
        val stamped = doc.copy(updatedAt = System.currentTimeMillis())
        if (idx >= 0) updated[idx] = stamped else updated.add(0, stamped)
        historyFile.writeText(gson.toJson(updated))
        return updated.sortedByDescending { it.updatedAt }
    }

    fun deleteDocument(docId: String): List<ScanDocument> {
        val current = loadHistory().toMutableList()
        val target = current.find { it.id == docId }
        target?.pages?.forEach { p ->
            runCatching { File(p.imagePath).delete() }
            p.leftLogoPath?.let { runCatching { File(it).delete() } }
            p.rightLogoPath?.let { runCatching { File(it).delete() } }
            p.signaturePaths.forEach { runCatching { File(it).delete() } }
        }
        current.removeAll { it.id == docId }
        historyFile.writeText(gson.toJson(current))
        return current.sortedByDescending { it.updatedAt }
    }

    fun clearHistory(): List<ScanDocument> {
        scansDir.listFiles()?.forEach { runCatching { it.delete() } }
        historyFile.writeText("[]")
        return emptyList()
    }
}
