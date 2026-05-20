package com.example.voicecamera

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.InputStream

/**
 * Photos/videos in DCIM/VoiceCamera. On Android 10+ they are indexed in MediaStore; direct
 * [File.listFiles] on the public path often returns empty even though Gallery shows files.
 */
data class RemoteMediaFile(
    val displayName: String,
    val file: File?,
    val contentUri: Uri?,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
)

object VoiceCameraMedia {
    private const val TAG = "VoiceCameraMedia"

    fun dcimVoiceCameraDir(): File =
        File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
            "VoiceCamera",
        )

    /** Newest first. Merges MediaStore (Q+) with any readable files on disk. */
    fun list(context: Context, rootDir: File = dcimVoiceCameraDir()): List<RemoteMediaFile> {
        val byName = LinkedHashMap<String, RemoteMediaFile>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            for (item in queryMediaStore(context)) {
                byName[item.displayName] = item
            }
        }
        for (item in listFromFilesystem(rootDir)) {
            byName.putIfAbsent(item.displayName, item)
        }
        return byName.values.sortedByDescending { it.lastModifiedMs }
    }

    fun openInputStream(context: Context, item: RemoteMediaFile): InputStream? {
        item.file?.takeIf { it.isFile && it.canRead() }?.let {
            return try {
                it.inputStream()
            } catch (e: Exception) {
                Log.w(TAG, "file open failed: ${it.absolutePath}", e)
                null
            }
        }
        val uri = item.contentUri ?: return null
        return try {
            context.contentResolver.openInputStream(uri)
        } catch (e: Exception) {
            Log.w(TAG, "uri open failed: $uri", e)
            null
        }
    }

    fun contentLength(item: RemoteMediaFile): Long {
        if (item.sizeBytes > 0L) return item.sizeBytes
        item.file?.takeIf { it.isFile }?.let { return it.length() }
        return 0L
    }

    fun delete(context: Context, item: RemoteMediaFile): Boolean {
        var ok = false
        item.contentUri?.let { uri ->
            try {
                if (context.contentResolver.delete(uri, null, null) > 0) ok = true
            } catch (e: Exception) {
                Log.w(TAG, "MediaStore delete failed: $uri", e)
            }
        }
        item.file?.let { f ->
            try {
                if (f.exists() && f.delete()) ok = true
            } catch (e: Exception) {
                Log.w(TAG, "file delete failed: ${f.absolutePath}", e)
            }
        }
        return ok
    }

    private fun listFromFilesystem(rootDir: File): List<RemoteMediaFile> {
        if (!rootDir.isDirectory) return emptyList()
        return rootDir.listFiles()?.filter { it.isFile }?.map { f ->
            RemoteMediaFile(
                displayName = f.name,
                file = f,
                contentUri = null,
                sizeBytes = f.length(),
                lastModifiedMs = f.lastModified(),
            )
        } ?: emptyList()
    }

    private fun queryMediaStore(context: Context): List<RemoteMediaFile> {
        val out = mutableListOf<RemoteMediaFile>()
        // LIKE covers DCIM/VoiceCamera and DCIM/VoiceCamera/ (and minor OEM variants).
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("${Environment.DIRECTORY_DCIM}/VoiceCamera%")
        val sort = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            queryCollection(
                context,
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                selection,
                args,
                sort,
                out,
            )
            queryCollection(
                context,
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                selection,
                args,
                sort,
                out,
            )
        }
        return out
    }

    private fun queryCollection(
        context: Context,
        collection: Uri,
        selection: String,
        selectionArgs: Array<String>,
        sortOrder: String,
        out: MutableList<RemoteMediaFile>,
    ) {
        val projection =
            buildList {
                add(MediaStore.MediaColumns._ID)
                add(MediaStore.MediaColumns.DISPLAY_NAME)
                add(MediaStore.MediaColumns.SIZE)
                add(MediaStore.MediaColumns.DATE_MODIFIED)
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    @Suppress("DEPRECATION")
                    add(MediaStore.MediaColumns.DATA)
                }
            }.toTypedArray()

        try {
            context.contentResolver.query(collection, projection, selection, selectionArgs, sortOrder)
                ?.use { c ->
                    val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    val modCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                    @Suppress("DEPRECATION")
                    val dataCol =
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                            c.getColumnIndex(MediaStore.MediaColumns.DATA)
                        } else {
                            -1
                        }
                    while (c.moveToNext()) {
                        val id = c.getLong(idCol)
                        val name = c.getString(nameCol) ?: continue
                        val size = c.getLong(sizeCol).coerceAtLeast(0L)
                        val modifiedSec = c.getLong(modCol)
                        val modifiedMs =
                            if (modifiedSec > 1_000_000_000_000L) modifiedSec else modifiedSec * 1000L
                        var file: File? = null
                        if (dataCol >= 0) {
                            val path = c.getString(dataCol)
                            if (!path.isNullOrBlank()) {
                                val f = File(path)
                                if (f.isFile) file = f
                            }
                        }
                        val uri = ContentUris.withAppendedId(collection, id)
                        out.add(
                            RemoteMediaFile(
                                displayName = name,
                                file = file,
                                contentUri = uri,
                                sizeBytes = size,
                                lastModifiedMs = modifiedMs,
                            ),
                        )
                    }
                }
        } catch (e: Exception) {
            Log.e(TAG, "MediaStore query failed for $collection", e)
        }
    }
}
