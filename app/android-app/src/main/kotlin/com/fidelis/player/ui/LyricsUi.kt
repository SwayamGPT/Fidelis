package com.fidelis.player.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fidelis.library.lyrics.Lyrics
import com.fidelis.library.lyrics.LyricsTiming
import com.fidelis.player.ui.theme.Fx
import com.fidelis.player.ui.theme.fxCard

/**
 * Time-synced lyrics in the style of the big streaming apps: the current line lit and centred,
 * sung lines dimmed, word-by-word highlighting when the file has word timings, a pulse during
 * instrumental breaks, tap a line to jump there.
 */

/** Lyrics for one track, loaded once (off the UI thread); [reload] after enabling online lookup. */
class LyricsHolder { var lyrics by mutableStateOf<Lyrics?>(null); var loaded by mutableStateOf(false); var generation by mutableStateOf(0) }

@Composable
fun rememberLyrics(key: Any?, load: () -> Lyrics?): LyricsHolder {
    val h = remember(key) { LyricsHolder() }
    LaunchedEffect(key, h.generation) {
        h.loaded = false
        h.lyrics = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { load() }.getOrNull() }
        h.loaded = true
    }
    return h
}

/**
 * The playing position, advanced every frame between the player's position reports (which come
 * a few times a second), so highlights land on time. Re-anchors on every report and on seeks.
 */
@Composable
fun rememberSmoothPosition(positionMs: Long, playing: Boolean): MutableLongState {
    val pos = remember { mutableLongStateOf(positionMs) }
    val anchor = remember { longArrayOf(positionMs, System.nanoTime()) }
    LaunchedEffect(positionMs) { anchor[0] = positionMs; anchor[1] = System.nanoTime(); pos.longValue = positionMs }
    LaunchedEffect(playing) {
        if (!playing) { pos.longValue = anchor[0]; return@LaunchedEffect }
        while (true) withFrameNanos { now ->
            // Never run more than one report interval ahead (a stall or pause shows within ~1 s).
            pos.longValue = anchor[0] + ((now - anchor[1]) / 1_000_000L).coerceIn(0L, 1500L)
        }
    }
    return pos
}

/** Compact card under the player: previous, current and next line; opens the full view. */
@Composable
fun LyricsCard(h: LyricsHolder, pos: MutableLongState, online: Boolean, onEnableOnline: () -> Unit, onOpen: () -> Unit) {
    val l = h.lyrics
    Column(Modifier.fillMaxWidth().fxCard(Fx.shape(16)).clip(Fx.shape(16)).clickable(enabled = l != null && l.lines.isNotEmpty(), onClick = onOpen).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("LYRICS", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary, modifier = Modifier.weight(1f))
            if (l != null && l.lines.isNotEmpty()) Text(if (l.synced) "Synced · tap to expand" else "Tap to read", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
        }
        Spacer(Modifier.height(8.dp))
        when {
            !h.loaded -> Text("Looking for lyrics…", color = Fx.c.textSecondary, style = MaterialTheme.typography.bodyMedium)
            l == null || l.lines.isEmpty() -> {
                Text("No lyrics in the file or next to it.", color = Fx.c.textSecondary, style = MaterialTheme.typography.bodyMedium)
                if (!online) TextButton(onClick = onEnableOnline, contentPadding = PaddingValues(0.dp)) { Text("Find lyrics online (LRCLIB)") }
            }
            !l.synced -> Text(l.lines.take(4).joinToString("\n") { it.text }, style = MaterialTheme.typography.bodyLarge, maxLines = 4)
            else -> {
                val cur = l.lineAt(pos.longValue)
                for (i in (cur - 1)..(cur + 1)) {
                    val line = l.lines.getOrNull(i)
                    val text = when { i < 0 -> "" ; line == null -> ""; else -> line.text.ifBlank { "♪" } }
                    Text(text, maxLines = 2,
                        style = if (i == cur) MaterialTheme.typography.titleLarge else MaterialTheme.typography.bodyLarge,
                        fontWeight = if (i == cur) FontWeight.Bold else FontWeight.Normal,
                        color = if (i == cur) Fx.c.onSurface else Fx.c.textTertiary)
                }
            }
        }
    }
}

