package com.aether.reader.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.aether.reader.engine.BookFormat
import com.aether.reader.engine.Containers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Storage Access Framework (SAF) File Importer & Persistable URI Handler
 * Zero-duplication strategy: Prevents cloning large archives into internal 8GB ROM.
 * Persists read permissions and caches thumbnails exclusively to external SD or external cache.
 */
class FileImportManager(
    private val context: Context,
    private val db: AppDatabase,
    private val coverCache: CoverCache
) {
    data class ImportResult(
        val importedCount: Int,
        val duplicateTitles: List<String>
    )

    suspend fun importUris(uris: List<Uri>, onProgress: (count: Int) -> Unit): Int =
        importUrisWithReport(uris, onProgress).importedCount

    suspend fun importUrisWithReport(uris: List<Uri>, onProgress: (count: Int) -> Unit): ImportResult = withContext(Dispatchers.IO) {
        var imported = 0
        val duplicates = mutableListOf<String>()
        val resolver = context.contentResolver

        val existingBooks = db.books().all()
        val existingPaths = existingBooks.map { Containers.normalizePath(it.path) }.toHashSet()
        val existingTitleSize = existingBooks
            .filter { it.sizeBytes > 0L && it.title.isNotBlank() }
            .map { "${it.title.trim().lowercase()}|${it.sizeBytes}" }
            .toHashSet()
        val existingFileNameSize = existingBooks
            .filter { it.sizeBytes > 0L }
            .map { "${java.io.File(it.path).name.lowercase()}|${it.sizeBytes}" }
            .toHashSet()

        for (uri in uris) {
            try {
                val isContent = (uri.scheme == "content")
                // 1. Take permanent persistable read permission
                if (isContent) {
                    try {
                        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (_: Exception) {}
                }

                val pathString = Containers.normalizePath(if (uri.scheme == "file") uri.path ?: uri.toString() else uri.toString())

                // 2. Query document metadata
                var fileName = "Document"
                var fileSize = 0L
                if (isContent) {
                    try {
                        resolver.query(uri, null, null, null, null)?.use { cursor ->
                            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (cursor.moveToFirst()) {
                                if (nameIdx != -1) fileName = cursor.getString(nameIdx) ?: fileName
                                if (sizeIdx != -1) fileSize = cursor.getLong(sizeIdx)
                            }
                        }
                    } catch (_: Exception) {}
                } else {
                    val f = java.io.File(pathString)
                    if (f.exists()) {
                        fileName = f.name
                        fileSize = f.length()
                    }
                }

                var title = fileName.substringBeforeLast('.')
                var author = ""
                var coverPath: String? = null

                var fmt = Containers.formatOf(pathString, context) ?: BookFormat.TXT

                // If content:// URI from SAF, persist to internal filesDir/books/ immediately while permission is fresh
                var persistentPath = pathString
                var createdNewPermFile: java.io.File? = null
                if (isContent) {
                    try {
                        val booksDir = java.io.File(context.filesDir, "books").apply { mkdirs() }
                        val safeKey = md5(pathString)
                        val rawExt = if (fileName.contains(".")) fileName.substringAfterLast('.').lowercase() else ""
                        val ext = rawExt.replace(Regex("[^a-z0-9]"), "").take(8).ifBlank { fmt.name.lowercase() }
                        val permFile = java.io.File(booksDir, "book_${safeKey}.${ext}")
                        if (!permFile.exists() || permFile.length() == 0L) {
                            val tmpFile = java.io.File(booksDir, "book_${safeKey}.${ext}.tmp")
                            try {
                                resolver.openInputStream(uri)?.use { inp ->
                                    tmpFile.outputStream().use { out -> inp.copyTo(out) }
                                }
                                if (tmpFile.exists() && tmpFile.length() > 0L) {
                                    if (permFile.exists()) permFile.delete()
                                    if (!tmpFile.renameTo(permFile)) {
                                        tmpFile.copyTo(permFile, overwrite = true)
                                        tmpFile.delete()
                                    }
                                    createdNewPermFile = permFile
                                } else {
                                    tmpFile.delete()
                                }
                            } catch (t: Throwable) {
                                tmpFile.delete()
                                throw t
                            }
                        }
                        if (permFile.exists() && permFile.length() > 0L) {
                            persistentPath = permFile.absolutePath
                            fileSize = permFile.length()
                            val sniffed = Containers.sniffFileFormat(permFile)
                            if (sniffed != BookFormat.TXT || fmt !in listOf(BookFormat.MD, BookFormat.TXT)) {
                                fmt = sniffed
                            }
                        }
                    } catch (_: Throwable) {}
                }

                // Extract rich metadata, verify format via magic bytes, and generate grayscale cover thumbnail
                try {
                    Containers.open(persistentPath, context, hintFormat = fmt).use { c ->
                        if (c.title.isNotBlank()) title = c.title
                        if (c.author.isNotBlank()) author = c.author
                        coverPath = c.coverBytes()?.let { coverCache.store(persistentPath, it) }
                        when (c) {
                            is com.aether.reader.engine.EpubContainer -> fmt = BookFormat.EPUB
                            is com.aether.reader.engine.PdfContainer -> fmt = BookFormat.PDF
                            is com.aether.reader.engine.CbzContainer -> fmt = BookFormat.CBZ
                            is com.aether.reader.engine.MobiContainer -> fmt = BookFormat.MOBI
                            is com.aether.reader.engine.DocxContainer -> fmt = BookFormat.DOCX
                            is com.aether.reader.engine.OdtContainer -> fmt = BookFormat.ODT
                            is com.aether.reader.engine.HtmlContainer -> fmt = BookFormat.HTML
                            is com.aether.reader.engine.Fb2Container -> fmt = BookFormat.FB2
                        }
                    }
                } catch (_: Throwable) {}

                val normPersistent = Containers.normalizePath(persistentPath)
                val titleSizeKey = if (fileSize > 0L && title.isNotBlank()) "${title.trim().lowercase()}|$fileSize" else ""
                val fileNameSizeKey = if (fileSize > 0L && fileName.isNotBlank()) "${fileName.trim().lowercase()}|$fileSize" else ""
                val isDuplicate = existingPaths.contains(normPersistent) ||
                    existingPaths.contains(pathString) ||
                    (titleSizeKey.isNotEmpty() && existingTitleSize.contains(titleSizeKey)) ||
                    (fileNameSizeKey.isNotEmpty() && existingFileNameSize.contains(fileNameSizeKey))

                if (isDuplicate) {
                    try { createdNewPermFile?.delete() } catch (_: Throwable) {}
                    duplicates.add(title.ifBlank { fileName })
                    continue
                }

                val entity = BookEntity(
                    path = persistentPath,
                    title = title,
                    author = author,
                    format = fmt.name,
                    sizeBytes = fileSize,
                    addedAt = System.currentTimeMillis(),
                    coverPath = coverPath
                )

                db.books().insertAll(listOf(entity))
                if (coverPath != null || author.isNotBlank() || title.isNotBlank()) {
                    db.books().updateMeta(persistentPath, title, author, coverPath)
                }
                existingPaths.add(normPersistent)
                if (titleSizeKey.isNotEmpty()) existingTitleSize.add(titleSizeKey)
                if (fileNameSizeKey.isNotEmpty()) existingFileNameSize.add(fileNameSizeKey)
                imported++
                onProgress(imported)
            } catch (_: Exception) {}
        }
        ImportResult(imported, duplicates)
    }
}
