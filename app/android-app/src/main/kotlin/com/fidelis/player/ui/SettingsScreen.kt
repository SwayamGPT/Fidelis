package com.fidelis.player.ui

import com.fidelis.player.ui.theme.fxCard
import androidx.compose.foundation.layout.heightIn
import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fidelis.player.acquire.AcquireController
import com.fidelis.player.service.PlayerService
import com.fidelis.player.ui.theme.Fx

/**
 * Settings: everyday choices first; everything technical (reports, logs, probes, certification)
 * under Advanced, so the main screens stay about music.
 */
@Composable
fun SettingsScreen(svc: PlayerService, onBack: () -> Unit) {
    val advanced by svc.advanced.collectAsState()
    val ui by svc.ui.collectAsState()
    val acq by AcquireController.ui.collectAsState()
    val ctx = LocalContext.current
    // A short list of sections; each opens on its own page (the whole list on one page was too crowded).
    var section by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    androidx.activity.compose.BackHandler(enabled = section != null) { section = null }
    val model by com.fidelis.player.dj.DjModelController.ui.collectAsState()
    val summaries = linkedMapOf(
        "Appearance" to "Theme and colours",
        "Equaliser" to if (ui.dsp.active) "On" else "Off",
        "Playback" to "Crossfade, notifications, lyrics, buffer",
        "Downloads" to "Mobile data, quality checks, stream cache, Soulseek",
        "BitTorrent (experimental)" to "Search sources, seeding, storage",
        "DJ" to "Sessions from your library, analysis",
        "DJ model (optional)" to (model.offered.firstOrNull { it.id in model.installed }?.let { "Installed: ${it.name}" }
            ?: model.downloading?.let { "Downloading ${(model.progress * 100).toInt()} %" } ?: "Requests, intros and new-song ideas"),
        "Privacy" to "Listening history",
        "Updates" to "Installed: ${com.fidelis.player.update.AppUpdater.currentVersion(ctx)}",
        "Advanced" to "Technical details, reports, diagnostics",
    )
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Fx.t.spacing.page.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        PageHeader(section ?: "Settings", { if (section != null) section = null else onBack() })
        if (section == null) {
            SettingsIndex(summaries) { section = it }
            Spacer(Modifier.height(24.dp))
            return@Column
        }
        val open = section

        SettingsGroup("Appearance", open) {
            AppearanceSettings()
        }
        SettingsGroup("Equaliser", open) { EqualizerSettings(ui.dsp) { svc.setDsp(it) } }
        SettingsGroup("Playback", open) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Autoplay", style = MaterialTheme.typography.bodyLarge)
                    Text("When your queue ends, Fidelis keeps playing similar songs from your library, and learns from what you skip.", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
                }
                Switch(ui.autoplay, { svc.setAutoplay(it) })
            }
            Choice("Crossfade", ui.crossfadeMs, listOf(0, 2000, 4000, 6000, 10000), { if (it == 0) "off (gapless)" else "${it / 1000} s" }) { svc.setCrossfade(it) }
            Choice("When a notification sounds", PlayerService.NotificationBehaviour.entries.firstOrNull { it.name == ui.notificationBehaviour } ?: PlayerService.NotificationBehaviour.PAUSE, PlayerService.NotificationBehaviour.entries.toList(), { it.label }) { svc.setNotificationBehaviour(it) }
            Text("Lower the volume: about 12 dB quieter until the sound ends. On Direct USB this turns the DAC itself down, so the audio stays bit-perfect; where that is not possible it pauses. Calls and alarms always pause.",
                style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
            var lyricsOnline by remember { mutableStateOf(svc.lyricsOnline()) }
            Toggle("Look up lyrics online (LRCLIB)", "Only when a file has no lyrics of its own.", lyricsOnline) { lyricsOnline = it; svc.setLyricsOnline(it) }

            Choice("Buffer", svc.bufferProfile(), com.fidelis.audio.api.pipeline.BufferProfile.entries.toList(), { it.label }) { svc.setBufferProfile(it) }
            var exempt by remember { mutableStateOf(BatteryExemption.exempt(ctx)) }
            if (!exempt) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Keep playing when the phone is busy", style = MaterialTheme.typography.bodyLarge)
                    Text("Lets Fidelis run without battery restrictions, so the phone's battery manager does not stop playback.", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
                }
                OutlinedButton(onClick = { BatteryExemption.request(ctx); exempt = BatteryExemption.exempt(ctx) }) { Text("Allow") }
            }
            var adaptive by remember { mutableStateOf(svc.adaptiveQuality()) }
            Toggle("Lower processing quality if the phone can't keep up", "Only when processing (EQ, resampling) is on; always shown in the playback report.", adaptive) { adaptive = it; svc.setAdaptiveQuality(it) }
        }
        SettingsGroup("Downloads", open) {
            Toggle("Allow downloads on mobile data", "Off: downloads wait for Wi-Fi (sharing always does).", acq.mobileDataAllowed) { AcquireController.setMobileDataAllowed(it) }
            Choice("Reject downloads that are", AcquireController.inspectPolicy(), com.fidelis.library.inspect.InspectPolicy.entries.toList(), { it.label }) { AcquireController.setInspectPolicy(it) }
            DownloadPreferences()
        }
        SettingsGroup("BitTorrent (experimental)", open) { TorrentPreferences() }
        SettingsGroup("DJ", open) { DjPreferences() }
        SettingsGroup("DJ model (optional)", open) { DjModelPreferences() }
        SettingsGroup("Privacy", open) { PrivacyPreferences() }
        SettingsGroup("Updates", open) {
            val upd by com.fidelis.player.update.AppUpdater.state.collectAsState()
            var auto by remember { mutableStateOf(com.fidelis.player.update.AppUpdater.autoCheck(ctx)) }
            Toggle("Check for updates automatically", "Once a day, from the project's GitHub releases. You always confirm the install.", auto) { auto = it; com.fidelis.player.update.AppUpdater.setAutoCheck(ctx, it) }
            var pre by remember { mutableStateOf(com.fidelis.player.update.AppUpdater.testBuilds(ctx)) }
            Toggle("Include test versions", "0.x and -suffix versions are marked as pre-releases.", pre) { pre = it; com.fidelis.player.update.AppUpdater.setTestBuilds(ctx, it) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { com.fidelis.player.update.AppUpdater.check(ctx) }) { Text("Check now") }
                Text("  " + when (val s = upd) {
                    is com.fidelis.player.update.UpdateState.Checking -> "Checking…"
                    is com.fidelis.player.update.UpdateState.UpToDate -> "Up to date (${s.version})"
                    is com.fidelis.player.update.UpdateState.Available -> "${s.release.version} available"
                    is com.fidelis.player.update.UpdateState.Downloading -> "Downloading ${s.percent}%"
                    is com.fidelis.player.update.UpdateState.Installing -> "Installing…"
                    is com.fidelis.player.update.UpdateState.Failed -> s.message
                    else -> "Installed: ${com.fidelis.player.update.AppUpdater.currentVersion(ctx)}"
                }, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
            }
            (upd as? com.fidelis.player.update.UpdateState.Available)?.let { TextButton(onClick = { com.fidelis.player.update.AppUpdater.install(ctx) }) { Text("Update to ${it.release.version}") } }
        }
        SettingsGroup("Advanced", open) {
            Toggle("Show technical details", "Signal path, verification checks, stream statistics and diagnostics on the main screens.", advanced) { svc.setAdvanced(it) }
            Text("Reports", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            PlaybackReportSection(svc)
            Text("Soulseek connection", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            if (acq.diagnostics.isNotEmpty()) Text(acq.diagnostics, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
            OutlinedButton(onClick = {
                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Fidelis connection log", AcquireController.connectionLog()))
                AcquireController.showMessage("Connection log copied")
            }) { Text("Copy connection log") }
            Text("Recent closes", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(com.fidelis.player.service.ExitReport.details.lineSequence().take(6).joinToString("\n"), style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
            OutlinedButton(onClick = {
                ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Fidelis recent closes", com.fidelis.player.service.ExitReport.details))
                AcquireController.showMessage("Copied")
            }) { Text("Copy close and crash details") }
            Text("Hardware", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            CertifySection(svc)
            if (!ui.dumpGranted) Text("To let Fidelis read what Android's mixer does, run once from a computer: adb shell pm grant ${ctx.packageName} android.permission.DUMP",
                style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** The settings sections, each with a one-line summary (also rendered by the screenshot tests). */
@Composable
fun SettingsIndex(summaries: Map<String, String>, open: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().fxCard(Fx.shape(18)).padding(vertical = 6.dp)) {
        summaries.forEach { (title, summary) ->
            Column(Modifier.fillMaxWidth().clickable { open(title) }.padding(horizontal = Fx.t.spacing.card.dp, vertical = 12.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(summary, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary, maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
    }
}

/** One section's card of settings rows, drawn only when that section is open (its title is the page title). */
@Composable
private fun SettingsGroup(title: String, open: String?, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    if (title != open) return
    Column(Modifier.fillMaxWidth().fxCard(Fx.shape(18)).padding(Fx.t.spacing.card.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

@Composable
private fun Toggle(title: String, detail: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
        }
        Switch(on, set)
    }
}

@Composable
private fun <T> Choice(title: String, current: T, options: List<T>, name: (T) -> String, set: (T) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        var menu by remember { mutableStateOf(false) }
        // Shows the pick at once, even when [current] is read from a setting the screen does not observe;
        // a new [current] from outside still wins.
        var shown by remember(current) { mutableStateOf(current) }
        Box {
            OutlinedButton(onClick = { menu = true }) { Text(name(shown), maxLines = 1) }
            DropdownMenu(menu, { menu = false }) { options.forEach { o -> DropdownMenuItem(text = { Text(name(o)) }, onClick = { menu = false; shown = o; set(o) }) } }
        }
    }
}

/** Settings → DJ (spec §13): off by default; analysis when charging or now. */
@Composable
private fun DjPreferences() {
    val d by com.fidelis.player.dj.DjController.ui.collectAsState()
    val c = com.fidelis.player.dj.DjController
    Toggle("DJ", "Sessions from your own library, with a reason for each pick. Works offline; nothing leaves this phone.", d.enabled) { c.setEnabled(it) }
    if (d.enabled) {
        Toggle("Analyse only while charging", "Tempo, key and energy of your tracks, measured in the background (${d.analysed} done, ${d.queued} waiting${if (d.failed > 0) ", ${d.failed} unreadable" else ""}).", d.onlyWhenCharging) { c.setOnlyWhenCharging(it) }
        androidx.compose.material3.TextButton(onClick = { c.analyseNow() }) { Text("Analyse now") }
    }
    androidx.compose.material3.TextButton(onClick = { c.clearSessions() }) { Text("Clear DJ sessions") }
    androidx.compose.material3.TextButton(onClick = { c.clearAnalysis() }) { Text("Clear analysis") }
}

/** Settings → Privacy (C14): listening history, its retention, and forgetting it. */
@Composable
private fun PrivacyPreferences() {
    val d by com.fidelis.player.dj.DjController.ui.collectAsState()
    val c = com.fidelis.player.dj.DjController
    Toggle("Listening history", "What you play, skip and finish, kept only on this phone. Off: nothing new is recorded and the DJ uses your library's tags only.", d.historyOn) { c.setHistoryOn(it) }
    Choice("Keep history for", d.retentionDays, listOf(182, 365, 730, 1825, null), { when (it) { null -> "Forever"; 182 -> "6 months"; 365 -> "1 year"; 730 -> "2 years"; else -> "5 years" } }) { c.setRetention(it) }
    var confirm by remember { mutableStateOf(false) }
    if (!confirm) androidx.compose.material3.TextButton(onClick = { confirm = true }) { Text("Forget listening history", color = Fx.c.error) }
    else Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Deletes history, your taste profile and DJ sessions. Analysis is kept.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        androidx.compose.material3.TextButton(onClick = { c.forgetHistory(); confirm = false }) { Text("Forget", color = Fx.c.error) }
        androidx.compose.material3.TextButton(onClick = { confirm = false }) { Text("Cancel") }
    }
}

/** Settings → DJ model (spec §14, §15): download, size, remove; ideas; spoken intros; remove model data. */
@Composable
private fun DjModelPreferences() {
    val m by com.fidelis.player.dj.DjModelController.ui.collectAsState()
    val c = com.fidelis.player.dj.DjModelController
    Text("Plain-language requests, intros and new-song ideas, from a small model that runs on this phone. The DJ works fully without it.",
        style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
    when {
        !m.runtimeIncluded -> Text("The model runtime is not included in this build.", style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
        m.offered.isEmpty() -> Text("No model is available for this device in this version yet.", style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
    }
    for (e in m.offered) ModelRow(e, downloading = m.downloading, progress = m.progress, installed = e.id in m.installed,
        askMobile = m.askMobile == e.id, error = m.errors[e.id], note = m.downloadNote, onDownload = { c.download(e, it) }, onCancel = { c.cancelDownload() },
        onRemove = { c.remove(e) }, onWait = { c.dismissMobile() })
    Toggle("Download only on Wi-Fi", "The model is large.", m.wifiOnly) { c.setWifiOnly(it) }
    Toggle("Offline ideas", "Suggestions from the model alone, marked \"not checked\".", m.offlineIdeas) { c.setOfflineIdeas(it) }
    Toggle("Online ideas", "Sends artist and title searches to Soulseek and the Internet Archive (at most 5 per request) to check what exists.", m.onlineIdeas) { c.setOnlineIdeas(it) }
    Toggle("Spoken intros", "Between tracks, with an offline voice, and only when Fidelis does not have exclusive use of your DAC.", m.spokenIntros) { c.setSpokenIntros(it) }
    m.message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.warning) }
    androidx.compose.material3.TextButton(onClick = { c.removeAll() }) { Text("Remove model data", color = Fx.c.error) }
}

/** One downloadable model: its size and licence, then Download / Cancel / Remove, progress, and what went wrong. */
@Composable
fun ModelRow(e: com.fidelis.djmodel.ModelEntry, downloading: String?, progress: Float, installed: Boolean, askMobile: Boolean, error: String?, note: String? = null,
             onDownload: (mobileOk: Boolean) -> Unit, onCancel: () -> Unit, onRemove: () -> Unit, onWait: () -> Unit) {
    val gb = "%.1f".format(java.util.Locale.ROOT, e.bytes / 1e9)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(e.name + if (e.optIn) " (opt-in)" else "", style = MaterialTheme.typography.bodyMedium)
                Text("$gb GB · ${e.licence}" + if (e.nonCommercial) " · non-commercial use only" else "", style = MaterialTheme.typography.bodySmall, color = Fx.c.textTertiary)
            }
            when {
                downloading == e.id -> TextButton(onClick = onCancel) { Text("Cancel") }
                installed -> TextButton(onClick = onRemove) { Text("Remove") }
                else -> TextButton(enabled = downloading == null, onClick = { onDownload(false) }) { Text("Download") }
            }
        }
        if (downloading == e.id) {
            androidx.compose.material3.LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            Text(note ?: "${(progress * 100).toInt()} % of $gb GB · continues in the background", style = MaterialTheme.typography.bodySmall,
                color = if (note != null) Fx.c.warning else Fx.c.textSecondary)
        }
        if (askMobile) {
            Text("You're on mobile data, and the model is $gb GB.", style = MaterialTheme.typography.bodySmall, color = Fx.c.warning)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onDownload(true) }) { Text("Download on mobile data") }
                TextButton(onClick = onWait) { Text("Wait for Wi-Fi") }
            }
        }
        error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Fx.c.error) }
    }
}
