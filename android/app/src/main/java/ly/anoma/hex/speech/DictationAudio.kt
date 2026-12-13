package ly.anoma.hex.speech

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Encodes a recorded dictation as a 16 kHz mono 16-bit WAV and either commits it straight to an
 * editor that explicitly accepts audio MIME types, or saves it into Android's public Downloads
 * collection (`MediaStore.Downloads`) so it appears immediately at the top of Android's native
 * file picker (Recent, Downloads, and Audio) while also copying its URI and offering Share. */
internal object DictationAudio {
    const val MIME_WAV = "audio/wav"
    private const val DIR_NAME = "audio-out"
    private const val FILE_PREFIX = "hex-dictation-"
    private const val MAX_CACHED_FILES = 3
    private const val MAX_DOWNLOAD_FILES = 10

    sealed class Result {
        data class Committed(val uri: Uri) : Result()
        data class Sent(val uri: Uri) : Result()
        data class Saved(val uri: Uri, val displayName: String) : Result()
        data class Copied(val uri: Uri) : Result()
        object Failed : Result()
    }

    /** Encodes [count] mono 16-bit PCM samples at [rate] Hz into a standard 44-byte-header RIFF/WAVE. */
    fun encodeWav(pcm: ShortArray, count: Int, rate: Int = 16_000): ByteArray {
        val samples = count.coerceIn(0, pcm.size)
        val dataBytes = samples * 2
        val totalSize = 44 + dataBytes
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
        buf.putInt(36 + dataBytes)
        buf.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
        buf.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
        buf.putInt(16)             // PCM chunk size
        buf.putShort(1)            // AudioFormat = PCM
        buf.putShort(1)            // NumChannels = Mono
        buf.putInt(rate)           // SampleRate
        buf.putInt(rate * 2)       // ByteRate = SampleRate * NumChannels * BitsPerSample/8
        buf.putShort(2)            // BlockAlign
        buf.putShort(16)           // BitsPerSample
        buf.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
        buf.putInt(dataBytes)
        for (i in 0 until samples) buf.putShort(pcm[i])
        return buf.array()
    }

