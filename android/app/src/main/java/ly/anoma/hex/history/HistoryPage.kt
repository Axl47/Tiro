package ly.anoma.hex.history

import android.content.ClipboardManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.util.Locale
import kotlinx.coroutines.delay
import ly.anoma.hex.Action
import ly.anoma.hex.Card
import ly.anoma.hex.Label
import ly.anoma.hex.R
import ly.anoma.hex.Rule
import ly.anoma.hex.Toggle
import ly.anoma.hex.inter
import ly.anoma.hex.keyboard.hexClip
import ly.anoma.hex.speech.DictationAudio

/** Single-instance MediaPlayer controller scoped to [HistoryPage]. */
private class HistoryAudioPlayer {
    private var mediaPlayer: MediaPlayer? = null
    var activeId by mutableStateOf<String?>(null)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var positionMs by mutableIntStateOf(0)
        private set
    var durationMs by mutableIntStateOf(0)
        private set

    fun toggle(entryId: String, file: File) {
        if (activeId == entryId && mediaPlayer != null) {
            val mp = mediaPlayer!!
            if (mp.isPlaying) {
                mp.pause()
                isPlaying = false
            } else {
                mp.start()
                isPlaying = true
            }
            return
        }
        stop()
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            mp.setDataSource(file.absolutePath)
            mp.prepare()
            mp.setOnCompletionListener {
                isPlaying = false
                positionMs = 0
                activeId = null
                releasePlayer()
            }
            mp.start()
            mediaPlayer = mp
            activeId = entryId
            durationMs = mp.duration.coerceAtLeast(1)
            positionMs = 0
            isPlaying = true
        } catch (_: Throwable) {
            runCatching { mp.release() }
            stop()
        }
    }

    fun poll() {
        val mp = mediaPlayer ?: return
        if (isPlaying) {
            positionMs = runCatching { mp.currentPosition }.getOrDefault(positionMs)
        }
    }

    fun stopIf(entryId: String) {
        if (activeId == entryId) stop()
    }

    fun stop() {
        isPlaying = false
        positionMs = 0
        durationMs = 0
        activeId = null
        releasePlayer()
    }

    private fun releasePlayer() {
        val mp = mediaPlayer ?: return
        mediaPlayer = null
        runCatching {
            if (mp.isPlaying) mp.stop()
        }
        runCatching { mp.release() }
    }
}

