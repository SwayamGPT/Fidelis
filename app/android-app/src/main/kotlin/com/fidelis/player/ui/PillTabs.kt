package com.fidelis.player.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.fidelis.player.ui.theme.Fx

/**
 * A segmented choice in the theme's own colours: a soft track (the raised surface, so it stays
 * translucent in Glass and Vibrant), the chosen option as an accent pill, the rest as plain text.
 * Replaces Material's segmented buttons, whose opaque unselected segments clash with gradients.
 */
@Composable
fun <T> PillTabs(options: List<T>, selected: T, label: (T) -> String, modifier: Modifier = Modifier, fill: Boolean = true, onSelect: (T) -> Unit) {
    val ms = com.fidelis.design.Transitions.selection(false)
    Row(modifier.clip(Fx.pill).background(Fx.c.surfaceRaised, Fx.pill).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        options.forEach { o ->
            val on = o == selected
            val bg by animateColorAsState(if (on) MaterialTheme.colorScheme.primary else Color.Transparent, tween(ms), label = "tab")
            val fg by animateColorAsState(if (on) MaterialTheme.colorScheme.onPrimary else Fx.c.textSecondary, tween(ms), label = "tabText")
            Box((if (fill) Modifier.weight(1f) else Modifier).heightIn(min = 40.dp).clip(Fx.pill).background(bg, Fx.pill)
                .semantics { this.selected = on }.clickable(role = Role.Tab) { onSelect(o) }.padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center) {
                Text(label(o), color = fg, style = MaterialTheme.typography.labelLarge, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1, textAlign = TextAlign.Center)
            }
        }
    }
}
