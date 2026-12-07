package ph.nursesph.voiceover

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException

data class Recording(
    val uri: Uri,
    val name: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val dateAddedSec: Long
)

/**
 * Saves finished takes into a public folder on the phone/tablet:
 *   Android 12+   ->  Recordings/NursesPH Voice Over
 *   Android 10-11 ->  Music/NursesPH Voice Over
 * The folder is visible in the Files app, and Google Drive's "Upload" picker can reach it.
 */
object RecordingStore {
    const val FOLDER = "NursesPH Voice Over"
    private const val EXT = ".m4a"

    private fun baseDir(): String =
        if (Build.VERSION.SDK_INT >= 31) Environment.DIRECTORY_RECORDINGS else Environment.DIRECTORY_MUSIC

    fun relativePath(): String = baseDir() + "/" + FOLDER + "/"

    fun displayPath(): String = "Internal storage › " + baseDir() + " › " + FOLDER

    private fun collection(): Uri =
        MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    fun cleanName(raw: String): String {
        var n = raw.trim()
        if (n.lowercase().endsWith(EXT)) n = n.dropLast(EXT.length).trim()
        n = n.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), " ").replace(Regex("\\s+"), " ").trim()
        if (n.length > 80) n = n.take(80).trim()
        return n
    }

    fun list(ctx: Context): List<Recording> {
        val out = ArrayList<Recording>()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DURATION,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED
        )
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=?"
        val args = arrayOf(relativePath())
        val order = "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        ctx.contentResolver.query(collection(), projection, selection, args, order)?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val durCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DURATION)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            while (c.moveToNext()) {
                val uri = ContentUris.withAppendedId(collection(), c.getLong(idCol))
                var name = c.getString(nameCol) ?: "Recording"
                if (name.lowercase().endsWith(EXT)) name = name.dropLast(EXT.length)
                var dur = c.getLong(durCol)
                if (dur <= 0) dur = uriDurationMs(ctx, uri)
                out.add(Recording(uri, name, dur, c.getLong(sizeCol), c.getLong(dateCol)))
            }
        }
        return out
    }

    /** Copies a finished take into the public folder as one full .m4a file. */
    fun save(ctx: Context, src: File, rawName: String): Uri {
        val name = cleanName(rawName).ifEmpty { "Voice Over" }
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name + EXT)
            put(MediaStore.MediaColumns.TITLE, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath())
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection(), values) ?: throw IOException("Could not create the file")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("Could not open the file")
            out.use { o -> src.inputStream().use { it.copyTo(o, 64 * 1024) } }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        return uri
    }

    /** May throw SecurityException if the file was made by an older install; caller asks consent. */
    fun rename(ctx: Context, uri: Uri, rawName: String) {
        val name = cleanName(rawName)
        if (name.isEmpty()) return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name + EXT)
            put(MediaStore.MediaColumns.TITLE, name)
        }
        ctx.contentResolver.update(uri, values, null, null)
    }

    /** May throw SecurityException if the file was made by an older install; caller asks consent. */
    fun delete(ctx: Context, uri: Uri) {
        ctx.contentResolver.delete(uri, null, null)
    }

    fun fileDurationMs(file: File): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            runCatching { r.release() }
        }
    }

    private fun uriDurationMs(ctx: Context, uri: Uri): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            runCatching { r.release() }
        }
    }
}
