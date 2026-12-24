package com.fidelis.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.fidelis.desktop.DesktopApp


import com.fidelis.dj.Controls
import com.fidelis.dj.SessionKind

/** The DJ page (spec §13): sessions with a reason for each pick, three controls, skip segment, past sessions. */
@Composable
fun DjPage(app: DesktopApp) {
    val d by app.dj.ui.collectAsState()
    val p = app.player
    val pui = p?.ui?.collectAsState()?.value
    var kind by remember { mutableStateOf(d.kind) }
    var exploratory by remember { mutableStateOf(d.controls.exploratory.toFloat()) }
    var energetic by remember { mutableStateOf(d.controls.energetic.toFloat()) }
    var varied by remember { mutableStateOf(d.controls.varied.toFloat()) }
    val current = pui?.queue?.getOrNull(pui.index)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(Fx.t.spacing.page.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("DJ", style = MaterialTheme.typography.headlineMedium) }
        if (!d.enabled) {
            item {
                Text("The DJ is off. It builds sessions from your own library and explains each pick; nothing leaves this PC.")
                Spacer(Modifier.height(8.dp))
                Button(onClick = { app.dj.setEnabled(true) }, shape = Fx.pill) { Text("Turn on the DJ") }
            }
            return@LazyColumn
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (k in listOf(SessionKind.MIX, SessionKind.DISCOVERY, SessionKind.LIVE)) FilterChip(kind == k, { kind = k }, { Text(k.name.lowercase().replaceFirstChar { it.uppercase() }) })
                if (current != null) {
                    FilterChip(kind == SessionKind.ARTIST, { kind = SessionKind.ARTIST }, { Text("This artist") })
                    FilterChip(kind == SessionKind.ALBUM, { kind = SessionKind.ALBUM }, { Text("This album") })
                }
            }
        }
        item {
            val m by app.djModel.ui.collectAsState()
            Column(Modifier.widthIn(max = 700.dp)) {
                if (m.installed.isNotEmpty()) {
                    var req by remember { mutableStateOf("") }
                    androidx.compose.material3.OutlinedTextField(req, { req = it.take(500) }, label = { Text("Ask the DJ (e.g. \"calm, around 90 BPM\")") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(enabled = req.isNotBlank(), onClick = { app.djModel.request(req) { tracks, id -> p?.playQueue(tracks, 0, id) } }) { Text("Play this") }
                        if (m.offlineIdeas || m.onlineIdeas) TextButton(onClick = { app.djModel.findIdeas() }) { Text("New ideas") }
                    }
                }
                m.message?.let { Text(it, color = Fx.c.warning) }
                m.intro?.let { Text("Up next: $it", color = MaterialTheme.colorScheme.primary) }
                m.introNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary) }
                for (idea in m.ideas) {
                    val stage = when (idea.stage) {
                        com.fidelis.djmodel.IdeaStage.SUGGESTED_NOT_CHECKED -> "Suggested · not checked"
                        com.fidelis.djmodel.IdeaStage.SEARCHED_NOT_FOUND -> "Searched · not found"
                        com.fidelis.djmodel.IdeaStage.FOUND_IN_SEARCH -> "Found in search · ${idea.where}"
                        com.fidelis.djmodel.IdeaStage.SOURCE_AVAILABLE -> "Available · ${idea.where}"
                    }
                    Text("${idea.suggestion.artist}${idea.suggestion.title?.let { " · $it" } ?: ""} — ${listOfNotNull(stage, idea.suggestion.reason).joinToString(" · ")}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            Column(Modifier.widthIn(max = 600.dp)) {
                Control("Familiar", "Exploratory", exploratory) { exploratory = it }
                Control("Relaxed", "Energetic", energetic) { energetic = it }
                Control("Smooth", "Varied", varied) { varied = it }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    app.dj.start(kind, current?.key, Controls(exploratory.toDouble(), energetic.toDouble(), varied.toDouble())) { tracks, id -> p?.playQueue(tracks, 0, id) }
                }, shape = Fx.pill) { Text(if (d.sessionId == null) "Start" else "New session") }
                if (d.sessionId != null) OutlinedButton(onClick = { app.dj.skipSegment { p?.replaceUpcoming(it) } }, shape = Fx.pill) { Text("Skip segment") }
            }
            d.message?.let { Text(it, color = Fx.c.warning) }
            if (d.queued > 0) Text("Still learning your library: ${d.analysed} of ${d.analysed + d.queued} tracks measured. Tempo, key and energy reasons appear as they are.",
                style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
        }
        for ((seg, picks) in d.picks.groupBy { it.segment }) item {
            Column(Modifier.widthIn(max = 900.dp).fillMaxWidth().fxCard(Fx.shape(16)).padding(16.dp)) {
                Text("SEGMENT ${seg + 1}", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary)
                for (pk in picks) {
                    Spacer(Modifier.height(8.dp))
                    Text("${pk.artist} · ${pk.title}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(pk.reasons.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
        if (d.past.isNotEmpty()) {
            item { Text("PAST SESSIONS", style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary) }
            items(d.past, key = { it.id }) { s ->
                Text("${s.kind.lowercase().replaceFirstChar { it.uppercase() }} · ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(s.startedAt))} · ${s.picked} picked, ${s.played} played, ${s.skipped} skipped",
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun Control(left: String, right: String, v: Float, set: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(left, modifier = Modifier.widthIn(min = 100.dp)); Slider(v, set, valueRange = -1f..1f, modifier = Modifier.weight(1f)); Text(right, modifier = Modifier.widthIn(min = 100.dp))
    }
}

/** Settings → DJ. */
@Composable
fun DjSettingsUi(app: DesktopApp) {
    val d by app.dj.ui.collectAsState()
    SettingRow("DJ", "Sessions from your own library, with a reason for each pick. Works offline; nothing leaves this PC. Off by default.") { Switch(d.enabled, { app.dj.setEnabled(it) }) }
    if (d.enabled) SettingRow("Analysis", "Tempo, key and energy, measured in the background while playback is stable: ${d.analysed} done, ${d.queued} waiting${if (d.failed > 0) ", ${d.failed} unreadable" else ""}.") {}
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { app.dj.clearSessions() }) { Text("Clear DJ sessions") }
        TextButton(onClick = { app.dj.clearAnalysis() }) { Text("Clear analysis") }
    }
}

/** Settings → Privacy (C14). */
@Composable
fun PrivacySettingsUi(app: DesktopApp) {
    val d by app.dj.ui.collectAsState()
    SettingRow("Listening history", "What you play, skip and finish, kept only on this PC. Off: nothing new is recorded and the DJ uses your library's tags only.") { Switch(d.historyOn, { app.dj.setHistoryOn(it) }) }
    SettingRow("Keep history for", null) {
        Choice(d.retentionDays, listOf(182, 365, 730, 1825, null), { when (it) { null -> "Forever"; 182 -> "6 months"; 365 -> "1 year"; 730 -> "2 years"; else -> "5 years" } }) { app.dj.setRetention(it) }
    }
    var confirm by remember { mutableStateOf(false) }
    if (!confirm) TextButton(onClick = { confirm = true }) { Text("Forget listening history", color = Fx.c.error) }
    else Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Deletes history, your taste profile and DJ sessions. Analysis is kept.", modifier = Modifier.weight(1f))
        TextButton(onClick = { app.dj.forgetHistory(); confirm = false }) { Text("Forget", color = Fx.c.error) }
        TextButton(onClick = { confirm = false }) { Text("Cancel") }
    }
}

/** Settings → DJ model (optional): download, size, remove; ideas; spoken intros; remove model data. */
@Composable
fun DjModelSettingsUi(app: DesktopApp) {
    val m by app.djModel.ui.collectAsState()
    val c = app.djModel
    SettingRow("Model", when {
        !m.runtimeIncluded -> "The model runtime is not included in this build."
        m.offered.isEmpty() -> "No model is available for this PC in this version yet. The DJ works fully without one."
        else -> "Plain-language requests, intros and new-song ideas from a model that runs on this PC."
    }) {}
    for (e in m.offered) SettingRow(e.name + if (e.optIn) " (opt-in)" else "", "${"%.1f".format(java.util.Locale.ROOT, e.bytes / 1e9)} GB · ${e.licence}" + if (e.nonCommercial) " · non-commercial use only" else "") {
        when {
            m.downloading == e.id -> Text("${(m.progress * 100).toInt()} %")
            e.id in m.installed -> TextButton(onClick = { c.remove(e) }) { Text("Remove") }
            else -> TextButton(onClick = { c.download(e) }) { Text("Download") }
        }
    }
    SettingRow("Offline ideas", "Suggestions from the model alone, marked \"not checked\".") { Switch(m.offlineIdeas, { c.setOfflineIdeas(it) }) }
    SettingRow("Online ideas", "Sends artist and title searches to Soulseek and the Internet Archive (at most 5 per request).") { Switch(m.onlineIdeas, { c.setOnlineIdeas(it) }) }
    SettingRow("Spoken intros", "Between tracks, with an installed Windows voice, only when Fidelis does not have exclusive use of your DAC.") { Switch(m.spokenIntros, { c.setSpokenIntros(it) }) }
    m.message?.let { Text(it, color = Fx.c.warning) }
    TextButton(onClick = { c.removeAll() }) { Text("Remove model data", color = Fx.c.error) }
}
