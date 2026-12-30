package com.folotoy.passportrecorder.storage

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.folotoy.passportrecorder.audio.StreamingWavWriter
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RecordingItem(
    val id: String,
    val displayName: String,
    val uri: Uri,
    val sizeBytes: Long,
    val durationMs: Long,
    val dateAddedSeconds: Long
)

data class ExportedRecording(
    val displayName: String,
    val uri: Uri,
    val sizeBytes: Long
)

/**
 * Manages staging `.wav` files during live BLE streaming and exporting finalized
 * recordings directly into Android's public `Recordings/AIPassport/` directory
 * via [MediaStore.Audio.Media] (API 29+) with a legacy fallback for API 26–28.
 */
class RecordingsRepository(private val context: Context) {

    fun createStagingFile(sessionId: Int, timestampMs: Long = System.currentTimeMillis()): File {
        val dir = File(context.cacheDir, "staging").apply { mkdirs() }
        val fileName = formatRecordingFileName(timestampMs, sessionId)
        return File(dir, fileName)
    }

    fun formatRecordingFileName(timestampMs: Long = System.currentTimeMillis(), sessionId: Int? = null): String {
        val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val base = fmt.format(Date(timestampMs))
        return if (sessionId != null && sessionId > 0) {
            "${base}.wav"
        } else {
            "${base}.wav"
        }
    }

    /**
     * Copies a finalized local `.wav` file into public `Recordings/AIPassport/` and
     * deletes the temporary staging file upon success.
     */
    @Throws(IOException::class)
    fun exportToPublicRecordings(
        stagingFile: File,
        displayName: String = stagingFile.name,
        durationMs: Long = 0L
    ): ExportedRecording {
        if (!stagingFile.exists()) {
            throw IOException("Staging file does not exist: ${stagingFile.absolutePath}")
        }

        val exported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { exportViaMediaStore(stagingFile, displayName, durationMs) }
                .getOrElse { exportToAppStorage(stagingFile, displayName) }
        } else {
            exportLegacy(stagingFile, displayName)
        }

