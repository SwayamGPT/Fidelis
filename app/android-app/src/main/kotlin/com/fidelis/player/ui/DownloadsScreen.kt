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

@Composable
fun DownloadsScreen(acq: AcquireUi) {
    val list = acq.downloads.sortedWith(compareBy<DownloadDto> { it.state in States.TERMINAL }.thenByDescending { it.updatedAt })
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item { ScreenTitle("Downloads", if (acq.activeDownloads > 0) "${acq.activeDownloads} in progress" else null) }
        item { AccountCard(acq) }
        if (list.isEmpty()) item {
            Text("Nothing downloaded yet. Find an album in Search; it lands in Music/Fidelis after a full decode and MD5 check.",
                style = MaterialTheme.typography.bodyMedium, color = Fx.TextDim, modifier = Modifier.padding(24.dp))
        }
        items(list, key = { it.id }) { d -> DownloadRow(d) }
    }
}

@Composable
private fun AccountCard(acq: AcquireUi) {
    if (acq.username == null) return
    Column(Modifier.fillMaxWidth().padding(16.dp, 4.dp, 16.dp, 12.dp).background(Fx.Surface, RoundedCornerShape(18.dp)).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(9.dp).background(if (acq.connected) Fx.Good else Fx.Warn, CircleShape))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(acq.username, style = MaterialTheme.typography.titleMedium)
                Text("Soulseek · ${acq.status}", style = MaterialTheme.typography.bodySmall, color = Fx.TextDim)
            }
            TextButton(onClick = { AcquireController.signOut() }) { Text("Sign out", color = Fx.TextDim) }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (acq.sharing) Pill("Sharing ${acq.sharedFiles} files · Wi-Fi", Fx.Good) else Pill("Sharing ${acq.conditions.sharingNote}", Fx.Warn)
            Pill(
                when { !acq.conditions.metered -> "Wi-Fi"; acq.mobileDataAllowed -> "Mobile data allowed"; else -> "Mobile data: asks first" },
                if (acq.conditions.metered) Fx.Warn else Fx.TextDim)
        }
        if (acq.diagnostics.isNotEmpty()) Text("Diagnostics: ${acq.diagnostics}", style = MaterialTheme.typography.labelMedium, color = Fx.TextFaint, modifier = Modifier.padding(top = 8.dp))
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        TextButton(onClick = {
            clipboard.setText(androidx.compose.ui.text.AnnotatedString(AcquireController.connectionLog()))
            AcquireController.showMessage("Connection log copied: paste it to Claude")
        }) { Text("Copy connection log") }
    }
}

private fun label(d: DownloadDto): Pair<String, Color> = when (d.state) {
    States.SEARCHING -> (if (d.error != null) "Retrying: ${d.error}" else "Looking for the best source") to Fx.TextDim
    States.CANDIDATES_FOUND -> "Choosing a source" to Fx.TextDim
    States.AWAITING_SELECTION -> "Pick a source" to Fx.Warn
    States.DOWNLOADING -> when {
        d.error == "waiting for Wi-Fi" -> "Waiting for Wi-Fi" to Fx.Warn
        d.bytes > 0 && (d.sizeBytes ?: 0) > 0 -> "Downloading ${d.bytes * 100 / d.sizeBytes!!}% · ${mb(d.bytes)} of ${mb(d.sizeBytes!!)}" to Fx.Text
        d.error != null -> "Waiting: ${d.error}" to Fx.TextDim
        else -> "Asking the sender" to Fx.TextDim
    }
    States.VERIFYING -> "Checking: full decode, frame CRCs, MD5" to Fx.Text
    States.METADATA_MATCHING -> ("Tagging" + (d.quality?.let { " · $it" } ?: "")) to Fx.Text
    States.IMPORTING -> "Adding to your library" to Fx.Text
    States.AVAILABLE -> ("In your library ✓" + (d.quality?.let { " · $it" } ?: "")) to
        (if (d.quality == null || d.quality!!.startsWith("Verified")) Fx.Good else Fx.Warn)
    States.NOT_FOUND -> "Not found${d.error?.let { ": $it" } ?: ""}" to Fx.Bad
    States.REJECTED -> (if (d.error == "cancelled") "Cancelled" else "Rejected: ${d.error}") to Fx.TextFaint
    else -> "Failed: ${d.error ?: "unknown error"}" to Fx.Bad
}

@Composable
private fun DownloadRow(d: DownloadDto) {
    val (text, color) = label(d)
    val active = d.state !in States.TERMINAL
    Column(Modifier.fillMaxWidth().padding(20.dp, 10.dp, 8.dp, 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AlbumArt(d.artist, d.album, d.album ?: d.title, RoundedCornerShape(8.dp), Modifier.size(44.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(d.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(listOfNotNull(d.artist, d.album).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = Fx.TextDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(text, style = MaterialTheme.typography.bodySmall, color = color, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (active) TextButton(onClick = { AcquireController.cancel(d.id) }) { Text("Cancel", color = Fx.TextDim) }
        }
        if (d.state == States.DOWNLOADING && (d.sizeBytes ?: 0) > 0 && d.bytes > 0) LinearProgressIndicator(
            progress = { (d.bytes.toFloat() / d.sizeBytes!!).coerceIn(0f, 1f) }, color = MaterialTheme.colorScheme.primary, trackColor = Fx.Surface,
            modifier = Modifier.fillMaxWidth().padding(start = 56.dp, end = 12.dp, top = 6.dp).height(3.dp), drawStopIndicator = {})
        else if (d.state in setOf(States.VERIFYING, States.METADATA_MATCHING, States.IMPORTING)) LinearProgressIndicator(
            color = MaterialTheme.colorScheme.primary, trackColor = Fx.Surface, modifier = Modifier.fillMaxWidth().padding(start = 56.dp, end = 12.dp, top = 6.dp).height(3.dp))
        if (d.state == States.AWAITING_SELECTION) d.candidates.forEach { c ->
            Row(Modifier.fillMaxWidth().padding(start = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(c.filename, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(c.user, c.format, "score %.0f".format(c.score)).joinToString(" · ") + (if (c.reasons.isNotEmpty()) " · " + c.reasons.joinToString(", ") else ""),
                        style = MaterialTheme.typography.labelMedium, color = Fx.TextFaint, maxLines = 2)
                }
                TextButton(onClick = { AcquireController.select(d.id, c.id) }) { Text("Use") }
            }
        }
    }
}
