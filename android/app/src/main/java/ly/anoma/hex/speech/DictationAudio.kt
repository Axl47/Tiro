package ly.anoma.hex.speech

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Encodes a recorded dictation as a 16 kHz mono 16-bit WAV and delivers it directly to the focused
 * app (via IME `commitContent` when the editor accepts audio MIME types, otherwise via clipboard
 * URI with read permission + optional Android share intent). */
internal object DictationAudio {
    const val MIME_WAV = "audio/wav"
    private const val DIR_NAME = "audio-out"
    private const val MAX_CACHED_FILES = 3

    sealed class Result {
        data class Committed(val uri: Uri) : Result()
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

    /** Writes the WAV to Hex's cache (`audio-out/`), pruning old clips, and returns its FileProvider URI. */
    fun writeCacheWav(context: Context, pcm: ShortArray, count: Int, rate: Int = 16_000): Uri {
        val dir = File(context.cacheDir, DIR_NAME).apply { mkdirs() }
        val file = File(dir, "dictation-${System.currentTimeMillis()}.wav")
        val tmp = File(dir, "${file.name}.tmp")
        tmp.writeBytes(encodeWav(pcm, count, rate))
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
        prune(dir)
        return FileProvider.getUriForFile(context, "${context.packageName}.words", file)
    }

    private fun prune(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".wav") } ?: return
        if (files.size <= MAX_CACHED_FILES) return
        files.sortedByDescending { it.lastModified() }.drop(MAX_CACHED_FILES).forEach { it.delete() }
    }

    /** Whether [editor] declares MIME support for WAV audio through `commitContent`. */
    fun editorAcceptsAudio(editor: EditorInfo?): Boolean {
        if (editor == null) return false
        val mimes = EditorInfoCompat.getContentMimeTypes(editor)
        return mimes.any { mime ->
            ClipDescription.compareMimeTypes(mime, MIME_WAV) ||
                ClipDescription.compareMimeTypes(mime, "audio/x-wav") ||
                mime == "*/*"
        }
    }

    /** Delivers [uri] to the focused editor via `commitContent` if supported; otherwise places it on the
     * system clipboard (with read permission granted to the foreground app) so it can be pasted or shared. */
    fun deliver(context: Context, ic: InputConnection?, editor: EditorInfo?, uri: Uri): Result {
        if (ic != null && editor != null && editorAcceptsAudio(editor)) {
            val content = InputContentInfoCompat(
                uri,
                ClipDescription("Dictation audio", arrayOf(MIME_WAV)),
                null,
            )
            val committed = runCatching {
                InputConnectionCompat.commitContent(
                    ic,
                    editor,
                    content,
                    InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
                    null,
                )
            }.getOrDefault(false)
            if (committed) return Result.Committed(uri)
        }
        val pkg = editor?.packageName
        if (!pkg.isNullOrEmpty()) {
            runCatching { context.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        val copied = runCatching {
            val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return@runCatching false
            clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "Dictation audio", uri))
            true
        }.getOrDefault(false)
        return if (copied) Result.Copied(uri) else Result.Failed
    }

    /** Launches Android's share sheet for [uri] so the user can drop the clip straight into any app. */
    fun shareIntent(uri: Uri, title: String): Intent {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = MIME_WAV
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