@Composable
internal fun HistoryPage() {
    val context = LocalContext.current
    val revision by DictationHistory.revision.collectAsState()
    val entries = remember(revision) { DictationHistory.list(context) }
    val saveAudio = remember(revision) { DictationHistory.saveAudioEnabled(context) }
    var query by remember { mutableStateOf("") }
    var confirmingClear by remember { mutableStateOf(false) }
    var copiedId by remember { mutableStateOf<String?>(null) }

    val player = remember { HistoryAudioPlayer() }
    DisposableEffect(Unit) {
        onDispose { player.stop() }
    }
    LaunchedEffect(player.activeId, player.isPlaying) {
        while (player.isPlaying) {
            player.poll()
            delay(100)
        }
    }
    LaunchedEffect(copiedId) {
        if (copiedId != null) {
            delay(1500)
            copiedId = null
        }
    }

    val filtered = remember(entries, query) {
        val needle = query.trim()
        if (needle.isEmpty()) entries
        else entries.filter { e ->
            e.text.contains(needle, ignoreCase = true) ||
                e.language.equals(needle, ignoreCase = true) ||
                (e.audioOnly && "audio".contains(needle, ignoreCase = true))
        }
    }

    // Top controls card: Save audio toggle + Clear all.
    Card {
        Toggle(
            title = stringResource(R.string.history_save_audio),
            note = stringResource(R.string.history_save_audio_detail),
            on = saveAudio,
            noteLines = 3,
        ) { enabled ->
            DictationHistory.setSaveAudioEnabled(context, enabled)
        }
        if (entries.isNotEmpty()) {
            Rule()
            if (confirmingClear) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Label(stringResource(R.string.history_clear_confirm), size = 14, muted = true)
                    Row {
                        Action(stringResource(R.string.history_cancel)) { confirmingClear = false }
                        Action(stringResource(R.string.history_clear)) {
                            player.stop()
                            DictationHistory.clear(context)
                            confirmingClear = false
                            query = ""
                        }
                    }
                }
            } else {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { confirmingClear = true }
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Label(stringResource(R.string.history_clear_all), weight = FontWeight.Medium)
                }
            }
        }
    }

    // Search filter when history has entries.
    if (entries.isNotEmpty()) {
        val ink = colorResource(R.color.ink)
        Card {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    textStyle = TextStyle(color = ink, fontFamily = inter, fontSize = 15.sp),
                    cursorBrush = SolidColor(ink),
                    decorationBox = { field ->
                        Box {
                            if (query.isEmpty()) Label(stringResource(R.string.history_search_hint), size = 15, muted = true)
                            field()
                        }
                    },
                )
                if (query.isNotEmpty()) {
                    Box(
                        Modifier
                            .size(28.dp)
                            .clickable(role = Role.Button) { query = "" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            painterResource(R.drawable.ic_cancel),
                            stringResource(R.string.home_clear),
                            Modifier.size(16.dp),
                            colorFilter = ColorFilter.tint(colorResource(R.color.quiet)),
                        )
                    }
                }
            }
        }
    }

    if (filtered.isEmpty()) {
        Card {
            Box(Modifier.fillMaxWidth().padding(20.dp)) {
                Label(
                    stringResource(if (entries.isEmpty()) R.string.history_empty else R.string.history_no_matches),
                    size = 14,
                    muted = true,
                    lines = 3,
                )
            }
        }
        return
    }

    for (entry in filtered) {
        val audioFile = remember(entry.id, entry.audioFile) { DictationHistory.audioFile(context, entry) }
        val isActive = player.activeId == entry.id
        val isPlayingThis = isActive && player.isPlaying
        val metaParts = buildList {
            add(DictationHistory.formatTimestamp(entry.timestampMs))
            if (entry.durationMs > 0L) add(DictationHistory.formatDuration(entry.durationMs))
            if (entry.language.isNotEmpty()) add(entry.language.uppercase(Locale.US))
            if (entry.audioOnly) add(stringResource(R.string.history_audio_clip))
        }

        Card {
            Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 4.dp)) {
                Label(metaParts.joinToString(" · "), size = 12, muted = true)
                if (entry.text.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    SelectionContainer {
                        Label(entry.text, size = 15, lines = Int.MAX_VALUE)
                    }
                }
                if (audioFile != null) {
                    Spacer(Modifier.height(10.dp))
                    val totalMs = if (isActive && player.durationMs > 0) player.durationMs.toLong()
                    else entry.durationMs.coerceAtLeast(1000L)
                    val progress = if (isActive && totalMs > 0L) {
                        (player.positionMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colorResource(R.color.page))
                            .clickable(role = Role.Button) { player.toggle(entry.id, audioFile) }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(colorResource(R.color.ink)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                painterResource(if (isPlayingThis) R.drawable.ic_pause else R.drawable.ic_play),
                                stringResource(if (isPlayingThis) R.string.history_pause else R.string.history_play),
                                Modifier.size(14.dp),
                                colorFilter = ColorFilter.tint(colorResource(R.color.page)),
                            )
                        }
                        Box(
                            Modifier
                                .weight(1f)
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(colorResource(R.color.rule)),
                        ) {
                            if (progress > 0f) {
                                Box(
                                    Modifier
                                        .fillMaxHeight()
                                        .fillMaxWidth(progress)
                                        .background(colorResource(R.color.ink)),
                                )
                            }
                        }
                        val timeText = if (isActive) {
                            "${DictationHistory.formatDuration(player.positionMs.toLong())} / ${DictationHistory.formatDuration(totalMs)}"
                        } else {
                            DictationHistory.formatDuration(totalMs)
                        }
                        Label(timeText, size = 12, muted = true)
                    }
                }
            }
            Row(Modifier.padding(horizontal = 4.dp)) {
                if (entry.text.isNotEmpty()) {
                    Action(stringResource(if (copiedId == entry.id) R.string.home_copied else R.string.home_copy)) {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(hexClip(context.getString(R.string.app_name), entry.text))
                        copiedId = entry.id
                    }
                }
                if (audioFile != null) {
                    Action(stringResource(R.string.history_share_audio)) {
                        val uri = DictationHistory.audioUri(context, entry) ?: return@Action
                        runCatching {
                            context.startActivity(
                                DictationAudio.shareIntent(uri, context.getString(R.string.keyboard_share_audio)),
                            )
                        }
                    }
                }
                Action(stringResource(R.string.history_delete)) {
                    player.stopIf(entry.id)
                    DictationHistory.delete(context, entry.id)
                }
            }
        }
    }
}
