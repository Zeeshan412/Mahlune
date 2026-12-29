package io.mahlune.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowCircleDown
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import io.mahlune.ui.resources.Res
import io.mahlune.ui.resources.cd_search
import io.mahlune.ui.resources.settings_section_downloads
import io.mahlune.ui.resources.tab_home
import io.mahlune.ui.strings.StringResource
import io.mahlune.ui.strings.stringResource
import kotlin.math.roundToInt

/** The phone's tabs, left to right. Every other section stays in the drawer. */
private enum class BottomTab(val section: AppSection, val label: StringResource, val icon: ImageVector) {
    Home(AppSection.YtMusic, Res.string.tab_home, Icons.Rounded.Home),
    Discover(AppSection.Discover, AppSection.Discover.label, Icons.Rounded.GridView),
    Library(AppSection.Library, AppSection.Library.label, Icons.Rounded.LibraryMusic),
    Downloads(AppSection.Downloads, Res.string.settings_section_downloads, Icons.Rounded.ArrowCircleDown),
}

/** What a phone calls [section] over its page. */
internal fun phoneTitle(section: AppSection): StringResource = BottomTab.entries.firstOrNull { it.section == section }?.label ?: section.label

private val BarSide = 20.dp
private val BarGap = 8.dp
private val BarBottom = 6.dp
private val TabsHeight = 60.dp
private val CompactHeight = 50.dp

/**
 * The phone's floating glass: the [mini] player over the tabs and a round search button. While the page scrolls down
 * ([compact]) they join in one row: the open tab, the mini player, search. The room taken stays that of the full bars,
 * so the page under them does not move.
 */
@Composable
internal fun PhoneBars(
    section: AppSection,
    compact: Boolean,
    showTabs: Boolean,
    /** A phone on its side with a player open: it always sits beside the tabs, so the page keeps its height. */
    oneRow: Boolean,
    onSelect: (AppSection) -> Unit,
    onExpand: () -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
    mini: @Composable () -> Unit,
) {
    val folded by animateFloatAsState(if (compact) 1f else 0f, spring(dampingRatio = 0.82f, stiffness = 380f))
    Layout(
        content = {
            Box { mini() }
            Tabs(section, { folded }, compact, onSelect, onExpand)
            val touch = remember { MutableInteractionSource() }
            Box(
                Modifier.glassPress(touch).liquidGlass(TabsHeight / 2)
                    .clickable(touch, indication = null, role = Role.Button, onClick = onSearch)
                    .a11yActionLabel(stringResource(Res.string.cd_search)),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.Search, null, Modifier.size(26.dp), tint = DesignColors.InkStrong) }
        },
        modifier = modifier,
    ) { (miniPart, tabsPart, searchPart), constraints ->
        val t = folded
        val side = BarSide.roundToPx()
        val gap = BarGap.roundToPx()
        val full = TabsHeight.roundToPx()
        val low = CompactHeight.roundToPx()
        val width = constraints.maxWidth - side * 2
        if (!showTabs) {
            val alone = miniPart.measure(Constraints(minWidth = width, maxWidth = width, maxHeight = low))
            val room = if (alone.height > 0) alone.height + BarBottom.roundToPx() else 0
            return@Layout layout(constraints.maxWidth, room) { alone.placeRelative(side, 0) }
        }
        val bar = lerp(full, low, t.coerceIn(0f, 1f))
        val search = searchPart.measure(Constraints.fixed(bar, bar))
        val tabsFull = if (oneRow) (width - full - gap * 2) * 11 / 20 else width - full - gap
        val tabsWidth = lerp(tabsFull.toFloat(), low.toFloat(), t).roundToInt().coerceAtLeast(low)
        val tabs = tabsPart.measure(Constraints.fixed(tabsWidth, bar))
        val miniFull = if (oneRow) width - full - tabsFull - gap * 2 else width
        val miniWidth = lerp(miniFull.toFloat(), (width - (low + gap) * 2).toFloat(), t).roundToInt()
        val miniPlayer = miniPart.measure(Constraints(minWidth = miniWidth, maxWidth = miniWidth, maxHeight = low))
        val top = if (miniPlayer.height > 0 && !oneRow) low + gap else 0
        val height = top + full + BarBottom.roundToPx()
        layout(constraints.maxWidth, height) {
            val floor = top + full
            tabs.placeRelative(side, floor - bar)
            search.placeRelative(side + width - bar, floor - bar)
            miniPlayer.placeRelative(side + lerp(if (oneRow) (tabsFull + gap).toFloat() else 0f, (low + gap).toFloat(), t).roundToInt(), lerp(if (oneRow) (full - low) / 2f else 0f, (floor - low).toFloat(), t).roundToInt())
        }
    }
}

/** The tabs in one capsule; folded, a circle with the open tab's icon, which unfolds them. */
@Composable
private fun Tabs(section: AppSection, folded: () -> Float, compact: Boolean, onSelect: (AppSection) -> Unit, onExpand: () -> Unit) {
    val index = BottomTab.entries.indexOfFirst { it.section == section }
    val spot by animateFloatAsState(index.coerceAtLeast(0).toFloat(), spring(dampingRatio = 0.72f, stiffness = 420f))
    val spotColor = DesignColors.InkStrong.copy(alpha = if (DesignColors.isDark) 0.13f else 0.08f)
    val accent = MaterialTheme.colorScheme.primary
    val density = LocalDensity.current
    val largest = with(density) { (10.dp * fontScale.coerceIn(1f, 1.2f)).toSp() }
    val smallest = with(density) { 6.dp.toSp() }
    val step = with(density) { 0.5.dp.toSp() }
    Box(Modifier.liquidGlass(TabsHeight / 2)) {
        Row(
            Modifier.fillMaxSize().padding(4.dp)
                .graphicsLayer { alpha = (1f - folded() * 2.5f).coerceIn(0f, 1f) }
                .drawBehind {
                    if (index < 0) return@drawBehind
                    // The lit tab's capsule slides to the next one.
                    val width = size.width / BottomTab.entries.size
                    val left = if (layoutDirection == LayoutDirection.Rtl) size.width - (spot + 1) * width else spot * width
                    drawRoundRect(spotColor, Offset(left, 0f), Size(width, size.height), CornerRadius(size.height / 2))
                }
                .selectableGroup(),
        ) {
            BottomTab.entries.forEach { tab ->
                val selected = tab.section == section
                val tint = if (selected) accent else DesignColors.InkStrong
                Column(
                    Modifier.weight(1f).fillMaxHeight()
                        .selectable(
                            selected = selected,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            enabled = !compact,
                            role = Role.Tab,
                            onClick = { onSelect(tab.section) },
                        ),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(tab.icon, contentDescription = null, modifier = Modifier.size(27.dp), tint = tint)
                    // The capsule cannot grow with a large system font: the label shrinks until the whole word shows.
                    BasicText(
                        stringResource(tab.label),
                        style = TextStyle(fontWeight = FontWeight.SemiBold, color = tint, textAlign = TextAlign.Center),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Clip,
                        autoSize = TextAutoSize.StepBased(smallest, largest, step),
                    )
                }
            }
        }
        if (compact) {
            val open = BottomTab.entries.getOrNull(index)
            Box(
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = ((folded() - 0.5f) * 2f).coerceIn(0f, 1f) }
                    .clickable(role = Role.Button, onClick = onExpand)
                    .a11yActionLabel(stringResource(open?.label ?: section.label)),
                contentAlignment = Alignment.Center,
            ) { Icon(open?.icon ?: section.icon, null, Modifier.size(26.dp), tint = accent) }
        }
    }
}
