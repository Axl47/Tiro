package ly.anoma.hex.speech

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.sqrt

/** Streams 16-bit mono PCM directly to a RIFF/WAVE file on disk so recordings have no RAM cap
 * or duration limit. Patches the 44-byte RIFF/data sizes atomically on [finish]. */
internal class StreamingWavWriter(
    val file: File,
    val sampleRate: Int = 16_000,
) {
    private var out: BufferedOutputStream? = null
    private var byteBuf = ByteArray(0)
    var totalSamples: Long = 0L
        private set

    fun open() {
        file.parentFile?.mkdirs()
        val fos = FileOutputStream(file)
        val bos = BufferedOutputStream(fos, 32 * 1024)
        bos.write(headerBytes(0L, sampleRate))
        out = bos
        totalSamples = 0L
    }

    fun write(pcm: ShortArray, count: Int) {
        val bos = out ?: return
        val n = count.coerceIn(0, pcm.size)
        if (n == 0) return
        val bytes = n * 2
        if (byteBuf.size < bytes) byteBuf = ByteArray(bytes)
        var j = 0
        for (i in 0 until n) {
            val s = pcm[i].toInt()
            byteBuf[j++] = (s and 0xFF).toByte()
            byteBuf[j++] = ((s ushr 8) and 0xFF).toByte()
        }
        bos.write(byteBuf, 0, bytes)
        totalSamples += n
    }

    /** Flushes and closes the stream, patches the WAV header sizes, and returns total samples written. */
    fun finish(): Long {
        val bos = out ?: return totalSamples
        out = null
        bos.flush()
        bos.close()
        val dataBytes = (totalSamples * 2L).coerceAtMost(Int.MAX_VALUE.toLong() - 36L)
        val header = headerBytes(dataBytes, sampleRate)
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0L)
            raf.write(header)
        }
        return totalSamples
    }

    fun abort() {
        runCatching { out?.close() }
        out = null
        runCatching { file.delete() }
    }

    companion object {
        fun headerBytes(dataBytes: Long, sampleRate: Int): ByteArray {
            val data = dataBytes.toInt()
            val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            buf.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
            buf.putInt(36 + data)
            buf.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
            buf.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
            buf.putInt(16)
            buf.putShort(1)
            buf.putShort(1)
            buf.putInt(sampleRate)
            buf.putInt(sampleRate * 2)
            buf.putShort(2)
            buf.putShort(16)
            buf.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
            buf.putInt(data)
            return buf.array()
        }
    }
}