/** Every line, auto-scrolled; the current line large and lit; tap a line to seek. */
@Composable
fun LyricsLines(l: Lyrics, pos: MutableLongState, onSeek: (Long) -> Unit, modifier: Modifier = Modifier, textSize: Float = 28f) {
    if (!l.synced) {
        LazyColumn(modifier, contentPadding = PaddingValues(vertical = 24.dp)) {
            item { Text("These lyrics are not time-synced.", style = MaterialTheme.typography.labelMedium, color = Fx.c.textTertiary, modifier = Modifier.padding(bottom = 16.dp)) }
            itemsIndexed(l.lines) { _, line -> Text(line.text, fontSize = (textSize * 0.75f).sp, color = Fx.c.onSurface, modifier = Modifier.padding(vertical = 4.dp)) }
        }
        return
    }
    val state = rememberLazyListState()
    val dragged by state.interactionSource.collectIsDraggedAsState()
    var userScrollAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(dragged) { if (dragged) userScrollAt = System.currentTimeMillis() }
    val cur = l.lineAt(pos.longValue)
    BoxWithConstraints(modifier) {
        val offset = with(LocalDensity.current) { -(maxHeight * 0.3f).roundToPx() }
        // Follow the song unless the reader scrolled in the last 3 s.
        LaunchedEffect(cur) {
            if (System.currentTimeMillis() - userScrollAt > 3000 && cur >= 0) state.animateScrollToItem(cur, offset)
        }
        LazyColumn(Modifier.fillMaxSize(), state, contentPadding = PaddingValues(top = maxHeight * 0.3f, bottom = maxHeight * 0.6f)) {
            itemsIndexed(l.lines) { i, line ->
                val active = i == cur
                val past = i < cur
                val ms = com.fidelis.design.Transitions.colour(false)
                val scale by animateFloatAsState(if (active) 1f else 0.94f, tween(ms), label = "scale")
                val colour by animateColorAsState(when { active -> Fx.c.onSurface; past -> Fx.c.textTertiary.copy(alpha = 0.6f); else -> Fx.c.textSecondary }, tween(ms), label = "c")
                val t = pos.longValue
                Box(Modifier.fillMaxWidth().clip(Fx.shape(10)).clickable { line.startMs?.let(onSeek) }.padding(vertical = 8.dp, horizontal = 4.dp)
                    .graphicsLayer { scaleX = scale; scaleY = scale; transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0.5f) }) {
                    if (line.text.isBlank()) {
                        // Instrumental break: dots that fill in as it passes.
                        val p = if (active) LyricsTiming.breakProgress(l, i, t) else if (past) 1f else 0f
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            repeat(3) { k -> Box(Modifier.size((textSize * 0.4f).dp).clip(CircleShape).background(if (p > k / 3f) Fx.c.onSurface else Fx.c.textTertiary.copy(alpha = 0.5f))) }
                        }
                    } else if (active && line.words.isNotEmpty()) {
                        val w = l.wordAt(i, t)
                        Text(buildAnnotatedString {
                            line.words.forEachIndexed { k, word ->
                                withStyle(SpanStyle(color = if (k <= w) Fx.c.onSurface else Fx.c.textSecondary.copy(alpha = 0.55f))) { append(word.text) }
                                if (k < line.words.lastIndex) append(" ")
                            }
                        }, fontSize = textSize.sp, fontWeight = FontWeight.Bold, lineHeight = (textSize * 1.25f).sp)
                    } else Text(line.text, fontSize = textSize.sp, fontWeight = FontWeight.Bold, color = colour, lineHeight = (textSize * 1.25f).sp)
                }
            }
        }
    }
}

/** Full-screen lyrics over the page: title, every line, the backdrop tinted by the accent. */
@Composable
fun LyricsFullView(l: Lyrics, pos: MutableLongState, title: String, artist: String, onSeek: (Long) -> Unit, onClose: () -> Unit, textSize: Float = 28f) {
    val accent = MaterialTheme.colorScheme.primary
    Box(Modifier.fillMaxSize().background(Fx.c.background).background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(accent.copy(alpha = 0.28f), Fx.c.background, Fx.c.background)))
        .clickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null) {}) {
        Column(Modifier.fillMaxSize().padding(horizontal = Fx.t.spacing.page.dp)) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    Text(artist, style = MaterialTheme.typography.bodySmall, color = accent, maxLines = 1)
                }
                TextButton(onClick = onClose) { Text("Close") }
            }
            LyricsLines(l, pos, onSeek, Modifier.weight(1f).fillMaxWidth(), textSize)
            Text("Lyrics: ${l.source}", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary, modifier = Modifier.padding(vertical = 8.dp))
        }
    }
}
