package ly.anoma.hex.history

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import ly.anoma.hex.speech.DictationAudio
import ly.anoma.hex.words.Json
import ly.anoma.hex.words.StrictJson

/** Result of exporting selected history entries into a user-chosen SAF folder. */
internal data class ExportSummary(
    val entries: Int,
    val audioFiles: Int,
    val textFiles: Int,
    val failed: Int,
)

/** A single phone dictation or audio-only clip stored locally on the device. */
internal data class DictationEntry(
    val id: String,
    val timestampMs: Long,
    val text: String,
    val durationMs: Long,
    val language: String,
    val place: String,
    val audioOnly: Boolean = false,
    val audioFile: String? = null,
)

/** File-backed store for dictation history and optional 16 kHz mono WAV recordings.
 * Pure JVM (no Android framework calls) so it can be unit-tested directly against temp folders. */
internal class DictationHistoryStore(
    private val root: File,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val retentionMs: Long = RETENTION_MS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxAudioBytes: Long = MAX_AUDIO_BYTES,
) {
    private val indexFile get() = File(root, "entries.json")
    private val audioDir get() = File(root, "audio")
    private val lock = Any()

    fun list(): List<DictationEntry> = synchronized(lock) {
        val loaded = readEntries()
        val pruned = pruneLocked(loaded)
        if (pruned != loaded) writeEntries(pruned)
        pruned
    }

    fun add(
        text: String,
        wavBytes: ByteArray?,
        durationMs: Long,
        language: String,
        place: String,
        audioOnly: Boolean = false,
    ): DictationEntry = synchronized(lock) {
        val ts = nowMs()
        val id = "$ts-${UUID.randomUUID().toString().take(8)}"
        var savedFile: String? = null
        if (wavBytes != null && wavBytes.isNotEmpty()) {
            audioDir.mkdirs()
            val name = "$id.wav"
            val target = File(audioDir, name)
            val tmp = File(audioDir, "$name.tmp")
            tmp.writeBytes(wavBytes)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            savedFile = name
        }
        val entry = DictationEntry(
            id = id,
            timestampMs = ts,
            text = text,
            durationMs = durationMs.coerceAtLeast(0L),
            language = language,
            place = place,
            audioOnly = audioOnly,
            audioFile = savedFile,
        )
        val updated = pruneLocked(listOf(entry) + readEntries())
        writeEntries(updated)
        updated.firstOrNull { it.id == id } ?: entry
    }

    /** Adds an entry whose WAV audio already lives on disk (e.g. a long streamed recording) without loading
     * the whole file into RAM. Copies [sourceWav] into history storage atomically. */
    fun addFromFile(
        text: String,
        sourceWav: File?,
        durationMs: Long,
        language: String,
        place: String,
        audioOnly: Boolean = false,
    ): DictationEntry = synchronized(lock) {
        val ts = nowMs()
        val id = "$ts-${UUID.randomUUID().toString().take(8)}"
        var savedFile: String? = null
        if (sourceWav != null && sourceWav.isFile && sourceWav.length() > 0L) {
            audioDir.mkdirs()
            val name = "$id.wav"
            val target = File(audioDir, name)
            val tmp = File(audioDir, "$name.tmp")
            sourceWav.inputStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            savedFile = name
        }
        val entry = DictationEntry(
            id = id,
            timestampMs = ts,
            text = text,
            durationMs = durationMs.coerceAtLeast(0L),
            language = language,
            place = place,
            audioOnly = audioOnly,
            audioFile = savedFile,
        )
        val updated = pruneLocked(listOf(entry) + readEntries())
        writeEntries(updated)
        updated.firstOrNull { it.id == id } ?: entry
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val current = readEntries()
        val target = current.firstOrNull { it.id == id } ?: return false
        target.audioFile?.let { File(audioDir, it).delete() }
        writeEntries(current.filterNot { it.id == id })
        true
    }

    fun clear() = synchronized(lock) {
        audioDir.listFiles()?.forEach { it.delete() }
        writeEntries(emptyList())
    }

    fun audioFileFor(entry: DictationEntry): File? {
        val name = entry.audioFile ?: return null
        val file = File(audioDir, name)
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    private fun pruneLocked(entries: List<DictationEntry>): List<DictationEntry> {
        val cutoff = nowMs() - retentionMs
        val kept = ArrayList<DictationEntry>(entries.size)
        var audioBytesUsed = 0L
        val liveAudio = HashSet<String>()

        for (entry in entries.sortedByDescending { it.timestampMs }) {
            if (entry.timestampMs < cutoff || kept.size >= maxEntries) {
                entry.audioFile?.let { File(audioDir, it).delete() }
                continue
            }
            val file = entry.audioFile?.let { File(audioDir, it) }
            val hasFile = file != null && file.isFile && file.length() > 0L
            if (hasFile) {
                val size = file!!.length()
                if (audioBytesUsed + size <= maxAudioBytes || audioBytesUsed == 0L) {
                    audioBytesUsed += size
                    liveAudio.add(entry.audioFile!!)
                    kept.add(entry)
                } else {
                    file.delete()
                    if (!entry.audioOnly) kept.add(entry.copy(audioFile = null))
                }
            } else {
                if (!entry.audioOnly) kept.add(entry.copy(audioFile = null))
            }
        }

        // Remove any orphaned WAVs not referenced by a kept entry.
        if (audioDir.isDirectory) {
            audioDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".wav") && f.name !in liveAudio) f.delete()
            }
        }
        return kept
    }

    private fun readEntries(): List<DictationEntry> {
        if (!indexFile.isFile) return emptyList()
        val raw = runCatching { indexFile.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        val parsed = runCatching { StrictJson.parse(raw, maxDepth = 6) }.getOrNull() as? Json.Arr ?: return emptyList()
        return parsed.items.mapNotNull { item ->
            val obj = item as? Json.Obj ?: return@mapNotNull null
            val m = obj.members
            val id = (m["id"] as? Json.Str)?.value ?: return@mapNotNull null
            val ts = (m["timestampMs"] as? Json.Num)?.text?.toLongOrNull() ?: return@mapNotNull null
            val text = (m["text"] as? Json.Str)?.value ?: ""
            val durationMs = (m["durationMs"] as? Json.Num)?.text?.toLongOrNull() ?: 0L
            val language = (m["language"] as? Json.Str)?.value ?: "en"
            val place = (m["place"] as? Json.Str)?.value ?: "keyboard"
            val audioOnly = (m["audioOnly"] as? Json.Bool)?.value ?: false
            val audioFile = (m["audioFile"] as? Json.Str)?.value?.takeIf { it.isNotEmpty() }
            DictationEntry(id, ts, text, durationMs, language, place, audioOnly, audioFile)
        }
    }

    private fun writeEntries(entries: List<DictationEntry>) {
        root.mkdirs()
        val json = encodeEntries(entries)
        val tmp = File(root, "entries.json.tmp")
        tmp.writeText(json, Charsets.UTF_8)
        if (!tmp.renameTo(indexFile)) {
            tmp.copyTo(indexFile, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        const val RETENTION_MS = 7L * 24 * 60 * 60 * 1000
        const val MAX_ENTRIES = 200
        const val MAX_AUDIO_BYTES = 256L * 1024 * 1024

        internal fun encodeEntries(entries: List<DictationEntry>): String = buildString {
            append('[')
            entries.forEachIndexed { idx, e ->
                if (idx > 0) append(',')
                append('{')
                append("\"id\":"); appendJsonString(e.id)
                append(",\"timestampMs\":"); append(e.timestampMs)
                append(",\"text\":"); appendJsonString(e.text)
                append(",\"durationMs\":"); append(e.durationMs)
                append(",\"language\":"); appendJsonString(e.language)
                append(",\"place\":"); appendJsonString(e.place)
                append(",\"audioOnly\":"); append(e.audioOnly)
                append(",\"audioFile\":")
                if (e.audioFile != null) appendJsonString(e.audioFile) else append("null")
                append('}')
            }
            append(']')
        }

        private fun StringBuilder.appendJsonString(value: String) {
            append('"')
            for (c in value) {
                when (c) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (c.code < 0x20) {
                        append("\\u")
                        append(c.code.toString(16).padStart(4, '0'))
                    } else append(c)
                }
            }
            append('"')
        }
    }
}

/** App-wide facade shared between the IME service and the Hex settings activity. */
internal object DictationHistory {
    private const val PREFS_FILE = "history"
    private const val KEY_SAVE_AUDIO = "save_audio"
    private const val KEY_LAST_EXPORT_TREE = "last_export_tree"
    private const val DIR_NAME = "dictation-history"

    /** Increments on every add, delete, or clear so open UI surfaces reload immediately. */
    val revision = MutableStateFlow(0)

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Hex history").apply { isDaemon = true }
    }

    @Volatile private var cachedStore: DictationHistoryStore? = null

    private fun store(context: Context): DictationHistoryStore {
        cachedStore?.let { return it }
        return synchronized(this) {
            cachedStore ?: DictationHistoryStore(File(context.applicationContext.filesDir, DIR_NAME)).also {
                cachedStore = it
            }
        }
    }

    fun saveAudioEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            .getBoolean(KEY_SAVE_AUDIO, true)

    fun setSaveAudioEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SAVE_AUDIO, enabled).apply()
        revision.value++
    }

    /** Records a completed dictation or audio-only clip off the calling thread. */
    fun recordAsync(
        context: Context,
        text: String,
        pcm: ShortArray?,
        count: Int,
        durationMs: Long,
        language: String,
        place: String,
        audioOnly: Boolean = false,
    ) {
        val app = context.applicationContext
        val includeAudio = (audioOnly || saveAudioEnabled(app)) && pcm != null && count > 0
        val samples = if (includeAudio) pcm!!.copyOf(minOf(count, pcm.size)) else null
        io.execute {
            runCatching {
                val wav = samples?.let { DictationAudio.encodeWav(it, it.size) }
                store(app).add(
                    text = text,
                    wavBytes = wav,
                    durationMs = durationMs,
                    language = language,
                    place = place,
                    audioOnly = audioOnly,
                )
                revision.value++
            }
        }
    }

    /** Synchronously records a finalized WAV file (e.g. from unlimited recording mode) without buffering in RAM. */
    fun recordFile(
        context: Context,
        text: String,
        sourceWav: File?,
        durationMs: Long,
        language: String,
        place: String,
        audioOnly: Boolean = false,
    ): DictationEntry {
        val app = context.applicationContext
        val entry = store(app).addFromFile(
            text = text,
            sourceWav = sourceWav,
            durationMs = durationMs,
            language = language,
            place = place,
            audioOnly = audioOnly,
        )
        revision.value++
        return entry
    }

    fun list(context: Context): List<DictationEntry> = store(context).list()

    fun delete(context: Context, id: String) {
        if (store(context).delete(id)) revision.value++
    }

    fun clear(context: Context) {
        store(context).clear()
        revision.value++
    }

    fun audioFile(context: Context, entry: DictationEntry): File? = store(context).audioFileFor(entry)

    fun audioUri(context: Context, entry: DictationEntry): Uri? {
        val file = audioFile(context, entry) ?: return null
        return runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.words", file)
        }.getOrNull()
    }

    fun lastExportFolderUri(context: Context): Uri? =
        context.applicationContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            .getString(KEY_LAST_EXPORT_TREE, null)?.let { runCatching { Uri.parse(it) }.getOrNull() }

    /** Computes a unique chronological filename stem (without extension) for [entry]. */
    fun exportStem(
        entry: DictationEntry,
        used: MutableSet<String>,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { this.timeZone = timeZone }
        val base = "hex-${fmt.format(Date(entry.timestampMs))}"
        if (used.add(base)) return base
        var n = 2
        while (!used.add("$base-$n")) n++
        return "$base-$n"
    }

    /** Exports [entries] (matching `.wav` audio and/or `.txt` transcript files) into the SAF folder [treeUri]. */
    fun exportToFolder(context: Context, treeUri: Uri, entries: List<DictationEntry>): ExportSummary {
        val app = context.applicationContext
        val resolver = app.contentResolver
        runCatching {
            resolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        app.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_LAST_EXPORT_TREE, treeUri.toString()).apply()

        val parentId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentId)
        val usedStems = HashSet<String>()
        var exportedEntries = 0
        var audioCount = 0
        var textCount = 0
        var failed = 0

        for (entry in entries.sortedBy { it.timestampMs }) {
            val stem = exportStem(entry, usedStems)
            var wroteAny = false
            var entryFailed = false

            val audio = audioFile(app, entry)
            if (audio != null) {
                val ok = runCatching {
                    val docUri = DocumentsContract.createDocument(resolver, parentUri, DictationAudio.MIME_WAV, "$stem.wav")
                        ?: error("createDocument returned null")
                    resolver.openOutputStream(docUri)?.use { out ->
                        audio.inputStream().use { input -> input.copyTo(out) }
                        out.flush()
                    } ?: error("openOutputStream returned null")
                    true
                }.getOrDefault(false)
                if (ok) { audioCount++; wroteAny = true } else entryFailed = true
            }

            if (entry.text.isNotBlank()) {
                val ok = runCatching {
                    val docUri = DocumentsContract.createDocument(resolver, parentUri, "text/plain", "$stem.txt")
                        ?: error("createDocument returned null")
                    resolver.openOutputStream(docUri)?.use { out ->
                        out.write(entry.text.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("openOutputStream returned null")
                    true
                }.getOrDefault(false)
                if (ok) { textCount++; wroteAny = true } else entryFailed = true
            }

            if (wroteAny) exportedEntries++
            if (entryFailed) failed++
        }
        return ExportSummary(exportedEntries, audioCount, textCount, failed)
    }

    /** Runs [exportToFolder] off the UI thread and posts the result via [onDone]. */
    fun exportToFolderAsync(
        context: Context,
        treeUri: Uri,
        entries: List<DictationEntry>,
        onDone: (ExportSummary) -> Unit,
    ) {
        val app = context.applicationContext
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        io.execute {
            val summary = runCatching { exportToFolder(app, treeUri, entries) }
                .getOrElse { ExportSummary(0, 0, 0, entries.size) }
            main.post { onDone(summary) }
        }
    }

    /** Formats a clip duration in milliseconds as `m:ss` (e.g. `0:04`, `1:23`). */
    fun formatDuration(durationMs: Long): String {
        val totalSeconds = (durationMs.coerceAtLeast(0L) + 500L) / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%d:%02d", minutes, seconds)
    }

    /** Formats a history timestamp relative to [nowMs]. */
    fun formatTimestamp(timestampMs: Long, nowMs: Long = System.currentTimeMillis(), locale: Locale = Locale.getDefault()): String {
        val diff = nowMs - timestampMs
        if (diff in 0 until 60_000L) return "Just now"
        if (diff in 60_000L until 60 * 60_000L) return "${diff / 60_000L}m ago"

        val then = Calendar.getInstance(locale).apply { timeInMillis = timestampMs }
        val now = Calendar.getInstance(locale).apply { timeInMillis = nowMs }
        val timeStr = SimpleDateFormat("h:mm a", locale).format(Date(timestampMs))

        val sameYear = then.get(Calendar.YEAR) == now.get(Calendar.YEAR)
        val dayDiff = now.get(Calendar.DAY_OF_YEAR) - then.get(Calendar.DAY_OF_YEAR)
        return when {
            sameYear && dayDiff == 0 -> "Today, $timeStr"
            sameYear && dayDiff == 1 -> "Yesterday, $timeStr"
            else -> "${SimpleDateFormat("MMM d", locale).format(Date(timestampMs))}, $timeStr"
        }
    }
}
