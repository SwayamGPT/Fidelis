package com.fidelis.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.fidelis.player.ui.theme.Fx

/** One row of the queue. */
data class QueueRow(val key: String, val title: String, val subtitle: String)

/**
 * The play queue, reordered by dragging the handle (≡) like the big streaming apps: the row
 * follows the finger or mouse and the others make room; the move is applied when it is dropped.
 * Tap a row to play it. The playing track can be moved but not removed. Accessibility actions
 * offer "move up", "move down" and "remove" without dragging.
 */
@Composable
fun QueueList(
    rows: List<QueueRow>, current: Int,
    onJump: (Int) -> Unit, onMove: (from: Int, to: Int) -> Unit, onRemove: (Int) -> Unit,
    modifier: Modifier = Modifier, state: LazyListState = rememberLazyListState(), contentPadding: PaddingValues = PaddingValues(0.dp), rowPadding: Dp = 20.dp,
) {
    // During a drag the list shows a local order; the queue itself changes once, on drop.
    var order by remember(rows) { mutableStateOf(rows.indices.toList()) }
    var dragging by remember { mutableStateOf<Int?>(null) }   // position in [order] being dragged
    var dragFrom by remember { mutableStateOf(-1) }
    var offset by remember { mutableFloatStateOf(0f) }

    fun finish() {
        val at = dragging
        if (at != null && dragFrom >= 0 && at != dragFrom) onMove(dragFrom, at)
        dragging = null; dragFrom = -1; offset = 0f
    }

    LazyColumn(modifier, state, contentPadding) {
        itemsIndexed(order, key = { _, i -> rows[i].key }) { pos, i ->
            val r = rows[i]
            val playing = i == current
            val isDragged = dragging == pos
            Row(Modifier.fillMaxWidth()
                .zIndex(if (isDragged) 1f else 0f)
                .graphicsLayer { translationY = if (isDragged) offset else 0f }
                .then(if (isDragged) Modifier.shadow(12.dp, Fx.shape(12)).background(Fx.c.surfaceOverlay, Fx.shape(12)) else Modifier)
                .clickable { onJump(i) }
                .semantics {
                    customActions = listOfNotNull(
                        if (pos > 0) CustomAccessibilityAction("Move up") { onMove(i, i - 1); true } else null,
                        if (pos < order.lastIndex) CustomAccessibilityAction("Move down") { onMove(i, i + 1); true } else null,
                        if (!playing) CustomAccessibilityAction("Remove from queue") { onRemove(i); true } else null,
                    )
                }
                .padding(start = rowPadding, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(r.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = if (playing) FontWeight.SemiBold else FontWeight.Normal,
                        color = when { playing -> MaterialTheme.colorScheme.primary; i < current -> Fx.c.textTertiary; else -> Fx.c.onSurface })
                    Text(r.subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = Fx.c.textSecondary)
                }
                if (playing) Icon(FIcons.NowPlaying, "Playing", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 12.dp).size(20.dp))
                else IconButton(onClick = { onRemove(i) }) { Icon(FIcons.Delete, "Remove from queue", tint = Fx.c.textTertiary, modifier = Modifier.size(20.dp)) }
                // The drag handle.
                Box(Modifier.size(44.dp).pointerInput(rows) {
                    detectVerticalDragGestures(
                        onDragStart = { dragging = order.indexOf(i); dragFrom = dragging ?: -1; offset = 0f },
                        onDragEnd = { finish() }, onDragCancel = { finish() },
                    ) { change, dy ->
                        change.consume()
                        offset += dy
                        val at = dragging ?: return@detectVerticalDragGestures
                        // Swap with the neighbour once the row has moved past half of it.
                        val items = state.layoutInfo.visibleItemsInfo
                        val me = items.firstOrNull { it.index == at } ?: return@detectVerticalDragGestures
                        val target = if (offset > 0) items.firstOrNull { it.index == at + 1 } else items.firstOrNull { it.index == at - 1 }
                        if (target != null && kotlin.math.abs(offset) > (target.size / 2f)) {
                            val newOrder = order.toMutableList(); newOrder.add(target.index, newOrder.removeAt(at)); order = newOrder
                            offset += if (offset > 0) -target.size.toFloat() else target.size.toFloat()
                            dragging = target.index
                        }
                        // Keep the dragged row on screen.
                        if (me.offset < state.layoutInfo.viewportStartOffset + 40 && offset < 0) state.dispatchRawDelta(-12f)
                        if (me.offset + me.size > state.layoutInfo.viewportEndOffset - 40 && offset > 0) state.dispatchRawDelta(12f)
                    }
                }, contentAlignment = Alignment.Center) {
                    Text("≡", style = MaterialTheme.typography.titleLarge, color = Fx.c.textSecondary)
                }
            }
        }
    }
}
