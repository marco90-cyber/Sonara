package com.marco.mlplayer.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.marco.mlplayer.audio.AudioEngine
import com.marco.mlplayer.data.Track
import com.marco.mlplayer.util.dayMonth
import com.marco.mlplayer.yt.Yt
import kotlinx.coroutines.delay

/** Una riga della coda: [key] resta la stessa quando il brano si sposta (anche se lo stesso brano c'è due volte). */
private class QueueRow(val key: String, val index: Int, val track: Track)

private fun rowsOf(e: AudioEngine): List<QueueRow> {
    val tracks = e.queueTracks
    val seen = HashMap<String, Int>()
    return e.queueOrder().mapNotNull { i ->
        val t = tracks.getOrNull(i) ?: return@mapNotNull null
        val n = seen.merge(t.id, 1, Int::plus)
        QueueRow("${t.id}#$n", i, t)
    }
}

/** Riordino col dito: la riga trascinata segue il dito e le altre le fanno posto. */
private class QueueDrag(private val list: LazyListState) {
    var rows by mutableStateOf(emptyList<QueueRow>())
    var key by mutableStateOf<String?>(null)
    var offset by mutableFloatStateOf(0f)
    private var from = -1

    fun start(k: String) {
        from = rows.indexOfFirst { it.key == k }
        key = k
        offset = 0f
    }

    fun drag(dy: Float) {
        offset += dy
        settle()
    }

    /** Scambia la riga trascinata con quella su cui si trova il suo centro. */
    fun settle() {
        val k = key ?: return
        val at = rows.indexOfFirst { it.key == k }
        val items = list.layoutInfo.visibleItemsInfo
        val me = items.firstOrNull { it.key == k } ?: return
        // le misure devono essere quelle dell'ordine attuale, altrimenti si scambia due volte
        if (at < 0 || me.index != at) return
        val center = me.offset + offset + me.size / 2f
        val over = items.firstOrNull { it.key != k && center >= it.offset && center < it.offset + it.size } ?: return
        // l'elenco resta ancorato alla prima riga visibile: se è lei a spostarsi, si tiene fermo lo scorrimento
        if (at == list.firstVisibleItemIndex || over.index == list.firstVisibleItemIndex) {
            list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
        }
        rows = rows.toMutableList().apply { add(over.index, removeAt(at)) }
        offset += if (over.index > at) -over.size.toFloat() else over.size.toFloat()
    }

    /** Quanto scorrere quando la riga è vicina a un bordo. */
    fun edgeSpeed(): Float {
        val info = list.layoutInfo
        val me = info.visibleItemsInfo.firstOrNull { it.key == key } ?: return 0f
        val top = me.offset + offset
        val bottom = top + me.size
        return when {
            top < info.viewportStartOffset + me.size / 2f -> -me.size / 7f
            bottom > info.viewportEndOffset - me.size / 2f -> me.size / 7f
            else -> 0f
        }
    }

    /** Fine: restituisce lo spostamento da fare davvero (da, a), se c'è. */
    fun end(): Pair<Int, Int>? {
        val to = rows.indexOfFirst { it.key == key }
        val move = if (from >= 0 && to >= 0 && from != to) from to to else null
        key = null
        offset = 0f
        from = -1
        return move
    }
}

