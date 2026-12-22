package com.fidelis.player.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fidelis.design.AccentMode
import com.fidelis.design.Colour
import com.fidelis.design.DesignTokens
import com.fidelis.design.Platform
import com.fidelis.design.PreviewSample
import com.fidelis.design.ThemeMode
import com.fidelis.design.ThemeStyle
import com.fidelis.player.ui.theme.Fx
import com.fidelis.player.ui.theme.ThemeSettings
import com.fidelis.player.ui.theme.ThemeState
import com.fidelis.player.ui.theme.fontFamily

/**
 * Settings → Appearance: a miniature Fidelis screen for every style (drawn from that style's
 * tokens with fixed sample content, so tiles never change with the playing song), light/dark,
 * accent and accessibility. Choices apply at once; nothing here touches playback.
 */
@Composable
fun AppearanceSettings() {
    val ctx = LocalContext.current
    val p = ThemeState.prefs
    val dark = ThemeState.dark
    fun set(f: (com.fidelis.design.ThemePrefs) -> com.fidelis.design.ThemePrefs) = ThemeSettings.save(ctx, f(ThemeState.prefs))

    PillTabs(ThemeMode.entries, p.mode, { if (it == ThemeMode.SYSTEM) "System" else it.label }, Modifier.fillMaxWidth()) { m -> set { it.copy(mode = m) } }
    Spacer(Modifier.height(4.dp))
    val styles = ThemeStyle.forPlatform(Platform.ANDROID)
    styles.chunked(2).forEach { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            row.forEach { s ->
                PreviewTile(ThemeState.preview(s, dark), s.label, p.style == s, Modifier.weight(1f)) { set { it.copy(style = s) } }
            }
            if (row.size == 1) Spacer(Modifier.weight(1f))
        }
    }
    Text(p.style.blurb, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)

    Text("Accent colour", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
    PillTabs(AccentMode.entries, p.accentMode, { when (it) { AccentMode.AUTOMATIC -> "Album art"; AccentMode.THEME -> "Theme"; AccentMode.CUSTOM -> "Custom" } }, Modifier.fillMaxWidth()) { m -> set { it.copy(accentMode = m) } }
    if (p.accentMode == AccentMode.CUSTOM) AccentPicker(p.customAccent) { c -> set { it.copy(customAccent = c) } }
    var lockArt by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(com.fidelis.player.service.LockScreenArt.enabled(ctx)) }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text("Album art on the lock screen", style = MaterialTheme.typography.bodyLarge)
            Text("While music plays. When it stops, the lock screen shows your home-screen wallpaper: Android does not let apps restore a separate lock-screen picture.",
                style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
        }
        androidx.compose.material3.Switch(lockArt, { lockArt = it; com.fidelis.player.service.LockScreenArt.setEnabled(ctx, it) })
    }
    if (ThemeState.tokens.accentAdjusted && p.accentMode != AccentMode.AUTOMATIC)
        Text("Adjusted slightly so text and controls stay readable in this theme.", style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
}

private val SWATCHES = listOf(0xFFE0A050, 0xFFE5484D, 0xFFF76B15, 0xFFFFC53D, 0xFF46A758, 0xFF12A594, 0xFF00A2C7, 0xFF3E63DD, 0xFF8E4EC6, 0xFFD6409F).map { it.toInt() }

@Composable
private fun AccentPicker(current: Int, onPick: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        SWATCHES.forEach { c ->
            val sel = (c and 0xFFFFFF) == (current and 0xFFFFFF)
            Box(Modifier.size(28.dp).clip(CircleShape).background(Color(c)).then(if (sel) Modifier.border(3.dp, Fx.c.onSurface, CircleShape) else Modifier)
                .clickable(role = Role.RadioButton, onClickLabel = "Use this accent") { onPick(c) }.semantics { selected = sel; contentDescription = Colour.hex(c) })
        }
    }
    // Hue picker: full saturation, medium lightness; contrast correction happens in the tokens.
    val hue = hueOf(current)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(28.dp).clip(CircleShape).background(Color(current)))
        Spacer(Modifier.width(12.dp))
        Slider(hue, { onPick(com.fidelis.playback.ArtPalette.fromHsl(it.toDouble(), 0.7, 0.55)) }, Modifier.weight(1f))
    }
}

private fun hueOf(c: Int): Float {
    val r = Colour.red(c) / 255f; val g = Colour.green(c) / 255f; val b = Colour.blue(c) / 255f
    val max = maxOf(r, g, b); val min = minOf(r, g, b); val d = max - min
    if (d == 0f) return 0f
    val h = when (max) { r -> ((g - b) / d).mod(6f); g -> (b - r) / d + 2f; else -> (r - g) / d + 4f }
    return (h / 6f).coerceIn(0f, 1f)
}

/** A miniature screen in a style: backdrop, cover, title, card, play button and progress. */
@Composable
fun PreviewTile(t: DesignTokens, label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val c = t.colors
    val shape = Fx.shapeFor(t, 14); val small = Fx.shapeFor(t, 6)
    val bg = t.effects.gradient?.let { g -> Modifier.background(Color(c.background)).background(Brush.linearGradient(g.map { Color(it) })) } ?: Modifier.background(Color(c.background))
    val ring = if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, shape) else Modifier.border(1.dp, Fx.c.divider, shape)
    Column(modifier.semantics { this.selected = selected; contentDescription = "$label theme" }.clip(shape).then(ring).clickable(role = Role.RadioButton, onClick = onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(0.9f).then(bg).padding(10.dp)) {
            Column {
                Box(Modifier.fillMaxWidth().aspectRatio(1.6f).clip(small).background(Brush.linearGradient(PreviewSample.COVER.map { Color(it) }))) {
                    Box(Modifier.align(Alignment.Center).size(22.dp).clip(CircleShape).background(Color(PreviewSample.COVER.last()).copy(alpha = 0.8f)))
                }
                Spacer(Modifier.height(6.dp))
                Text(PreviewSample.TITLE, color = Color(c.onSurface), fontSize = 11.sp, fontWeight = androidx.compose.ui.text.font.FontWeight(t.type.headingWeight), maxLines = 1,
                    fontFamily = fontFamily(t.type.headingFont))
                Text(PreviewSample.ARTIST, color = Color(c.primary), fontSize = 9.sp, maxLines = 1, fontFamily = fontFamily(t.type.font))
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth().clip(small).background(Color(Colour.over(c.surfaceRaised, c.background)).copy(alpha = Colour.alpha(c.surfaceRaised) / 255f))
                    .then(if (t.border.width > 0f) Modifier.border(1.dp, Color(t.border.color), small) else Modifier).padding(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(14.dp).clip(if (t.shapes.pill) CircleShape else small).background(Color(c.primary)))
                    Spacer(Modifier.width(5.dp))
                    Box(Modifier.weight(1f).height(3.dp).background(Color(c.divider))) {
                        Box(Modifier.fillMaxWidth(PreviewSample.PROGRESS).height(3.dp).background(Color(c.primary)))
                    }
                }
            }
            if (selected) Text("✓", color = MaterialTheme.colorScheme.onPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopEnd).clip(CircleShape).background(MaterialTheme.colorScheme.primary).padding(horizontal = 6.dp, vertical = 1.dp))
        }
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (selected) MaterialTheme.colorScheme.primary else Fx.c.onSurface,
            modifier = Modifier.fillMaxWidth().background(Fx.c.surfaceRaised).padding(horizontal = 10.dp, vertical = 6.dp), maxLines = 1)
    }
}
