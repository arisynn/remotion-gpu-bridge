package com.remotion.gpubridge.storage

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class PublishedOutput(
    val displayPath: String,
    val contentUri: String?,
    val bytesWritten: Long = 0L
)

/**
 * Publishes rendered MP4 files from private cache storage into the user-visible
 * Download/Remotion_Renders/ directory using Scoped Storage MediaStore on API 29–35
 * (requiring zero storage permissions) with a legacy fallback on API 26–28.
 */
object RenderOutputPublisher {

    private const val TAG = "RenderOutputPublisher"
    const val SUBDIR_NAME = "Remotion_Renders"

    fun publish(
        context: Context,
        sourceFile: File,
        desiredFilename: String
    ): PublishedOutput {
        require(sourceFile.exists() && sourceFile.length() > 0L) {
            "Source render file is missing or empty: ${sourceFile.absolutePath}"
        }

        val safeName = sanitizeFilename(desiredFilename)
        val fileSize = sourceFile.length()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            publishViaMediaStore(context, sourceFile, safeName, fileSize)
        } else {
            publishLegacy(context, sourceFile, safeName, fileSize)
        }
    }

    /**
     * Scans an existing MP4 file already located in shared storage (`/storage/emulated/0/...`)
     * into Android MediaStore / Gallery without copying or duplicating the file.
     * Returns `null` if the file is outside shared storage or could not be indexed.
     */
    fun scanExistingSharedFile(
        context: Context,
        rawFilePath: String,
        preferredDisplayName: String? = null,
        timeoutMs: Long = 5_000L
    ): PublishedOutput? {
        val normalizedPath = normalizeSharedStoragePath(rawFilePath) ?: return null
        val file = File(normalizedPath)
        val bytes = try {
            if (file.exists() && file.isFile) file.length() else 0L
        } catch (_: Throwable) {
            0L
        }

        val latch = CountDownLatch(1)
        val scannedUri = AtomicReference<Uri?>(null)
        try {
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(normalizedPath),
                arrayOf("video/mp4")
            ) { _, uri ->
                scannedUri.set(uri)
                latch.countDown()
            }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            Log.w(TAG, "MediaScannerConnection.scanFile failed for $normalizedPath: ${t.message}")
            return null
        }

        val uri = scannedUri.get() ?: return null

        // Verify that this APK's UID actually has Scoped Storage read access to the scanned URI.
        // If Termux created the file on Android 11–16, MediaScanner indexes it under Termux's UID
        // and our APK will get SecurityException when previewing or sharing it unless we fall back to upload.
        val canReadDirectly = try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                stream.read() >= -1
            } == true
        } catch (t: Throwable) {
            Log.w(TAG, "Scanned URI $uri is not readable by APK under Scoped Storage (${t.message}); requesting binary upload fallback")
            false
        }
        if (!canReadDirectly) {
            return null
        }

        val displayPath = toFriendlyDisplayPath(normalizedPath, preferredDisplayName)
        Log.i(TAG, "Indexed & verified readable MP4 via MediaScanner: $displayPath -> $uri")
        return PublishedOutput(
            displayPath = displayPath,
            contentUri = uri.toString(),
            bytesWritten = bytes
        )
    }

    internal fun normalizeSharedStoragePath(rawPath: String?): String? {
        if (rawPath.isNullOrBlank()) return null
        val trimmed = rawPath.trim()
        val normalized = when {
            trimmed.startsWith("/sdcard/") -> "/storage/emulated/0/${trimmed.removePrefix("/sdcard/")}"
            trimmed.startsWith("/storage/emulated/0/") -> trimmed
            else -> return null
        }
        if (normalized.contains("..")) return null
        return normalized
    }

    internal fun toFriendlyDisplayPath(sharedPath: String, preferredName: String? = null): String {
        val marker = "/storage/emulated/0/"
        if (sharedPath.startsWith(marker)) {
            return sharedPath.removePrefix(marker)
        }
        val name = preferredName?.takeIf { it.isNotBlank() } ?: sharedPath.substringAfterLast('/')
        return "${Environment.DIRECTORY_DOWNLOADS}/$SUBDIR_NAME/$name"
    }

    fun sanitizeFilename(raw: String): String {
        val base = raw
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_')
            .ifBlank { "remotion_gpu_render_${System.currentTimeMillis()}.mp4" }

        return if (base.lowercase().endsWith(".mp4")) base else "$base.mp4"
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun publishViaMediaStore(
        context: Context,
        sourceFile: File,
        safeName: String,
        fileSize: Long
    ): PublishedOutput {
        val resolver = context.contentResolver
        val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$SUBDIR_NAME"

        // Remove any previous MediaStore entry owned by this app with the exact same name
        // to avoid creating "(1).mp4" duplicates on re-renders.
        try {
            resolver.delete(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND (${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?)",
                arrayOf(safeName, relativePath, "$relativePath/")
            )
        } catch (_: Throwable) {
            // Non-fatal if another app owns an entry with this name
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = try {
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        } catch (t: Throwable) {
            Log.e(TAG, "MediaStore.Downloads insert failed, falling back to cache path", t)
            null
        } ?: return PublishedOutput(
            displayPath = sourceFile.absolutePath,
            contentUri = null,
            bytesWritten = fileSize
        )

        return try {
            val outStream = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("ContentResolver.openOutputStream returned null for $uri")
            outStream.use { output ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }

            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)

            // Trigger MediaScanner on the public file path so OEM Gallery apps (Xiaomi HyperOS, Google Photos)
            // immediately index the MP4 under MediaStore.Video as well as Downloads.
            val publicFilePath = "/storage/emulated/0/$relativePath/$safeName"
            val videoUriRef = AtomicReference<Uri?>(null)
            try {
                val scanLatch = CountDownLatch(1)
                MediaScannerConnection.scanFile(
                    context.applicationContext,
                    arrayOf(publicFilePath),
                    arrayOf("video/mp4")
                ) { _, scannedVideoUri ->
                    videoUriRef.set(scannedVideoUri)
                    scanLatch.countDown()
                }
                scanLatch.await(1_500L, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
                // Non-fatal
            }

            val finalUri = videoUriRef.get() ?: uri
            Log.i(TAG, "Published MP4 to MediaStore: $relativePath/$safeName ($fileSize bytes) uri=$finalUri")
            PublishedOutput(
                displayPath = "$relativePath/$safeName",
                contentUri = finalUri.toString(),
                bytesWritten = fileSize
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Failed streaming MP4 into MediaStore URI $uri", t)
            try {
                resolver.delete(uri, null, null)
            } catch (_: Throwable) {
                // Ignore cleanup failure
            }
            PublishedOutput(
                displayPath = sourceFile.absolutePath,
                contentUri = null,
                bytesWritten = fileSize
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun publishLegacy(
        context: Context,
        sourceFile: File,
        safeName: String,
        fileSize: Long
    ): PublishedOutput {
        val publicDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            SUBDIR_NAME
        )

        val destFile = try {
            if (!publicDir.exists()) publicDir.mkdirs()
            val candidate = uniqueFile(publicDir, safeName)
            sourceFile.copyTo(candidate, overwrite = true)
            candidate
        } catch (t: Throwable) {
            Log.w(TAG, "Public Downloads write failed on API ${Build.VERSION.SDK_INT}, trying app external dir", t)
            val fallbackDir = File(
                context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir,
                SUBDIR_NAME
            )
            fallbackDir.mkdirs()
            val fallbackFile = uniqueFile(fallbackDir, safeName)
            try {
                sourceFile.copyTo(fallbackFile, overwrite = true)
                fallbackFile
            } catch (copyErr: Throwable) {
                Log.e(TAG, "Fallback copy failed, keeping cache path", copyErr)
                return PublishedOutput(
                    displayPath = sourceFile.absolutePath,
                    contentUri = null,
                    bytesWritten = fileSize
                )
            }
        }

        try {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(destFile.absolutePath),
                arrayOf("video/mp4"),
                null
            )
        } catch (_: Throwable) {
            // Ignore scanner failures
        }

        val displayPath = if (destFile.absolutePath.contains("${Environment.DIRECTORY_DOWNLOADS}/$SUBDIR_NAME")) {
            "${Environment.DIRECTORY_DOWNLOADS}/$SUBDIR_NAME/${destFile.name}"
        } else {
            destFile.absolutePath
        }

        Log.i(TAG, "Published legacy MP4: $displayPath ($fileSize bytes)")
        return PublishedOutput(
            displayPath = displayPath,
            contentUri = null,
            bytesWritten = fileSize
        )
    }

    private fun uniqueFile(dir: File, filename: String): File {
        val initial = File(dir, filename)
        if (!initial.exists()) return initial
        val stem = filename.removeSuffix(".mp4")
        var idx = 1
        while (idx < 10_000) {
            val next = File(dir, "${stem}_$idx.mp4")
            if (!next.exists()) return next
            idx++
        }
        return File(dir, "${stem}_${System.currentTimeMillis()}.mp4")
    }
}
