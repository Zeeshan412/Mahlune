package io.mahlune.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.mahlune.player.PlayableItem
import io.mahlune.player.Player
import io.mahlune.ui.resources.Res
import io.mahlune.ui.resources.lyrics_failed
import io.mahlune.ui.resources.lyrics_none
import io.mahlune.ui.resources.menu_search_lyrics
import io.mahlune.ui.strings.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.abs

/** Where the look for a song's lyrics stands. */
internal sealed interface LyricsState {
    data object Loading : LyricsState
    data class Found(val lyrics: SongLyrics) : LyricsState
    data object None : LyricsState
    data object Failed : LyricsState
}

/** The lyrics of [item]; looked up while composed. */
@Composable
internal fun rememberLyrics(source: LyricsSource, item: PlayableItem?, artist: String?, durationMs: Long): LyricsState {
    // The length arrives a moment after the song does and decides which recording's times fit.
    val length = durationMs.takeIf { it > 0 }
    val state by produceState<LyricsState>(LyricsState.Loading, source, item, artist, length) {
        value = LyricsState.Loading
        if (item == null) return@produceState
        if (length == null) delay(LENGTH_WAIT_MS)
        value = try {
            source.find(item.displayTitle, (item as? PlayableItem.LocalMedia)?.artist ?: artist, length)
                ?.let { LyricsState.Found(it) } ?: LyricsState.None
        } catch (c: CancellationException) {
            throw c
        } catch (_: Throwable) {
            LyricsState.Failed
        }
    }
    return state
}

private const val LENGTH_WAIT_MS = 4_000L

/** The play-head for every frame: the player reports it only a few times a second. */
@Composable
private fun rememberPlayhead(player: Player): () -> Long {
    val progress by player.progress.collectAsStateWithLifecycle()
    val status by player.status.collectAsStateWithLifecycle()
    val config by player.config.collectAsStateWithLifecycle()
    var position by remember(player) { mutableLongStateOf(progress.positionMs) }
    val moving = status.showsPause()
    LaunchedEffect(progress.positionMs, moving, config.speed) {
        val reported = progress.positionMs
        if (!moving) {
            position = reported
            return@LaunchedEffect
        }
        val from = withFrameMillis { it }
        // A small step back would make the words flicker; a real one is a seek.
        val base = if (position > reported && position - reported < 400) position else reported
        while (true) {
            withFrameMillis { now -> position = base + ((now - from).coerceAtMost(1_000) * config.speed).toLong() }
        }
    }
    return { position }
}

/** The lyrics page: the sung line bright and filling word by word, the others dim and out of focus; a tap on one plays from it. */
@Composable
internal fun LyricsPane(state: LyricsState, player: Player, onSeek: (Long) -> Unit, onSearchWeb: () -> Unit, modifier: Modifier = Modifier) {
    when (state) {
        LyricsState.Loading -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(28.dp), color = Color.White.copy(alpha = 0.7f), strokeWidth = 2.5.dp)
        }
        LyricsState.None, LyricsState.Failed -> Column(
            modifier.fillMaxSize().padding(horizontal = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                stringResource(if (state == LyricsState.None) Res.string.lyrics_none else Res.string.lyrics_failed),
                style = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White.copy(alpha = 0.7f), textAlign = TextAlign.Center),
            )
            Text(
                stringResource(Res.string.menu_search_lyrics),
                style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White),
                modifier = Modifier.background(Color.White.copy(alpha = 0.16f), CircleShape).clickable(onClick = onSearchWeb)
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            )
        }
        is LyricsState.Found -> if (state.lyrics.timed) {
            TimedLyrics(state.lyrics.lines, player, onSeek, modifier)
        } else {
            LazyColumn(modifier.fillMaxSize().fadedEdges(), contentPadding = PaddingValues(horizontal = 28.dp, vertical = 28.dp)) {
                itemsIndexed(state.lyrics.lines) { _, line ->
                    Text(line.text, style = LyricStyle.copy(fontSize = 24.sp, lineHeight = 31.sp), modifier = Modifier.padding(vertical = 5.dp))
                }
            }
        }
    }
}

private val LyricStyle = TextStyle(fontSize = 32.sp, lineHeight = 39.sp, fontWeight = FontWeight.Bold, color = Color.White)
private const val DIM = 0.32f

/** After the listener's own scroll the page stays put this long. */
private const val FOLLOW_AGAIN_MS = 3_500L