        runCatching { stagingFile.delete() }
        return exported
    }

    private fun exportViaMediaStore(
        stagingFile: File,
        displayName: String,
        durationMs: Long
    ): ExportedRecording {
        val resolver = context.contentResolver
        val recordingsDir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "${Environment.DIRECTORY_RECORDINGS}/$SUBFOLDER_NAME"
        } else {
            "Recordings/$SUBFOLDER_NAME"
        }

        val uri = insertMediaStoreAudio(resolver, displayName, recordingsDir, durationMs)
            ?: insertMediaStoreAudio(
                resolver,
                displayName,
                "${Environment.DIRECTORY_MUSIC}/$SUBFOLDER_NAME",
                durationMs
            )
            ?: throw IOException("Failed to create MediaStore entry for $displayName")

        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                FileInputStream(stagingFile).use { input ->
                    input.copyTo(output, bufferSize = 16 * 1024)
                }
                output.flush()
            } ?: throw IOException("Unable to open MediaStore output stream for $uri")

            val completeValues = ContentValues().apply {
                put(MediaStore.Audio.Media.IS_PENDING, 0)
            }
            resolver.update(uri, completeValues, null, null)

            return ExportedRecording(
                displayName = displayName,
                uri = uri,
                sizeBytes = stagingFile.length()
            )
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw if (e is IOException) e else IOException("Failed to export recording", e)
        }
    }

    private fun insertMediaStoreAudio(
        resolver: android.content.ContentResolver,
        displayName: String,
        relativePath: String,
        durationMs: Long
    ): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
            put(MediaStore.Audio.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
            if (durationMs > 0L) {
                put(MediaStore.Audio.Media.DURATION, durationMs)
            }
        }
        return runCatching {
            resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun exportLegacy(stagingFile: File, displayName: String): ExportedRecording {
        val publicDir = File(
            Environment.getExternalStorageDirectory(),
            "Recordings/$SUBFOLDER_NAME"
        )
        val targetDir = if ((publicDir.isDirectory || publicDir.mkdirs()) && publicDir.canWrite()) {
            publicDir
        } else {
            File(context.getExternalFilesDir(null) ?: context.filesDir, "Recordings/$SUBFOLDER_NAME")
                .apply { mkdirs() }
        }

        val targetFile = File(targetDir, displayName)
        stagingFile.copyTo(targetFile, overwrite = true)

        MediaScannerConnection.scanFile(
            context,
            arrayOf(targetFile.absolutePath),
            arrayOf("audio/wav"),
            null
        )

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            targetFile
        )
        return ExportedRecording(
            displayName = targetFile.name,
            uri = uri,
            sizeBytes = targetFile.length()
        )
    }

    private fun exportToAppStorage(stagingFile: File, displayName: String): ExportedRecording {
        val targetDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir,
            SUBFOLDER_NAME
        ).apply { mkdirs() }
        val targetFile = File(targetDir, displayName)
        stagingFile.copyTo(targetFile, overwrite = true)

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            targetFile
        )
        return ExportedRecording(
            displayName = targetFile.name,
            uri = uri,
            sizeBytes = targetFile.length()
        )
    }

    /**
     * Lists recent `.wav` recordings stored in `Recordings/AIPassport/` (plus any
     * app-storage fallback copies), newest first.
     */
    fun listRecordings(limit: Int = 50): List<RecordingItem> {
        val mediaItems = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            queryMediaStoreRecordings(limit)
        } else {
            emptyList()
        }
        val localItems = listLegacyRecordings(limit)
        val merged = LinkedHashMap<String, RecordingItem>()
        for (item in mediaItems) {
            merged[item.displayName] = item
        }
        for (item in localItems) {
            merged.putIfAbsent(item.displayName, item)
        }
        return merged.values
            .sortedByDescending { it.dateAddedSeconds }
            .take(limit)
    }

    private fun queryMediaStoreRecordings(limit: Int): List<RecordingItem> {
        val items = mutableListOf<RecordingItem>()
        val resolver = context.contentResolver

        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.RELATIVE_PATH
        )

        val selection = "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Audio.Media.IS_PENDING} = 0"
        val selectionArgs = arrayOf("%$SUBFOLDER_NAME%")
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        runCatching {
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)

                while (cursor.moveToNext() && items.size < limit) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: continue
                    if (!name.endsWith(".wav", ignoreCase = true)) continue
                    val size = cursor.getLong(sizeCol)
                    val reportedDuration = cursor.getLong(durCol)
                    val durationMs = if (reportedDuration > 0L) {
                        reportedDuration
                    } else {
                        estimateWavDurationMs(size)
                    }
                    val dateAdded = cursor.getLong(dateCol)
                    val contentUri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                    items.add(
                        RecordingItem(
                            id = id.toString(),
                            displayName = name,
                            uri = contentUri,
                            sizeBytes = size,
                            durationMs = durationMs,
                            dateAddedSeconds = dateAdded
                        )
                    )
                }
            }
        }
        return items
    }

    @Suppress("DEPRECATION")
    private fun listLegacyRecordings(limit: Int): List<RecordingItem> {
        val dirs = listOfNotNull(
            File(Environment.getExternalStorageDirectory(), "Recordings/$SUBFOLDER_NAME"),
            File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir, SUBFOLDER_NAME),
            File(context.getExternalFilesDir(null) ?: context.filesDir, "Recordings/$SUBFOLDER_NAME")
        ).distinctBy { it.absolutePath }

        return dirs
            .flatMap { dir ->
                dir.listFiles { f -> f.isFile && f.name.endsWith(".wav", ignoreCase = true) }
                    ?.toList()
                    .orEmpty()
            }
            .sortedByDescending { it.lastModified() }
            .take(limit)
            .map { file ->
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file
                )
                RecordingItem(
                    id = file.absolutePath,
                    displayName = file.name,
                    uri = uri,
                    sizeBytes = file.length(),
                    durationMs = estimateWavDurationMs(file.length()),
                    dateAddedSeconds = file.lastModified() / 1000L
                )
            }
    }

    private fun estimateWavDurationMs(fileSizeBytes: Long): Long {
        val pcmBytes = (fileSizeBytes - StreamingWavWriter.WAV_HEADER_BYTES).coerceAtLeast(0L)
        return (pcmBytes / StreamingWavWriter.BYTES_PER_SAMPLE) * 1000L / 16_000L
    }

    companion object {
        const val SUBFOLDER_NAME: String = "AIPassport"
        const val PUBLIC_DISPLAY_PATH: String = "Recordings/$SUBFOLDER_NAME"
    }
}
