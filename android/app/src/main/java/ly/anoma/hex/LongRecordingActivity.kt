package ly.anoma.hex

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.io.File
import java.util.concurrent.Executors
import ly.anoma.hex.history.DictationHistory
import ly.anoma.hex.speech.DictationAudio
import ly.anoma.hex.speech.LongAudioRecorder
import ly.anoma.hex.speech.OfflineScreen
import ly.anoma.hex.speech.SpeechPreferences

/** Unlimited-duration audio recording sheet launched from the keyboard overflow menu.
 * Streams 16 kHz mono WAV straight to disk (no 5-minute limit), supports Pause/Resume,
 * saves into History and Downloads, and sends directly back to the active app (e.g. Annex). */
class LongRecordingActivity : ComponentActivity(), OfflineScreen {
    companion object {
        const val EXTRA_TARGET_PACKAGE = "ly.anoma.hex.extra.target_package"
        const val EXTRA_LANGUAGE = "ly.anoma.hex.extra.language"
        private const val CONFIRM_DISCARD_MS = 5_000L
    }

    private val setupPrefs by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val speech by lazy { SpeechPreferences(this) }
    private val io = Executors.newSingleThreadExecutor { Thread(it, "Hex long save") }

    private lateinit var recorder: LongAudioRecorder
    private var targetPackage: String? = null
    private var languageCode: String = "en"