@Composable
private fun TimedLyrics(lines: List<LyricLine>, player: Player, onSeek: (Long) -> Unit, modifier: Modifier) {
    val playhead = rememberPlayhead(player)
    val current by remember(lines, playhead) { derivedStateOf { lines.lineAt(playhead()) } }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = remember(lines) { lines.lineAt(player.progress.value.positionMs).coerceAtLeast(0) })
    val dragged by list.interactionSource.collectIsDraggedAsState()
    var browsing by remember { mutableStateOf(false) }
    LaunchedEffect(dragged) {
        if (dragged) {
            browsing = true
        } else if (browsing) {
            delay(FOLLOW_AGAIN_MS)
            browsing = false
        }
    }
    BoxWithConstraints(modifier.fillMaxSize()) {
        LaunchedEffect(current, browsing, lines) {
            if (browsing) return@LaunchedEffect
            val target = current.coerceAtLeast(0)
            val shown = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == target }
            if (shown == null) list.animateScrollToItem(target)
            // Offsets count from the top padding, where the sung line rests.
            else list.animateScrollBy(shown.offset.toFloat(), spring(dampingRatio = 0.95f, stiffness = 70f))
        }
        LazyColumn(
            Modifier.fillMaxSize().fadedEdges(),
            state = list,
            contentPadding = PaddingValues(start = 28.dp, end = 28.dp, top = maxHeight * 0.14f, bottom = maxHeight * 0.7f),
        ) {
            itemsIndexed(lines) { index, line ->
                val active = index == current
                if (line.text.isEmpty()) {
                    if (active) BreakDots(line, playhead)
                } else {
                    TimedLine(line, active, if (browsing) 0 else abs(index - current), playhead) { onSeek(line.startMs) }
                }
            }
        }
    }
}

@Composable
private fun TimedLine(line: LyricLine, active: Boolean, away: Int, playhead: () -> Long, onClick: () -> Unit) {
    val light by animateFloatAsState(if (active) 1f else 0f, tween(350))
    val scale by animateFloatAsState(if (active) 1f else 0.96f, spring(stiffness = Spring.StiffnessLow))
    val blur by animateDpAsState((away * 1.1f).coerceAtMost(4.5f).dp, tween(350))
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val wordByWord by rememberUpdatedState(active && line.words.isNotEmpty())
    Text(
        line.text,
        style = LyricStyle,
        onTextLayout = { layout = it },
        modifier = Modifier.fillMaxWidth()
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(vertical = 13.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale; transformOrigin = TransformOrigin(0f, 0.5f) }
            .then(if (blur > 0.2.dp) Modifier.blur(blur, BlurredEdgeTreatment.Unbounded) else Modifier)
            .drawWithContent {
                val text = layout
                // Right-to-left lines light up whole.
                if (text != null && wordByWord && text.getParagraphDirection(0) == ResolvedTextDirection.Ltr) {
                    drawSung(text, line.sungChars(playhead()), 6.dp.toPx())
                } else {
                    val alpha = DIM + (1f - DIM) * light
                    if (text == null) drawContent() else drawText(text, color = Color.White.copy(alpha = alpha))
                }
            },
    )
}

/** [text] white up to character [sung] and dim after it, with a soft edge between. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSung(text: TextLayoutResult, sung: Float, soft: Float) {
    val length = text.layoutInput.text.length
    val dim = Color.White.copy(alpha = DIM)
    val at = sung.toInt().coerceIn(0, length)
    val row = if (at >= length) text.lineCount else text.getLineForOffset(at)
    for (i in 0 until text.lineCount) {
        clipRect(-size.width, text.getLineTop(i), size.width * 2, text.getLineBottom(i)) {
            when {
                i < row -> drawText(text, color = Color.White)
                i > row -> drawText(text, color = dim)
                else -> {
                    val left = text.getHorizontalPosition(at, true)
                    val next = if (at + 1 >= text.getLineEnd(i)) text.getLineRight(i) else text.getHorizontalPosition(at + 1, true)
                    val x = left + (next - left) * (sung - at)
                    drawText(text, brush = Brush.horizontalGradient(listOf(Color.White, dim), startX = x - soft, endX = x + soft))
                }
            }
        }
    }
}

/** Three dots lighting up one after another until the singing goes on. */
@Composable
private fun BreakDots(line: LyricLine, playhead: () -> Long) {
    Row(Modifier.padding(vertical = 22.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        repeat(3) { dot ->
            Box(
                Modifier.size(13.dp).graphicsLayer {
                    val part = (playhead() - line.startMs).toFloat() / (line.endMs - line.startMs).coerceAtLeast(1)
                    alpha = DIM + (1f - DIM) * (part * 3 - dot).coerceIn(0f, 1f)
                }.background(Color.White, CircleShape),
            )
        }
    }
}

/** Lets the content run out softly at the top and the bottom. */
internal fun Modifier.fadedEdges(): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
    drawContent()
    drawRect(
        Brush.verticalGradient(0f to Color.Transparent, 0.07f to Color.Black, 0.8f to Color.Black, 1f to Color.Transparent),
        blendMode = BlendMode.DstIn,
    )
}
