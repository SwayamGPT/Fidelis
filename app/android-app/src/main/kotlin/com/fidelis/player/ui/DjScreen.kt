package com.fidelis.player.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.dj.Controls
import com.fidelis.dj.SessionKind
import com.fidelis.player.dj.DjController
import com.fidelis.player.service.PlayerService
import com.fidelis.player.service.PlayerUiState
import com.fidelis.player.ui.theme.Fx
import com.fidelis.player.ui.theme.fxCard

/**
 * The DJ (spec §13): start a session, see why each track was picked, skip a segment, steer with three
 * controls, and look back at past sessions and how they went. Works with no model.
 */
@Composable
fun DjScreen(svc: PlayerService, ui: PlayerUiState, onBack: () -> Unit) {
    val d by DjController.ui.collectAsState()
    var kind by remember { mutableStateOf(d.kind) }
    var exploratory by remember { mutableStateOf(d.controls.exploratory.toFloat()) }
    var energetic by remember { mutableStateOf(d.controls.energetic.toFloat()) }
    var varied by remember { mutableStateOf(d.controls.varied.toFloat()) }
    val current = ui.queue.getOrNull(ui.index)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { PageHeader("DJ", onBack) }
        if (!d.enabled) {
            item {
                Text("The DJ is off. It builds sessions from your own library and explains each pick; nothing leaves this phone.", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                Button(onClick = { DjController.setEnabled(true) }, shape = Fx.pill) { Text("Turn on the DJ") }
            }
            return@LazyColumn
        }
        item {
            Text("SESSION", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (k in listOf(SessionKind.MIX, SessionKind.DISCOVERY, SessionKind.LIVE)) FilterChip(kind == k, { kind = k }, { Text(k.name.lowercase().replaceFirstChar { it.uppercase() }) })
            }
            if (current != null) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(kind == SessionKind.ARTIST, { kind = SessionKind.ARTIST }, { Text("This artist") })
                FilterChip(kind == SessionKind.ALBUM, { kind = SessionKind.ALBUM }, { Text("This album") })
            }
        }
        item {
            val m by com.fidelis.player.dj.DjModelController.ui.collectAsState()
            if (m.installed.isNotEmpty()) {
                var req by remember { mutableStateOf("") }
                androidx.compose.material3.OutlinedTextField(req, { req = it.take(500) }, label = { Text("Ask the DJ (e.g. \"calm, around 90 BPM\")") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    androidx.compose.material3.TextButton(enabled = req.isNotBlank(), onClick = { com.fidelis.player.dj.DjModelController.request(req) { items, id -> DjController.started(items, id, svc.playDj(items, id)) } }) { Text("Play this") }
                    if (m.offlineIdeas || m.onlineIdeas) androidx.compose.material3.TextButton(onClick = { com.fidelis.player.dj.DjModelController.findIdeas() }) { Text("New ideas") }
                }
            }
            m.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.warning) }
            m.intro?.let { Text("Up next: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
            m.introNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary) }
            for (idea in m.ideas) IdeaRow("${idea.suggestion.artist}${idea.suggestion.title?.let { " · $it" } ?: ""}", ideaStage(idea.stage, idea.where), idea.suggestion.reason)
            Control("Familiar", "Exploratory", exploratory) { exploratory = it }
            Control("Relaxed", "Energetic", energetic) { energetic = it }
            Control("Smooth", "Varied", varied) { varied = it }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val seed = current?.let { q -> seedFor(kind, q.id) }
                    DjController.start(kind, seed, Controls(exploratory.toDouble(), energetic.toDouble(), varied.toDouble())) { items, id -> DjController.started(items, id, svc.playDj(items, id)) }
                }, shape = Fx.pill) { Text(if (d.sessionId == null) "Start" else "New session") }
                if (d.sessionId != null) OutlinedButton(onClick = { DjController.skipSegment { svc.replaceUpcoming(it) } }, shape = Fx.pill) { Text("Skip segment") }
            }
            if (d.startsAfterCurrent) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("The session starts after this song.", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, modifier = Modifier.weight(1f))
                androidx.compose.material3.TextButton(onClick = { DjController.playWaitingNow { items, id -> svc.playDj(items, id, now = true) } }) { Text("Play now") }
            }
            d.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.warning) }
            if (d.queued > 0) Text("Still learning your library: ${d.analysed} of ${d.analysed + d.queued} tracks measured. Tempo, key and energy reasons appear as they are.",
                style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
        }
        val segments = d.picks.groupBy { it.segment }
        for ((seg, picks) in segments) {
            item { SegmentCard(seg, picks.map { "${it.artist} · ${it.title}" to it.reasons }) }
        }
        if (d.past.isNotEmpty()) {
            item { Text("PAST SESSIONS", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary) }
            items(d.past, key = { it.id }) { s ->
                Column(Modifier.fillMaxWidth().fxCard(Fx.shape(12)).padding(12.dp)) {
                    Text("${s.kind.lowercase().replaceFirstChar { it.uppercase() }} · ${java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(s.startedAt))}", style = MaterialTheme.typography.bodyMedium)
                    val played = s.tracks.count { it.second != null }
                    val skipped = s.tracks.count { it.second == "SKIPPED" }
                    Text("${s.tracks.size} picked · $played played · $skipped skipped", style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
                }
            }
        }
    }
}

/** One DJ segment: each pick with the reasons it was chosen (also rendered by the screenshot tests). */
@Composable
fun SegmentCard(seg: Int, picks: List<Pair<String, List<String>>>) {
    Column(Modifier.fillMaxWidth().fxCard(Fx.shape(16)).padding(14.dp)) {
        Text("SEGMENT ${seg + 1}", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
        for ((track, reasons) in picks) {
            Spacer(Modifier.height(8.dp))
            Text(track, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(reasons.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}

/** A new-song idea at the stage it really reached (spec §15). */
@Composable
fun IdeaRow(title: String, stage: String, reason: String?) {
    Text(title, style = MaterialTheme.typography.bodyMedium)
    Text(listOfNotNull(stage, reason).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
}

fun ideaStage(stage: com.fidelis.djmodel.IdeaStage, where: String?): String = when (stage) {
    com.fidelis.djmodel.IdeaStage.SUGGESTED_NOT_CHECKED -> "Suggested · not checked"
    com.fidelis.djmodel.IdeaStage.SEARCHED_NOT_FOUND -> "Searched · not found"
    com.fidelis.djmodel.IdeaStage.FOUND_IN_SEARCH -> "Found in search · $where"
    com.fidelis.djmodel.IdeaStage.SOURCE_AVAILABLE -> "Available · $where"
}

@Composable
private fun Control(left: String, right: String, v: Float, set: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(left, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(0.25f))
        Slider(v, set, valueRange = -1f..1f, modifier = Modifier.weight(0.5f))
        Text(right, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(0.25f))
    }
}

/** The artist or album of the playing track, for "This artist" / "This album" sessions. */
private fun seedFor(kind: SessionKind, path: String): Long? {
    if (kind != SessionKind.ARTIST && kind != SessionKind.ALBUM) return null
    return runCatching {
        val t = DjController.store.tracks().firstOrNull { tr -> DjController.store.lib.db.filesQueries.fileById(tr.fileId).executeAsOneOrNull()?.path == path } ?: return null
        if (kind == SessionKind.ARTIST) t.artistId else t.releaseId
    }.getOrNull()
}