    private var state by mutableStateOf<LongAudioRecorder.State>(LongAudioRecorder.State.Idle)
    private var elapsedMs by mutableLongStateOf(0L)
    private var level by mutableFloatStateOf(0f)
    private var saving by mutableStateOf(false)
    private var confirmingDiscard by mutableStateOf(false)
    private var micNeedsSettings by mutableStateOf(false)
    private var note by mutableStateOf<String?>(null)

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) begin() else {
            micNeedsSettings = !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            note = getString(R.string.keyboard_hint_microphone)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(0.38f)

        targetPackage = intent.getStringExtra(EXTRA_TARGET_PACKAGE)
        languageCode = intent.getStringExtra(EXTRA_LANGUAGE) ?: speech.spoken.code

        recorder = LongAudioRecorder(
            context = applicationContext,
            onState = { next ->
                state = next
                updateKeepAwake(next)
                if (next is LongAudioRecorder.State.Error) note = next.message
            },
            onProgress = { ms, rms ->
                elapsedMs = ms
                level = (rms * 8f).coerceIn(0f, 1f)
            },
        )

        setContent {
            HexTheme {
                LongRecordingSheet(
                    state = state,
                    elapsedMs = elapsedMs,
                    level = level,
                    saving = saving,
                    note = note,
                    confirmingDiscard = confirmingDiscard,
                    micNeedsSettings = micNeedsSettings,
                    onTogglePause = ::togglePause,
                    onSend = { complete(sendToApp = true) },
                    onSaveOnly = { complete(sendToApp = false) },
                    onRequestDiscard = ::requestDiscard,
                    onConfirmDiscard = ::discardAndClose,
                    onCancelDiscard = { confirmingDiscard = false },
                    onRetry = ::begin,
                    onOpenSettings = {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    },
                )
            }
        }

        onBackPressedDispatcher.addCallback(this) { requestDiscard() }
        if (savedInstanceState == null) begin()
    }

    private fun updateKeepAwake(next: LongAudioRecorder.State) {
        if (next is LongAudioRecorder.State.Recording || next is LongAudioRecorder.State.Finalizing || saving) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun begin() {
        note = null
        confirmingDiscard = false
        micNeedsSettings = false
        elapsedMs = 0L
        level = 0f
        val granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        when {
            granted -> {
                if (setupPrefs.getBoolean("asked", false)) setupPrefs.edit().remove("asked").apply()
                recorder.start()
            }
            setupPrefs.getBoolean("asked", false) && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) -> {
                micNeedsSettings = true
                note = getString(R.string.keyboard_hint_microphone)
            }
            else -> {
                setupPrefs.edit().putBoolean("asked", true).apply()
                permission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private fun togglePause() {
        when (state) {
            LongAudioRecorder.State.Recording -> recorder.pause()
            LongAudioRecorder.State.Paused -> recorder.resume()
            else -> Unit
        }
    }

    private fun complete(sendToApp: Boolean) {
        if (saving) return
        saving = true
        confirmingDiscard = false
        note = null
        recorder.finish { file, durationMs ->
            if (file == null || !file.isFile || file.length() <= 44L) {
                saving = false
                note = getString(R.string.keyboard_note_no_speech)
                return@finish
            }
            persistAndDeliver(file, durationMs, sendToApp)
        }
    }

    private fun persistAndDeliver(tempWav: File, durationMs: Long, sendToApp: Boolean) {
        val pkg = targetPackage
        val lang = languageCode
        val fileName = DictationAudio.clipFileName()
        io.execute {
            val entry = runCatching {
                DictationHistory.recordFile(
                    context = applicationContext,
                    text = "",
                    sourceWav = tempWav,
                    durationMs = durationMs,
                    language = lang,
                    place = "long_recording",
                    audioOnly = true,
                )
            }.getOrNull()
            val downloadsUri = runCatching {
                DictationAudio.saveFileToDownloads(applicationContext, tempWav, fileName)
            }.getOrNull()
            val historyUri = entry?.let { DictationHistory.audioUri(applicationContext, it) }
            runCatching { tempWav.delete() }

            val shareUri = downloadsUri ?: historyUri
            runOnUiThread {
                saving = false
                if (shareUri == null) {
                    note = getString(R.string.keyboard_note_audio_failed)
                    return@runOnUiThread
                }
                DictationAudio.copyUriToClipboard(this, shareUri, pkg)
                if (sendToApp) {
                    val direct = DictationAudio.directShareIntent(this, pkg, shareUri)
                    val launched = if (direct != null) {
                        runCatching { startActivity(direct); true }.getOrDefault(false)
                    } else false
                    if (!launched) {
                        runCatching {
                            startActivity(DictationAudio.shareIntent(shareUri, getString(R.string.keyboard_share_audio)))
                        }
                    }
                }
                finish()
            }
        }
    }

    private fun requestDiscard() {
        if (saving) return
        val active = state is LongAudioRecorder.State.Recording || state is LongAudioRecorder.State.Paused
        if (active && elapsedMs >= CONFIRM_DISCARD_MS && !confirmingDiscard) {
            confirmingDiscard = true
        } else {
            discardAndClose()
        }
    }

    private fun discardAndClose() {
        if (::recorder.isInitialized) recorder.discard()
        finish()
    }

    override fun onDestroy() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (::recorder.isInitialized) recorder.close()
        io.shutdownNow()
        super.onDestroy()
    }
}

@Composable
private fun LongRecordingSheet(
    state: LongAudioRecorder.State,
    elapsedMs: Long,
    level: Float,
    saving: Boolean,
    note: String?,
    confirmingDiscard: Boolean,
    micNeedsSettings: Boolean,
    onTogglePause: () -> Unit,
    onSend: () -> Unit,
    onSaveOnly: () -> Unit,
    onRequestDiscard: () -> Unit,
    onConfirmDiscard: () -> Unit,
    onCancelDiscard: () -> Unit,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val active = state is LongAudioRecorder.State.Recording || state is LongAudioRecorder.State.Paused
    val isPaused = state is LongAudioRecorder.State.Paused
    val busy = saving || state is LongAudioRecorder.State.Finalizing

    Box(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(14.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Card(Modifier.widthIn(max = 520.dp)) {
            Column(
                Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Image(
                            painterResource(R.drawable.ic_send_audio),
                            null,
                            Modifier.size(20.dp),
                            colorFilter = ColorFilter.tint(colorResource(R.color.ink)),
                        )
                        Label(stringResource(R.string.long_record_title), size = 17, weight = FontWeight.SemiBold)
                    }
                    Label(stringResource(R.string.long_record_unlimited), size = 12, muted = true)
                }

                // Elapsed duration + audio level bar.
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colorResource(R.color.page))
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Label(DictationHistory.formatDuration(elapsedMs), size = 34, weight = FontWeight.SemiBold)
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(colorResource(R.color.rule)),
                    ) {
                        val barFraction = if (state is LongAudioRecorder.State.Recording) level.coerceIn(0.04f, 1f) else 0f
                        if (barFraction > 0f) {
                            Box(
                                Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(barFraction)
                                    .background(colorResource(R.color.ink)),
                            )
                        }
                    }
                    val statusText = when {
                        busy -> stringResource(R.string.long_record_saving)
                        note != null -> note
                        isPaused -> stringResource(R.string.long_record_paused)
                        state is LongAudioRecorder.State.Recording -> stringResource(R.string.long_record_recording)
                        else -> stringResource(R.string.long_record_ready)
                    }
                    Label(statusText, size = 13, muted = true, lines = 2)
                }

                if (confirmingDiscard) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Label(stringResource(R.string.long_record_discard_confirm), size = 14, muted = true)
                        Row {
                            Action(stringResource(R.string.long_record_keep), onCancelDiscard)
                            Action(stringResource(R.string.long_record_discard), onConfirmDiscard)
                        }
                    }
                } else if (active) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(colorResource(R.color.page))
                                .clickable(enabled = !busy, role = Role.Button, onClick = onTogglePause),
                            contentAlignment = Alignment.Center,
                        ) {
                            Label(
                                stringResource(if (isPaused) R.string.long_record_resume else R.string.long_record_pause),
                                weight = FontWeight.Medium,
                                size = 15,
                            )
                        }
                        Box(
                            Modifier
                                .weight(1.4f)
                                .height(48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(colorResource(R.color.ink))
                                .clickable(enabled = !busy && elapsedMs >= 300L, role = Role.Button, onClick = onSend),
                            contentAlignment = Alignment.Center,
                        ) {
                            Label(
                                stringResource(R.string.long_record_send),
                                inverted = true,
                                weight = FontWeight.SemiBold,
                                size = 15,
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Action(stringResource(R.string.long_record_discard), onRequestDiscard)
                        Action(stringResource(R.string.long_record_save_only)) {
                            if (!busy && elapsedMs >= 300L) onSaveOnly()
                        }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Action(stringResource(R.string.quick_close), onConfirmDiscard)
                        if (micNeedsSettings) {
                            Action(stringResource(R.string.setup_settings), onOpenSettings)
                        } else if (!busy) {
                            Action(stringResource(R.string.long_record_retry), onRetry)
                        }
                    }
                }
            }
        }
    }
}