/** Coda di riproduzione, nell'ordine in cui suona: tocca per saltare, trascina per riordinare, scorri per togliere. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(env: AppEnv) {
    val e = env.engine
    val cs = MaterialTheme.colorScheme
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    val first = remember { rowsOf(e) }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (first.indexOfFirst { it.index == e.queueIndex } - 2).coerceAtLeast(0))
    val drag = remember { QueueDrag(list).apply { rows = first } }
    LaunchedEffect(e.queueRevision, e.queueSize, e.shuffleOn) {
        // se la coda cambia mentre trascini (es. radio infinita) lo spostamento si annulla
        drag.end()
        drag.rows = rowsOf(e)
    }
    LaunchedEffect(drag.key) {
        while (drag.key != null) {
            withFrameNanos { }
            val v = drag.edgeSpeed()
            if (v != 0f) drag.drag(list.scrollBy(v))
        }
    }
    var saving by remember { mutableStateOf(false) }
    var removed by remember { mutableStateOf<AudioEngine.RemovedTrack?>(null) }
    LaunchedEffect(removed) {
        if (removed != null) {
            delay(6_000)
            removed = null
        }
    }
    val rows = drag.rows
    val queueItems = remember(rows) { rows.mapNotNull { Yt.itemOf(it.track) } }

    ModalBottomSheet(onDismissRequest = { env.showQueue = false }, sheetState = state, containerColor = cs.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val gone = removed
            Text(
                if (gone != null) "Tolto «${gone.track.title}»" else "Coda · ${rows.size} brani",
                style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (gone != null) TextButton(onClick = { env.feedback.tapScreen(); e.restoreToQueue(gone); removed = null }) { Text("Annulla") }
            else TextButton(enabled = queueItems.isNotEmpty(), onClick = { saving = true }) { Text("Salva come playlist") }
        }
        LazyColumn(state = list, modifier = Modifier.fillMaxWidth()) {
            itemsIndexed(rows, key = { _, r -> r.key }) { i, r ->
                val dragging = drag.key == r.key
                QueueRowItem(
                    env, i, r, now = r.index == e.queueIndex, dragging = dragging,
                    onRemove = {
                        val at = drag.rows.indexOfFirst { it.key == r.key }
                        if (at >= 0 && drag.key == null) e.removeFromQueue(at)?.let { env.feedback.tapScreen(); removed = it }
                    },
                    onMove = { from, to -> e.moveInQueue(from, to) },
                    last = rows.lastIndex,
                    drag = drag,
                    modifier = if (dragging) Modifier.zIndex(1f).graphicsLayer { translationY = drag.offset; shadowElevation = 8.dp.toPx() }
                        else Modifier.animateItem(),
                )
            }
        }
        Spacer(Modifier.height(16.dp))
    }
    if (saving) NameDialog("Salva la coda come playlist", "Coda del ${dayMonth()}", "Salva", onDismiss = { saving = false }) { name ->
        val p = env.app.ytStore.createPlaylist(name, queueItems)
        saving = false
        env.message = "Playlist «${p.name}» creata con ${p.items.size} brani"
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun QueueRowItem(
    env: AppEnv, position: Int, r: QueueRow, now: Boolean, dragging: Boolean,
    onRemove: () -> Unit, onMove: (Int, Int) -> Unit, last: Int, drag: QueueDrag, modifier: Modifier,
) {
    val cs = MaterialTheme.colorScheme
    // il gesto può confermare due volte: si toglie una volta sola
    val done = remember(r, now) { booleanArrayOf(false) }
    val remove by rememberUpdatedState { if (!done[0]) { done[0] = true; onRemove() } }
    val move by rememberUpdatedState(onMove)
    val swipe = rememberSwipeToDismissBoxState(
        // la riga sparisce perché il brano esce dalla coda: lo stato resta «a posto», così Annulla la rimette integra
        confirmValueChange = { v -> if (v == SwipeToDismissBoxValue.EndToStart) remove(); false },
        positionalThreshold = { it * 0.4f },
    )
    SwipeToDismissBox(
        state = swipe,
        modifier = modifier.semantics {
            customActions = buildList {
                if (position > 0) add(CustomAccessibilityAction("Sposta su") { move(position, position - 1); true })
                if (position < last) add(CustomAccessibilityAction("Sposta giù") { move(position, position + 1); true })
                if (!now) add(CustomAccessibilityAction("Togli dalla coda") { remove(); true })
            }
        },
        enableDismissFromStartToEnd = false,
        // il brano che suona non si toglie
        gesturesEnabled = !now && !dragging,
        backgroundContent = {
            Box(Modifier.fillMaxSize().background(cs.errorContainer).padding(end = 24.dp), contentAlignment = Alignment.CenterEnd) {
                Icon(Icons.Filled.Delete, contentDescription = null, tint = cs.onErrorContainer)
            }
        },
    ) {
        val t = r.track
        ListItem(
            headlineContent = {
                Text(
                    t.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (now) cs.primary else cs.onSurface,
                    fontWeight = if (now) FontWeight.SemiBold else FontWeight.Normal
                )
            },
            supportingContent = if (t.artist.isNotBlank()) ({ Text(t.artist, maxLines = 1, overflow = TextOverflow.Ellipsis) }) else null,
            leadingContent = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.width(28.dp), contentAlignment = Alignment.Center) {
                        if (now) Icon(Icons.Filled.GraphicEq, contentDescription = "In riproduzione", tint = cs.primary)
                        else Text("${position + 1}", style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
                    }
                    CoverThumb(t.coverUrl, 44.dp)
                }
            },
            trailingContent = {
                Box(
                    Modifier.size(48.dp).pointerInput(r.key) {
                        detectDragGestures(
                            onDragStart = { env.feedback.tapScreen(); drag.start(r.key) },
                            onDragEnd = { drag.end()?.let { (a, b) -> move(a, b) } },
                            onDragCancel = { drag.end()?.let { (a, b) -> move(a, b) } },
                        ) { c, d -> c.consume(); drag.drag(d.y) }
                    },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.DragHandle, contentDescription = "Trascina per spostare", tint = cs.onSurfaceVariant) }
            },
            colors = ListItemDefaults.colors(containerColor = if (dragging) cs.surfaceContainerHighest else cs.surfaceContainerLow),
            modifier = Modifier.clickable { env.feedback.tapScreen(); env.engine.playAt(r.index) },
        )
    }
}
