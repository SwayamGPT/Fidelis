package com.fidelis.desktop.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fidelis.desktop.DesktopApp
import com.fidelis.desktop.library.DesktopTrack
import com.fidelis.netsource.RemoteEntry
import com.fidelis.netsource.SourceConfig
import com.fidelis.netsource.SourceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Network sources on Windows: Subsonic (original files), WebDAV, SMB. */
@Composable
fun NetworkPage(app: DesktopApp) {
    val sources = app.sources
    var list by remember { mutableStateOf(sources.sources()) }
    var adding by remember { mutableStateOf(false) }
    var current by remember { mutableStateOf<SourceConfig?>(null) }
    var path by remember { mutableStateOf(listOf<RemoteEntry>()) }
    Column(Modifier.fillMaxSize().padding(Fx.t.spacing.page.dp).widthIn(max = 900.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PageTitle(current?.name ?: "Network sources", if (current == null) "Subsonic, WebDAV and SMB. Fidelis fetches the original file and verifies it like a local one." else path.joinToString(" / ") { it.name }) {
            Row {
                if (adding || current != null) TextButton(onClick = { when { adding -> adding = false; path.isNotEmpty() -> path = path.dropLast(1); else -> current = null } }) { Text("‹ Back") }
                if (!adding && current == null) Button(onClick = { adding = true }) { Text("Add source") }
            }
        }
        val c = current
        when {
            adding -> AddSourceForm(sources) { adding = false; list = sources.sources() }
            c != null -> {
                var entries by remember(c.id, path.size) { mutableStateOf<List<RemoteEntry>?>(null) }
                var error by remember(c.id, path.size) { mutableStateOf<String?>(null) }
                LaunchedEffect(c.id, path.size) {
                    withContext(Dispatchers.IO) { runCatching { sources.library(c.id).list(path.lastOrNull()?.path ?: "") }.onSuccess { entries = it }.onFailure { error = it.message } }
                }
                val e = entries
                when {
                    error != null -> Text("Could not list: $error", color = Fx.c.error)
                    e == null -> Text("Loading…", color = Fx.c.textSecondary)
                    else -> LazyColumn {
                        items(e) { it ->
                            Row(Modifier.fillMaxWidth().clickable {
                                if (it.dir) path = path + it else {
                                    val files = e.filter { f -> !f.dir && (c.kind == "subsonic" || f.name.substringAfterLast('.').lowercase() in com.fidelis.codec.flac.AudioFormats.playableExtensions) }
                                    val lib = sources.library(c.id)
                                    app.player?.playQueue(files.map { f -> DesktopTrack("net:${c.id}:${f.path}", f.name, f.artist ?: "", f.album ?: "", 1, 0, 0, "network") { lib.open(f) } },
                                        files.indexOf(it).coerceAtLeast(0))
                                }
                            }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text((if (it.dir) "▸ " else "♪ ") + it.name, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                it.size?.let { s -> Text("%.1f MB".format(s / 1e6), color = Fx.c.textTertiary, style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                    }
                }
            }
            list.isEmpty() -> Text("No sources yet.", color = Fx.c.textSecondary)
            else -> LazyColumn {
                items(list) { s ->
                    Row(Modifier.fillMaxWidth().clickable { current = s; path = emptyList() }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s.name, style = MaterialTheme.typography.titleMedium)
                            Text("${s.kind} · ${s.url}" + (s.certificateSha256?.let { " · pinned" } ?: ""), color = Fx.c.textSecondary, style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { sources.remove(s.id); list = sources.sources() }) { Text("Remove", color = Fx.c.textTertiary) }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddSourceForm(sources: SourceManager, done: () -> Unit) {
    var kind by remember { mutableStateOf("subsonic") }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var share by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row { listOf("subsonic" to "Subsonic / Navidrome", "webdav" to "WebDAV", "smb" to "SMB share").forEach { (k, l) -> TextButton(onClick = { kind = k; pin = null }) { Text(l, color = if (kind == k) Fx.c.onSurface else Fx.c.textTertiary) } } }
        OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(url, { url = it; pin = null }, label = { Text(if (kind == "smb") "Server" else "Address (https://…)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        if (kind == "smb") Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(share, { share = it }, label = { Text("Share") }, singleLine = true, modifier = Modifier.weight(1f))
            OutlinedTextField(domain, { domain = it }, label = { Text("Domain (optional)") }, singleLine = true, modifier = Modifier.weight(1f))
        }
        OutlinedTextField(user, { user = it }, label = { Text("User") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        pin?.let { Text("Certificate fingerprint to pin: $it", color = Fx.c.textSecondary, style = MaterialTheme.typography.bodySmall) }
        Text("The password is sealed with Windows DPAPI. A self-signed certificate is pinned after you confirm its fingerprint.", color = Fx.c.textTertiary, style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                scope.launch {
                    status = "Checking…"
                    val r = withContext(Dispatchers.IO) {
                        val first = sources.test(kind, url, user, password, share, domain, pin)
                        if (first.isFailure && url.startsWith("https") && pin == null) SourceManager.certificateFingerprint(url)?.let { fp ->
                            pin = fp; return@withContext Result.failure<Int>(Exception("confirm the certificate fingerprint shown, then check again")) }
                        first
                    }
                    status = r.fold({ "Connected: $it entries at the top level" }, { "Not connected: ${it.message}" })
                }
            }) { Text("Check") }
            Button(onClick = { sources.add(kind, name, url, user, password, share, domain, pin); done() }, enabled = status?.startsWith("Connected") == true) { Text("Save") }
        }
        status?.let { Text(it, color = if (it.startsWith("Connected")) Fx.c.success else Fx.c.textSecondary) }
    }
}