/** Unlimited-duration audio recorder streaming 16 kHz mono WAV straight to disk, with Pause/Resume. */
internal class LongAudioRecorder(
    private val context: Context,
    private val onState: (State) -> Unit,
    private val onProgress: (elapsedMs: Long, level: Float) -> Unit,
) {
    sealed class State {
        object Idle : State()
        object Recording : State()
        object Paused : State()
        object Finalizing : State()
        data class Error(val message: String) : State()
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Hex long recording") }
    private val pauseLock = Object()

    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var discarding = false
    @Volatile private var finishCallback: ((File?, Long) -> Unit)? = null

    private var currentFile: File? = null

    fun start() {
        if (running) return
        running = true
        paused = false
        discarding = false
        finishCallback = null
        val dir = File(context.cacheDir, "long-recording").apply { mkdirs() }
        val file = File(dir, "session-${System.currentTimeMillis()}.wav")
        currentFile = file
        postState(State.Recording)
        worker.execute { runCapture(file) }
    }

    fun pause() {
        if (!running || paused) return
        paused = true
        postState(State.Paused)
    }

    fun resume() {
        if (!running || !paused) return
        synchronized(pauseLock) {
            paused = false
            pauseLock.notifyAll()
        }
        postState(State.Recording)
    }

    fun finish(onDone: (File?, Long) -> Unit) {
        if (!running) {
            onDone(null, 0L)
            return
        }
        finishCallback = onDone
        postState(State.Finalizing)
        synchronized(pauseLock) {
            running = false
            paused = false
            pauseLock.notifyAll()
        }
    }

    fun discard() {
        discarding = true
        finishCallback = null
        synchronized(pauseLock) {
            running = false
            paused = false
            pauseLock.notifyAll()
        }
    }

    fun close() {
        discard()
        worker.shutdownNow()
    }

    private fun postState(state: State) {
        main.post { onState(state) }
    }

    @SuppressLint("MissingPermission")
    private fun runCapture(file: File) {
        val rate = 16_000
        val block = rate / 25 // 40 ms
        val minBuffer = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) {
            running = false
            postState(State.Error("Microphone unavailable. Try again."))
            return
        }
        val writer = StreamingWavWriter(file, rate)
        val audioManager = context.getSystemService(AudioManager::class.java)
        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener {}
            .build()

        val pcm = ShortArray(block)
        var lastUiUpdate = 0L

        try {
            writer.open()
            while (running) {
                if (paused) {
                    main.post { onProgress(writer.totalSamples * 1000L / rate, 0f) }
                    synchronized(pauseLock) {
                        while (running && paused) {
                            try { pauseLock.wait() } catch (_: InterruptedException) { break }
                        }
                    }
                    continue
                }

                var hasFocus = false
                var routedBt = false
                val record = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(minBuffer, rate * 2 * 2))
                    .build()

                try {
                    check(record.state == AudioRecord.STATE_INITIALIZED)
                    hasFocus = runCatching {
                        audioManager?.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                    }.getOrDefault(false)
                    val btComm = runCatching {
                        audioManager?.availableCommunicationDevices?.firstOrNull {
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        }
                    }.getOrNull()
                    if (btComm != null) {
                        routedBt = runCatching { audioManager?.setCommunicationDevice(btComm) == true }.getOrDefault(false)
                        runCatching {
                            audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.firstOrNull {
                                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            }?.let(record::setPreferredDevice)
                        }
                    }
                    record.startRecording()
                    check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)

                    var emptyReads = 0
                    while (running && !paused) {
                        val n = record.read(pcm, 0, block, AudioRecord.READ_BLOCKING)
                        if (n == 0) {
                            if (++emptyReads <= 10) continue
                            break
                        }
                        if (n < 0) break
                        emptyReads = 0
                        writer.write(pcm, n)

                        val now = SystemClock.elapsedRealtime()
                        if (now - lastUiUpdate >= 75L) {
                            lastUiUpdate = now
                            var energy = 0.0
                            for (i in 0 until n) energy += pcm[i].toDouble() * pcm[i]
                            val rms = (sqrt(energy / n) / 32768.0).toFloat()
                            val elapsedMs = writer.totalSamples * 1000L / rate
                            main.post { onProgress(elapsedMs, rms) }
                        }
                    }
                } finally {
                    try {
                        if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
                    } finally {
                        try { record.release() } finally {
                            if (routedBt) runCatching { audioManager?.clearCommunicationDevice() }
                            if (hasFocus) runCatching { audioManager?.abandonAudioFocusRequest(focusRequest) }
                        }
                    }
                }
            }

            if (discarding || writer.totalSamples < rate / 4) {
                writer.abort()
                val cb = finishCallback
                finishCallback = null
                postState(State.Idle)
                if (cb != null) main.post { cb(null, 0L) }
            } else {
                val samples = writer.finish()
                val durationMs = samples * 1000L / rate
                val cb = finishCallback
                finishCallback = null
                postState(State.Idle)
                if (cb != null) main.post { cb(file, durationMs) }
            }
        } catch (_: SecurityException) {
            writer.abort()
            running = false
            val cb = finishCallback
            finishCallback = null
            postState(State.Error("Allow the microphone in Hex"))
            if (cb != null) main.post { cb(null, 0L) }
        } catch (_: Throwable) {
            writer.abort()
            running = false
            val cb = finishCallback
            finishCallback = null
            postState(State.Error("Microphone unavailable. Try again."))
            if (cb != null) main.post { cb(null, 0L) }
        }
    }
}
