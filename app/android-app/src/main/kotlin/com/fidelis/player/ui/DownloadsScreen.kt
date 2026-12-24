package com.fidelis.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.acquisition.States
import com.fidelis.hub.api.DownloadDto
import com.fidelis.player.acquire.AcquireController
import com.fidelis.player.acquire.AcquireUi
import com.fidelis.player.ui.theme.Fx
import com.fidelis.player.ui.theme.fxCard

@Composable
fun DownloadsScreen(acq: AcquireUi, advanced: Boolean = false, play: (List<com.fidelis.playback.QueueItem>) -> Unit = {}) {
    val list = acq.downloads.sortedWith(compareBy<DownloadDto> { it.state in States.TERMINAL }.thenByDescending { it.updatedAt })
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item { ScreenTitle("Downloads", if (acq.activeDownloads > 0) "${acq.activeDownloads} in progress" else null) }
        item { AccountCard(acq, advanced) }
        item { TorrentSection(play) }
        if (list.isEmpty()) item {
            Text("Nothing downloaded yet. Find an album in Search; it lands in Music/Fidelis after a full decode and MD5 check.",
                style = MaterialTheme.typography.bodyMedium, color = Fx.c.textSecondary, modifier = Modifier.padding(24.dp))
        }
        items(list, key = { it.id }) { d -> DownloadRow(d) }
    }
}

@Composable
private fun AccountCard(acq: AcquireUi, advanced: Boolean) {
    if (acq.username == null) return
    Column(Modifier.fillMaxWidth().padding(16.dp, 4.dp, 16.dp, 12.dp).fxCard(Fx.shape(18)).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(9.dp).background(if (acq.connected) Fx.c.success else Fx.c.warning, CircleShape))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(acq.username, style = MaterialTheme.typography.titleMedium)
                Text("Soulseek · ${acq.status}", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
            }
            TextButton(onClick = { AcquireController.signOut() }) { Text("Sign out", color = Fx.c.textSecondary) }
        }
        Spacer(Modifier.height(10.dp))
        // One plain line; the details (peer counts, connection log) are in Settings → Advanced.
        Text(when {
            acq.sharing -> "Sharing ${acq.sharedFiles} files"
            acq.conditions.metered && acq.mobileDataAllowed -> "On mobile data (you allowed downloads); sharing waits for Wi-Fi"
            acq.conditions.metered -> "On mobile data: downloads ask first, sharing waits for Wi-Fi"
            else -> "Sharing ${acq.conditions.sharingNote}"
        }, style = MaterialTheme.typography.bodySmall, color = if (acq.sharing) Fx.c.success else Fx.c.textSecondary)
        if (advanced && acq.diagnostics.isNotEmpty()) Text("Diagnostics: ${acq.diagnostics}", style = MaterialTheme.typography.labelMedium, color = Fx.c.textTertiary, modifier = Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun label(d: DownloadDto): Pair<String, Color> = when (d.state) {
    States.SEARCHING -> (if (d.error != null) "Retrying: ${d.error}" else "Looking for the best source") to Fx.c.textSecondary
    States.CANDIDATES_FOUND -> "Choosing a source" to Fx.c.textSecondary
    States.AWAITING_SELECTION -> "Pick a source" to Fx.c.warning
    States.DOWNLOADING -> when {
        d.error == "waiting for Wi-Fi" -> "Waiting for Wi-Fi" to Fx.c.warning
        d.bytes > 0 && (d.sizeBytes ?: 0) > 0 -> "Downloading ${d.bytes * 100 / d.sizeBytes!!}% · ${mb(d.bytes)} of ${mb(d.sizeBytes!!)}" to Fx.c.onSurface
        d.error != null -> "Waiting: ${d.error}" to Fx.c.textSecondary
        else -> "Asking the sender" to Fx.c.textSecondary
    }
    States.VERIFYING -> (if (d.format == null || d.format == "FLAC") "Checking: full decode, frame CRCs, MD5" else "Checking: full decode and structural checks") to Fx.c.onSurface
    States.METADATA_MATCHING -> ("Tagging" + (d.quality?.let { " · $it" } ?: "")) to Fx.c.onSurface
    States.IMPORTING -> "Adding to your library" to Fx.c.onSurface
    States.AVAILABLE -> ("In your library ✓" + (d.quality?.let { " · $it" } ?: "")) to
        (if (d.quality == null || d.quality!!.startsWith("Verified")) Fx.c.success else Fx.c.warning)
    States.NOT_FOUND -> "Not found${d.error?.let { ": $it" } ?: ""}" to Fx.c.error
    States.REJECTED -> (if (d.error == "cancelled") "Cancelled" else "Rejected: ${d.error}") to Fx.c.textTertiary
    else -> "Failed: ${d.error ?: "unknown error"}" to Fx.c.error
}

@Composable
private fun DownloadRow(d: DownloadDto) {
    val (text, color) = label(d)
    val active = d.state !in States.TERMINAL
    Column(Modifier.fillMaxWidth().padding(20.dp, 10.dp, 8.dp, 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AlbumArt(d.artist, d.album, d.album ?: d.title, Fx.shape(8), Modifier.size(44.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(d.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(listOfNotNull(d.artist, d.album, if (d.provider == "torrent") "BitTorrent" else "Soulseek", d.format).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(text, style = MaterialTheme.typography.bodySmall, color = color, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (active) TextButton(onClick = { AcquireController.cancel(d.id) }) { Text("Cancel", color = Fx.c.textSecondary) }
        }
        if (d.state == States.DOWNLOADING && (d.sizeBytes ?: 0) > 0 && d.bytes > 0) LinearProgressIndicator(
            progress = { (d.bytes.toFloat() / d.sizeBytes!!).coerceIn(0f, 1f) }, color = MaterialTheme.colorScheme.primary, trackColor = Fx.c.surface,
            modifier = Modifier.fillMaxWidth().padding(start = 56.dp, end = 12.dp, top = 6.dp).height(3.dp), drawStopIndicator = {})
        else if (d.state in setOf(States.VERIFYING, States.METADATA_MATCHING, States.IMPORTING)) LinearProgressIndicator(
            color = MaterialTheme.colorScheme.primary, trackColor = Fx.c.surface, modifier = Modifier.fillMaxWidth().padding(start = 56.dp, end = 12.dp, top = 6.dp).height(3.dp))
        if (d.state == States.AWAITING_SELECTION) d.candidates.forEach { c ->
            Row(Modifier.fillMaxWidth().padding(start = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(c.filename, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(c.user, c.format, "score %.0f".format(c.score)).joinToString(" · ") + (if (c.reasons.isNotEmpty()) " · " + c.reasons.joinToString(", ") else ""),
                        style = MaterialTheme.typography.labelMedium, color = Fx.c.textTertiary, maxLines = 2)
                }
                TextButton(onClick = { AcquireController.select(d.id, c.id) }) { Text("Use") }
            }
        }
    }
}
