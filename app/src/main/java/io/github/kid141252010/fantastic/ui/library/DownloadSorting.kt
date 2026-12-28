package io.github.kid141252010.fantastic.ui.library

import io.github.kid141252010.fantastic.ui.theme.appAccentColors
import kotlin.math.roundToInt

import android.icu.text.AlphabeticIndex
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.DownloadSort
import io.github.kid141252010.fantastic.ui.Dimens
import io.github.kid141252010.fantastic.ui.LocalBarsPadding
import io.github.kid141252010.fantastic.ui.amLabelColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
internal fun DownloadSortMenu(current: DownloadSort, onSort: (DownloadSort) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.AutoMirrored.Rounded.Sort, stringResource(R.string.library_sort_filter))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (sort in DownloadSort.entries) {
                DropdownMenuItem(
                    text = { Text(stringResource(sort.labelRes)) },
                    modifier = Modifier.semantics { selected = sort == current },
                    trailingIcon = if (sort == current) ({ Icon(Icons.Rounded.Check, null) }) else null,
                    onClick = {
                        expanded = false
                        if (sort != current) onSort(sort)
                    },
                )
            }
        }
    }
}

private const val Alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ#"

internal class DownloadSection(val label: String, val start: Int, val count: Int)
internal class DownloadOrder<T>(val items: List<T>, val sections: List<DownloadSection>)

// ICU uses the same collation for grouping and sorting, including pinyin and accented initials.
private fun <T> alphabeticalOrder(items: List<T>, name: (T) -> String): DownloadOrder<T> {
    val index = AlphabeticIndex<T>(Locale.SIMPLIFIED_CHINESE).addLabels(Locale.ENGLISH)
    for (item in items) index.addRecord(name(item).trimStart(), item)
    val sorted = ArrayList<T>(items.size)
    val sections = ArrayList<DownloadSection>()
    val other = ArrayList<T>()
    for (bucket in index) {
        if (bucket.size() == 0) continue
        if (bucket.label.length == 1 && bucket.label[0] in 'A'..'Z') {
            sections.add(DownloadSection(bucket.label, sorted.size, bucket.size()))
            for (record in bucket) sorted.add(record.data)
        } else {
            for (record in bucket) other.add(record.data)
        }
    }
    if (other.isNotEmpty()) {
        sections.add(DownloadSection("#", sorted.size, other.size))
        sorted.addAll(other)
    }
    return DownloadOrder(sorted, sections)
}

/** Input is already newest first. Section headers count as lazy items, never as playback entries. */
@Composable
internal fun <T> DownloadBrowser(
    modifier: Modifier,
    items: List<T>,
    sort: DownloadSort,
    title: (T) -> String,
    artist: (T) -> String,
    jump: (Int) -> Unit,
    content: @Composable (Modifier, DownloadOrder<T>) -> Unit,
) {
    val order = if (sort == DownloadSort.Added || items.isEmpty()) {
        remember(items) { DownloadOrder(items, emptyList()) }
    } else key(items, sort) {
        val result by produceState<DownloadOrder<T>?>(null) {
            value = withContext(Dispatchers.Default) {
                alphabeticalOrder(items, if (sort == DownloadSort.Artist) artist else title)
            }
        }
        result
    }
    Box(modifier) {
        when {
            order == null -> LibraryLoading()
            order.sections.isEmpty() -> content(Modifier.fillMaxSize(), order)
            else -> {
                content(Modifier.fillMaxSize().padding(end = Dimens.Page), order)
                DownloadIndex(order.sections, jump, Modifier.align(Alignment.CenterEnd))
            }
        }
    }
}

@Composable
internal fun <T> DownloadList(
    modifier: Modifier,
    items: List<T>,
    sort: DownloadSort,
    title: (T) -> String,
    artist: (T) -> String,
    headerCount: Int = 0,
    content: LazyListScope.(DownloadOrder<T>) -> Unit,
) {
    val state = key(sort) { rememberLazyListState() }
    DownloadBrowser(modifier, items, sort, title, artist, { state.requestScrollToItem(it + headerCount) }) { body, order ->
        LazyColumn(body, state = state, contentPadding = PaddingValues(
            bottom = LocalBarsPadding.current.calculateBottomPadding() + 16.dp,
        )) { content(order) }
    }
}

internal fun <T> LazyListScope.downloadRows(
    order: DownloadOrder<T>,
    rowKey: (Int, T) -> String,
    row: @Composable (Int, T) -> Unit,
) {
    fun rows(start: Int, count: Int) {
        items(count, key = { rowKey(start + it, order.items[start + it]) }) {
            row(start + it, order.items[start + it])
        }
    }
    if (order.sections.isEmpty()) rows(0, order.items.size)
    for (section in order.sections) {
        item("section:${section.label}") { DownloadHeading(section.label, Modifier.padding(start = Dimens.Page)) }
        rows(section.start, section.count)
    }
}

@Composable
internal fun DownloadHeading(label: String, modifier: Modifier = Modifier) {
    Text(label, modifier.fillMaxWidth().padding(vertical = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.titleMedium, color = amLabelColor())
}

@Composable
private fun DownloadIndex(sections: List<DownloadSection>, jump: (Int) -> Unit, modifier: Modifier) {
    val latestJump by rememberUpdatedState(jump)
    var active by remember(sections) { mutableStateOf<DownloadSection?>(null) }
    val description = stringResource(R.string.library_alphabet_index)
    val style = MaterialTheme.typography.labelSmall
    val line = with(LocalDensity.current) { style.lineHeight.toDp() }
    val accent = appAccentColors().primary
    Box(modifier.padding(bottom = LocalBarsPadding.current.calculateBottomPadding()), contentAlignment = Alignment.CenterEnd) {
        active?.let {
            Text(it.label, Modifier.padding(end = Dimens.Player).background(MaterialTheme.colorScheme.surfaceContainerHigh,
                MaterialTheme.shapes.medium).padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.headlineSmall, color = accent)
        }
        BoxWithConstraints(Modifier.width(Dimens.Page).height(line * Alphabet.length)) {
            // Fit fewer labels in landscape, but interpolate all 27 targets between their centers.
            val count = (constraints.maxHeight / with(LocalDensity.current) { line.roundToPx() }).coerceIn(2, Alphabet.length)
            fun slotAt(position: Float) = (position * Alphabet.lastIndex / (count - 1)).roundToInt().coerceIn(Alphabet.indices)
            Column(Modifier.fillMaxSize()
            .clearAndSetSemantics {
                contentDescription = description
                customActions = sections.mapIndexed { index, section ->
                    CustomAccessibilityAction(section.label) { latestJump(section.start + index); true }
                }
            }
            .pointerInput(sections) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    try {
                        var pointer = down
                        while (pointer.pressed) {
                            val slot = slotAt(pointer.position.y * count / size.height - .5f)
                            val index = sections.indexOfFirst { Alphabet.indexOf(it.label) >= slot }
                                .let { if (it == -1) sections.lastIndex else it }
                            val section = sections[index]
                            if (active !== section) {
                                active = section
                                latestJump(section.start + index)
                            }
                            pointer = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            pointer.consume()
                        }
                    } finally {
                        active = null
                    }
                }
            }) {
                for (i in 0 until count) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Text(Alphabet[slotAt(i.toFloat())].toString(), style = style, color = accent,
                            fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
            }
        }
    }
}