    /** Human-readable chronological filename shown in Android's native file picker. */
    fun clipFileName(nowMs: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMs))
        return "$FILE_PREFIX$stamp.wav"
    }

    /** Saves [wav] into Android's public `Downloads` (`MediaStore.Downloads`) with `IS_PENDING` so
     * Android indexes it immediately for Recent, Downloads, and Audio in the native file picker.
     * Requires zero runtime permissions on Android 12+ (`minSdk = 31`). */
    fun saveToDownloads(context: Context, wav: ByteArray, fileName: String = clipFileName()): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, MIME_WAV)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                out.write(wav)
                out.flush()
            } ?: throw IllegalStateException("Could not open MediaStore output stream")
            val ready = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, ready, null, null)
            pruneDownloads(context, keepUri = uri)
            uri
        } catch (_: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    /** Streams an on-disk WAV [sourceFile] into Android's public `Downloads` (`MediaStore.Downloads`)
     * without loading the full recording into RAM. */
    fun saveFileToDownloads(context: Context, sourceFile: File, fileName: String = clipFileName()): Uri? {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) return null
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, MIME_WAV)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
                out.flush()
            } ?: throw IllegalStateException("Could not open MediaStore output stream")
            val ready = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, ready, null, null)
            pruneDownloads(context, keepUri = uri)
            uri
        } catch (_: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    /** Keeps only the newest [MAX_DOWNLOAD_FILES] clips created by this app in `MediaStore.Downloads`. */
    private fun pruneDownloads(context: Context, keepUri: Uri) {
        val resolver = context.contentResolver
        val keepId = runCatching { ContentUris.parseId(keepUri) }.getOrNull()
        val ids = mutableListOf<Long>()
        runCatching {
            resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?",
                arrayOf("$FILE_PREFIX%.wav"),
                "${MediaStore.Downloads.DATE_ADDED} DESC, ${MediaStore.Downloads._ID} DESC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(MediaStore.Downloads._ID)
                if (idCol >= 0) {
                    while (cursor.moveToNext()) ids.add(cursor.getLong(idCol))
                }
            }
        }
        if (ids.size <= MAX_DOWNLOAD_FILES) return
        ids.drop(MAX_DOWNLOAD_FILES).forEach { id ->
            if (id != keepId) {
                runCatching {
                    resolver.delete(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id), null, null)
                }
            }
        }
    }

    /** Writes [wav] to Hex's private cache (`audio-out/`), pruning old clips, and returns its FileProvider URI. */
    fun writeCacheWav(context: Context, wav: ByteArray, fileName: String = clipFileName()): Uri {
        val dir = File(context.cacheDir, DIR_NAME).apply { mkdirs() }
        val file = File(dir, fileName)
        val tmp = File(dir, "${file.name}.tmp")
        tmp.writeBytes(wav)
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
        pruneCache(dir)
        return FileProvider.getUriForFile(context, "${context.packageName}.words", file)
    }

    private fun pruneCache(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".wav") } ?: return
        if (files.size <= MAX_CACHED_FILES) return
        files.sortedByDescending { it.lastModified() }.drop(MAX_CACHED_FILES).forEach { it.delete() }
    }

    /** Whether [mimes] explicitly declares audio MIME support for WAV (ignores wildcard catch-alls
     * like WebView's catch-all star type, which often accept commitContent and silently drop audio). */
    fun acceptsAudioMimes(mimes: Array<String>): Boolean = mimes.any { raw ->
        val mime = raw.trim().lowercase(Locale.US)
        mime == MIME_WAV || mime == "audio/x-wav" || mime == "audio/*"
    }

    /** Whether [editor] explicitly declares audio MIME support for WAV through `commitContent`. */
    fun editorAcceptsAudio(editor: EditorInfo?): Boolean {
        if (editor == null) return false
        return acceptsAudioMimes(EditorInfoCompat.getContentMimeTypes(editor))
    }

    /** Attempts direct IME `commitContent` delivery when the focused editor explicitly accepts audio. */
    fun tryCommitContent(ic: InputConnection?, editor: EditorInfo?, uri: Uri): Boolean {
        if (ic == null || editor == null || !editorAcceptsAudio(editor)) return false
        val content = InputContentInfoCompat(
            uri,
            ClipDescription("Dictation audio", arrayOf(MIME_WAV)),
            null,
        )
        return runCatching {
            InputConnectionCompat.commitContent(
                ic,
                editor,
                content,
                InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
                null,
            )
        }.getOrDefault(false)
    }

    /** Places [uri] on the system clipboard (best-effort) so apps that paste content URIs can also use it. */
    fun copyUriToClipboard(context: Context, uri: Uri, targetPackage: String? = null): Boolean {
        if (!targetPackage.isNullOrEmpty()) {
            runCatching { context.grantUriPermission(targetPackage, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        return runCatching {
            val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return@runCatching false
            clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "Dictation audio", uri))
            true
        }.getOrDefault(false)
    }

    /** Builds a direct `ACTION_SEND` intent targeting [targetPackage] (skipping Android's share sheet)
     * when that foreground app exposes an exported activity that accepts `audio/wav`. Returns `null`
     * if the app does not declare a handler (or is Hex itself). */
    fun directShareIntent(context: Context, targetPackage: String?, uri: Uri): Intent? {
        if (targetPackage.isNullOrEmpty() || targetPackage == context.packageName) return null
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = MIME_WAV
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("Dictation audio", uri)
            setPackage(targetPackage)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val matches = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        }.getOrDefault(emptyList()).filter { it.activityInfo?.exported == true }
        if (matches.isEmpty()) return null
        if (matches.size == 1) {
            val info = matches[0].activityInfo
            intent.component = ComponentName(info.packageName, info.name)
        }
        return intent
    }

    /** Launches Android's share sheet for [uri] so the user can drop the clip straight into any app. */
    fun shareIntent(uri: Uri, title: String): Intent {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = MIME_WAV
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(title, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
