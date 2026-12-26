package com.aether.reader.data

import android.content.Context
import android.os.Environment
import com.aether.reader.features.sync.GoogleDriveSyncHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Unified Configuration & User Data Backup / Restore Manager.
 * Delegates JSON serialization and lossless 3-Way Merge to [GoogleDriveSyncHelper] so
 * local Documents backups and Google Drive sync files share the exact same v2 lossless schema
 * (preferences, reading progress, highlights, completed books, daily stats, goals, shelves & tags)
 * with 100% backward compatibility for v1 backup files.
 */
class BackupRestoreManager(
    private val context: Context,
    private val db: AppDatabase,
    private val prefs: Prefs
) {
    suspend fun createBackup(): File = withContext(Dispatchers.IO) {
        val jsonContent = GoogleDriveSyncHelper.buildSyncJson(db, prefs)
        val dateStr = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
        val fileName = "AetherSAGA_Backup_$dateStr.json"
        val publicDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "AetherSAGA")
        try {
            publicDir.mkdirs()
            File(publicDir, fileName).also { it.writeText(jsonContent, Charsets.UTF_8) }
        } catch (_: Throwable) {
            val appDocs = File(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir, "AetherSAGA")
            appDocs.mkdirs()
            File(appDocs, fileName).also { it.writeText(jsonContent, Charsets.UTF_8) }
        }
    }

    suspend fun restoreBackup(jsonFile: File): Boolean = withContext(Dispatchers.IO) {
        try {
            if (!jsonFile.exists() || jsonFile.length() > 15L * 1024L * 1024L) return@withContext false
            val raw = jsonFile.readText(Charsets.UTF_8)
            GoogleDriveSyncHelper.mergeSyncJson(raw, db, prefs, restorePreferences = true)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
