package ly.anoma.hex.speech

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class DictationAudioTest {
    @Test
    fun encodeWavWritesValidPcm16HeaderAndSamples() {
        val samples = shortArrayOf(0, 1000, -1000, 32767, -32768)
        val wav = DictationAudio.encodeWav(samples, samples.size, rate = 16_000)
        assertEquals(44 + samples.size * 2, wav.size)
        assertArrayEquals("RIFF".toByteArray(), wav.copyOfRange(0, 4))
        assertArrayEquals("WAVE".toByteArray(), wav.copyOfRange(8, 12))
        assertArrayEquals("fmt ".toByteArray(), wav.copyOfRange(12, 16))
        assertArrayEquals("data".toByteArray(), wav.copyOfRange(36, 40))

        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + samples.size * 2, buf.getInt(4))
        assertEquals(16, buf.getInt(16))
        assertEquals(1.toShort(), buf.getShort(20))
        assertEquals(1.toShort(), buf.getShort(22))
        assertEquals(16_000, buf.getInt(24))
        assertEquals(32_000, buf.getInt(28))
        assertEquals(2.toShort(), buf.getShort(32))
        assertEquals(16.toShort(), buf.getShort(34))
        assertEquals(samples.size * 2, buf.getInt(40))
        for (i in samples.indices) {
            assertEquals(samples[i], buf.getShort(44 + i * 2))
        }
    }
}
