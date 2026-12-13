package ly.anoma.hex.history

import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.TimeZone
import ly.anoma.hex.speech.DictationAudio
import ly.anoma.hex.speech.StreamingWavWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationHistoryTest {
    private fun tempRoot(): File = Files.createTempDirectory("hex-history-test").toFile().apply { deleteOnExit() }

    @Test
    fun addListDeleteAndClearPersistTextAndAudio() {
        val root = tempRoot()
        var clock = 1_700_000_000_000L
        val store = DictationHistoryStore(root, nowMs = { clock })
        val wav1 = DictationAudio.encodeWav(shortArrayOf(0, 1200, -1200, 300), 4)
        val wav2 = DictationAudio.encodeWav(shortArrayOf(500, -500), 2)

        val first = store.add(
            text = "Hello \"world\"\n¿Cómo estás? mañana — 100%",
            wavBytes = wav1,
            durationMs = 2400,
            language = "es",
            place = "keyboard",
        )
        clock += 5_000L
        val second = store.add(
            text = "",
            wavBytes = wav2,
            durationMs = 1200,
            language = "en",
            place = "keyboard",
            audioOnly = true,
        )

        val loaded = DictationHistoryStore(root, nowMs = { clock }).list()
        assertEquals(2, loaded.size)
        // Newest first.
        assertEquals(second.id, loaded[0].id)
        assertTrue(loaded[0].audioOnly)
        assertEquals("", loaded[0].text)
        assertEquals(first.id, loaded[1].id)
        assertEquals("Hello \"world\"\n¿Cómo estás? mañana — 100%", loaded[1].text)
        assertEquals("es", loaded[1].language)
        assertEquals(2400L, loaded[1].durationMs)

        val audioFile1 = store.audioFileFor(loaded[1])
        assertNotNull(audioFile1)
        assertArrayEquals(wav1, audioFile1!!.readBytes())

        // Deleting an entry removes both the entry and its WAV file.
        assertTrue(store.delete(first.id))
        assertFalse(audioFile1.exists())
        assertEquals(1, store.list().size)

        // Clear removes everything including audio files.
        val audioFile2 = store.audioFileFor(loaded[0])!!
        assertTrue(audioFile2.exists())
        store.clear()
        assertEquals(0, store.list().size)
        assertFalse(audioFile2.exists())
    }

    @Test
    fun retentionPruningRemovesExpiredEntriesAndAudio() {
        val root = tempRoot()
        var clock = 1_700_000_000_000L
        val store = DictationHistoryStore(root, nowMs = { clock }, retentionMs = 10_000L)
        val wav = DictationAudio.encodeWav(shortArrayOf(10, 20, 30), 3)

        val old = store.add("Old note", wav, 500, "en", "keyboard")
        val oldAudio = store.audioFileFor(old)!!
        assertTrue(oldAudio.exists())

        clock += 15_000L
        val fresh = store.add("Fresh note", wav, 500, "en", "home")
        val items = store.list()
        assertEquals(1, items.size)
        assertEquals(fresh.id, items[0].id)
        assertFalse(oldAudio.exists())
    }

    @Test
    fun audioBudgetPrunesOldestWavsWhileKeepingTextEntries() {
        val root = tempRoot()
        var clock = 1_700_000_000_000L
        val wav = DictationAudio.encodeWav(ShortArray(200) { it.toShort() }, 200) // 444 bytes
        val store = DictationHistoryStore(root, nowMs = { clock }, maxAudioBytes = wav.size.toLong() * 2)

        val e1 = store.add("First", wav, 1000, "en", "keyboard")
        clock += 1000L
        val e2 = store.add("Second", wav, 1000, "en", "keyboard")
        clock += 1000L
        val e3 = store.add("Third", wav, 1000, "en", "keyboard")

        val items = store.list()
        assertEquals(3, items.size)
        // Newest two keep their WAVs; oldest keeps text but drops its WAV.
        assertNotNull(store.audioFileFor(items.first { it.id == e3.id }))
        assertNotNull(store.audioFileFor(items.first { it.id == e2.id }))
        assertNull(items.first { it.id == e1.id }.audioFile)
        assertNull(store.audioFileFor(items.first { it.id == e1.id }))
    }

    @Test
    fun formatDurationAndTimestamp() {
        assertEquals("0:00", DictationHistory.formatDuration(0))
        assertEquals("0:04", DictationHistory.formatDuration(3_700))
        assertEquals("1:05", DictationHistory.formatDuration(65_000))

        val now = 1_700_000_000_000L
        assertEquals("Just now", DictationHistory.formatTimestamp(now - 10_000L, now, Locale.US))
        assertEquals("12m ago", DictationHistory.formatTimestamp(now - 12 * 60_000L, now, Locale.US))
    }

    @Test
    fun exportStemDeduplicatesSameSecond() {
        val utc = TimeZone.getTimeZone("UTC")
        val ts = 1_700_000_000_000L // 2023-11-14 22:13:20 UTC
        val e1 = DictationEntry("a", ts, "one", 1000, "en", "keyboard")
        val e2 = DictationEntry("b", ts + 200, "two", 1000, "en", "keyboard")
        val e3 = DictationEntry("c", ts + 500, "three", 1000, "en", "keyboard")
        val used = HashSet<String>()
        assertEquals("hex-20231114-221320", DictationHistory.exportStem(e1, used, utc))
        assertEquals("hex-20231114-221320-2", DictationHistory.exportStem(e2, used, utc))
        assertEquals("hex-20231114-221320-3", DictationHistory.exportStem(e3, used, utc))
    }

    @Test
    fun streamingWavWriterMatchesEncodeWavAndImportsViaAddFromFile() {
        val root = tempRoot()
        val tempWav = File(root, "streamed.wav")
        val chunk1 = shortArrayOf(0, 1000, -1000, 32767)
        val chunk2 = shortArrayOf(-32768, 42, -42)
        val combined = chunk1 + chunk2

        val writer = StreamingWavWriter(tempWav, sampleRate = 16_000)
        writer.open()
        writer.write(chunk1, chunk1.size)
        writer.write(chunk2, chunk2.size)
        val writtenSamples = writer.finish()

        assertEquals(combined.size.toLong(), writtenSamples)
        val expected = DictationAudio.encodeWav(combined, combined.size, rate = 16_000)
        assertArrayEquals(expected, tempWav.readBytes())

        val store = DictationHistoryStore(File(root, "history"))
        val entry = store.addFromFile(
            text = "",
            sourceWav = tempWav,
            durationMs = 450_000L,
            language = "en",
            place = "long_recording",
            audioOnly = true,
        )
        val storedFile = store.audioFileFor(entry)
        assertNotNull(storedFile)
        assertArrayEquals(expected, storedFile!!.readBytes())
    }
}
