package com.fidelis.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import com.fidelis.netsource.RemoteEntry
import com.fidelis.netsource.SourceConfig
import com.fidelis.netsource.SourceManager
import com.fidelis.playback.QueueItem
import com.fidelis.player.ui.theme.Fx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Network sources: Subsonic/Navidrome (the original file via `download`), WebDAV and SMB shares.
 * Files are fetched as they are and played by Fidelis' own engine, so the usual checks apply.
 */
@Composable
fun NetSourcesScreen(sources: SourceManager, onBack: () -> Unit, onPlay: (List<QueueItem>, Int) -> Unit) {
    var list by remember { mutableStateOf(sources.sources()) }
    var adding by remember { mutableStateOf(false) }
    var current by remember { mutableStateOf<SourceConfig?>(null) }
    val path = remember { mutableStateOf(listOf<RemoteEntry>()) }
    BackHandler(enabled = adding || current != null) {
        when { adding -> adding = false; path.value.isNotEmpty() -> path.value = path.value.dropLast(1); else -> current = null }
    }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = {
                when { adding -> adding = false; path.value.isNotEmpty() -> path.value = path.value.dropLast(1); current != null -> current = null; else -> onBack() }
            }) { Text("‹ Back") }
            Text(current?.name ?: "Network sources", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f), maxLines = 1)
            if (current == null && !adding) TextButton(onClick = { adding = true }) { Text("Add") }
        }
        val c = current
        when {
            adding -> AddSource(sources) { adding = false; list = sources.sources() }
            c != null -> Browse(sources, c, path.value, { path.value = path.value + it }, onPlay)
            list.isEmpty() -> Text("Play music from a Subsonic or Navidrome server, a WebDAV folder or an SMB share. Fidelis fetches the original file and verifies it like a local one.",
                color = Fx.c.textSecondary)
            else -> LazyColumn {
                itemsIndexed(list) { _, s ->
                    Row(Modifier.fillMaxWidth().clickable { current = s; path.value = emptyList() }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s.name, style = MaterialTheme.typography.titleMedium)
                            Text("${s.kind} · ${s.url}" + (s.certificateSha256?.let { " · pinned" } ?: ""), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        TextButton(onClick = { sources.remove(s.id); list = sources.sources() }) { Text("Remove", color = Fx.c.textTertiary) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Browse(sources: SourceManager, s: SourceConfig, path: List<RemoteEntry>, open: (RemoteEntry) -> Unit, onPlay: (List<QueueItem>, Int) -> Unit) {
    var entries by remember(s.id, path.size) { mutableStateOf<List<RemoteEntry>?>(null) }
    var error by remember(s.id, path.size) { mutableStateOf<String?>(null) }
    LaunchedEffect(s.id, path.size) {
        withContext(Dispatchers.IO) {
            runCatching { sources.library(s.id).list(path.lastOrNull()?.path ?: "") }
                .onSuccess { entries = it }.onFailure { error = it.message ?: it.javaClass.simpleName }
        }
    }
    if (path.isNotEmpty()) Text(path.joinToString(" / ") { it.name }, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    val e = entries
    when {
        error != null -> Text("Could not list: $error", color = Fx.c.error)
        e == null -> Text("Loading…", color = Fx.c.textSecondary)
        else -> LazyColumn {
            itemsIndexed(e) { i, it ->
                Row(Modifier.fillMaxWidth().clickable {
                    if (it.dir) open(it) else {
                        val files = e.filter { f -> !f.dir && audio(f.name, s.kind) }
                        val lib = sources.library(s.id)
                        onPlay(files.map { f -> QueueItem("net:${s.id}:${f.path}", f.name.substringBeforeLast('.').takeIf { s.kind != "subsonic" } ?: f.name, f.artist ?: "", f.album ?: "") { lib.open(f) } },
                            files.indexOf(it).coerceAtLeast(0))
                    }
                }.padding(vertical = 10.dp)) {
                    Text((if (it.dir) "▸ " else "♪ ") + it.name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        color = if (it.dir || audio(it.name, s.kind)) Fx.c.onSurface else Fx.c.textTertiary)
                    it.size?.let { sz -> Text("%.1f MB".format(sz / 1e6), style = MaterialTheme.typography.labelSmall, color = Fx.c.textTertiary) }
                }
            }
        }
    }
}

private fun audio(name: String, kind: String) = kind == "subsonic" || name.substringAfterLast('.').lowercase() in setOf("flac", "dsf", "dff")

@Composable
private fun AddSource(sources: SourceManager, done: () -> Unit) {
    var kind by remember { mutableStateOf("subsonic") }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var share by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("subsonic" to "Subsonic", "webdav" to "WebDAV", "smb" to "SMB").forEach { (k, l) ->
                TextButton(onClick = { kind = k; pin = null }) { Text(l, color = if (kind == k) Fx.c.onSurface else Fx.c.textTertiary) }
            }
        }
        OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(url, { url = it; pin = null }, label = { Text(if (kind == "smb") "Server (host name or address)" else "Address (https://…)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        if (kind == "smb") OutlinedTextField(share, { share = it }, label = { Text("Share") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(user, { user = it }, label = { Text("User") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        pin?.let { Text("Certificate fingerprint (pinned):\n$it", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary) }
        Text("Passwords are kept in the Android Keystore. A self-signed certificate is pinned after you confirm its fingerprint.",
            style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                scope.launch {
                    status = "Checking…"
                    val r = withContext(Dispatchers.IO) {
                        // A certificate a normal check rejects (self-signed): offer its fingerprint to pin.
                        val first = sources.test(kind, url, user, password, share, null, pin)
                        if (first.isFailure && url.startsWith("https") && pin == null) {
                            SourceManager.certificateFingerprint(url)?.let { fp -> pin = fp; return@withContext Result.failure<Int>(Exception("confirm the certificate fingerprint shown, then check again")) }
                        }
                        first
                    }
                    status = r.fold({ "Connected: $it entries at the top level" }, { "Not connected: ${it.message}" })
                }
            }) { Text("Check") }
            Button(onClick = { sources.add(kind, name, url, user, password, share, null, pin); done() }, enabled = url.isNotBlank() && status?.startsWith("Connected") == true) { Text("Save") }
        }
        status?.let { Text(it, color = if (it.startsWith("Connected")) Fx.c.success else Fx.c.textSecondary) }
    }
}
