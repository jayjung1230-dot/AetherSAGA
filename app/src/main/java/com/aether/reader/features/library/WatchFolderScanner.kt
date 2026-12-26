package com.aether.reader.features.library

import android.content.Context
import android.net.Uri
import android.os.Environment
import com.aether.reader.data.AppDatabase
import com.aether.reader.data.CoverCache
import com.aether.reader.data.FileImportManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Modular Watch Folder Auto-Scanner.
 * Scans a configured directory (plus 1 level of subfolders) for supported e-book formats
 * and imports new files through FileImportManager with automatic duplicate detection.
 */
object WatchFolderScanner {

    val SUPPORTED_EXTENSIONS: Set<String> = setOf(
        "epub", "pdf", "txt", "cbz", "cbr", "zip",
        "mobi", "azw", "azw3", "md", "markdown",
        "docx", "odt", "html", "htm", "fb2"
    )

    data class ScanReport(
        val scannedFiles: Int,
        val importedCount: Int,
        val duplicateCount: Int,
        val folderPath: String
    )

    fun defaultCandidateFolders(): List<File> {
        val ext = try { Environment.getExternalStorageDirectory() } catch (_: Throwable) { null }
        val candidates = mutableListOf<File>()
        if (ext != null) {
            for (name in listOf("Books", "eBooks", "Download", "Documents")) {
                val dir = File(ext, name)
                if (dir.exists() && dir.isDirectory && dir.canRead()) {
                    candidates.add(dir)
                }
            }
        }
        return candidates
    }

    fun collectBookFiles(rootDir: File, maxDepth: Int = 2, maxFiles: Int = 500): List<File> {
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
        val out = mutableListOf<File>()
        fun walk(dir: File, depth: Int) {
            if (depth > maxDepth || out.size >= maxFiles) return
            val children = try { dir.listFiles() } catch (_: Throwable) { null } ?: return
            for (f in children) {
                if (out.size >= maxFiles) break
                if (f.name.startsWith(".")) continue
                if (f.isDirectory) {
                    walk(f, depth + 1)
                } else if (f.isFile && f.length() > 0L) {
                    val ext = f.extension.lowercase()
                    if (ext in SUPPORTED_EXTENSIONS || f.name.lowercase().endsWith(".fb2.zip")) {
                        out.add(f)
                    }
                }
            }
        }
        walk(rootDir, 0)
        return out
    }

    suspend fun scanAndImport(
        context: Context,
        db: AppDatabase,
        covers: CoverCache,
        folderPath: String,
        onProgress: (Int) -> Unit = {}
    ): ScanReport = withContext(Dispatchers.IO) {
        val dir = File(folderPath)
        val files = collectBookFiles(dir)
        if (files.isEmpty()) {
            return@withContext ScanReport(0, 0, 0, folderPath)
        }
        val importer = FileImportManager(context, db, covers)
        val uris = files.map { Uri.fromFile(it) }
        val report = importer.importUrisWithReport(uris, onProgress)
        ScanReport(
            scannedFiles = files.size,
            importedCount = report.importedCount,
            duplicateCount = report.duplicateTitles.size,
            folderPath = folderPath
        )
    }
}
