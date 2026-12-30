package com.fidelis.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.desktop.AppState
import com.fidelis.desktop.DesktopApp
import com.fidelis.hub.api.DownloadDto
import java.util.Locale

/** Acquisition: you name a recording, the hub finds, verifies and imports a FLAC. Uncertain matches wait for your pick. */
@Composable
fun AcquirePane(app: DesktopApp, st: AppState, modifier: Modifier) {
    var artist by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var album by remember { mutableStateOf("") }
    var mbid by remember { mutableStateOf("") }
    Column(modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (st.downloads == null) { Text("Acquisition runs in the Fidelis hub. Start the hub service to use it."); return@Column }
        Text("Get a FLAC", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(artist, { artist = it }, label = { Text("Artist") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(title, { title = it }, label = { Text("Title") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(album, { album = it }, label = { Text("Album (optional)") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(mbid, { mbid = it }, label = { Text("MusicBrainz recording ID (optional)") }, singleLine = true, modifier = Modifier.weight(1f))
            Button(onClick = { app.requestDownload(artist, title, album, mbid); title = ""; mbid = "" }, enabled = artist.isNotBlank() && title.isNotBlank()) { Text("Request") }
        }
        Text("Identity comes from MusicBrainz. Files are verified (frame CRCs, MD5, duration) before they enter the library. Only acquire music you have the right to.",
            style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
        st.downloadError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        HorizontalDivider()
        val downloads = st.downloads.orEmpty() // a local copy: the state class lives in :desktop-core
        if (downloads.isEmpty()) Text("No requests yet.", style = MaterialTheme.typography.bodySmall)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(downloads.sortedByDescending { it.updatedAt }, key = { it.id }) { d -> DownloadRow(d, { c -> app.selectCandidate(d.id, c) }, { app.cancelDownload(d.id) }) }
        }
    }
}

@Composable
private fun DownloadRow(d: DownloadDto, onSelect: (String) -> Unit, onCancel: () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${d.artist} — ${d.title}" + (d.album?.let { " ($it)" } ?: ""), fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(d.state, color = stateColor(d.state), style = MaterialTheme.typography.labelLarge)
            if (d.state !in FINAL) TextButton(onClick = onCancel) { Text("Cancel") }
        }
        d.error?.let { Text(it + if (d.attempts > 1) " · attempt ${d.attempts}" else "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        if (d.state == "AwaitingSelection") {
            Text("Not sure which file is right: choose one, or cancel.", style = MaterialTheme.typography.bodySmall)
            d.candidates.forEach { c ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 12.dp)) {
                    Text("%.2f".format(Locale.ROOT, c.score), Modifier.width(48.dp), style = MaterialTheme.typography.bodySmall)
                    Column(Modifier.weight(1f)) {
                        Text(c.filename.substringAfterLast('\\').substringAfterLast('/'), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(listOfNotNull(c.user, c.format, c.durationMs?.let(::formatMs), "%.1f MB".format(Locale.ROOT, c.sizeBytes / 1e6)).joinToString(" · ") +
                            if (c.reasons.isNotEmpty()) " · " + c.reasons.joinToString(", ") else "", style = MaterialTheme.typography.labelSmall, color = Fx.c.textSecondary)
                    }
                    TextButton(onClick = { onSelect(c.id) }) { Text("Use this") }
                }
            }
        }
    }
}

private val FINAL = setOf("Available", "NotFound", "Rejected", "Failed")
@androidx.compose.runtime.Composable
private fun stateColor(s: String) = when (s) {
    "Available" -> Fx.c.success
    "NotFound", "Rejected", "Failed" -> Fx.c.error
    "AwaitingSelection" -> Fx.c.warning
    else -> Color.Unspecified
}
