package io.mahlune.ui

import io.mahlune.ui.resources.cd_menu
import androidx.compose.material.icons.rounded.Person
import io.mahlune.dynamicengine.yt.YtAccountInfo
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBackIosNew
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.mahlune.ui.resources.Res
import io.mahlune.ui.resources.cd_back
import io.mahlune.ui.resources.cd_play
import io.mahlune.ui.resources.cd_search
import io.mahlune.ui.resources.cd_shuffle
import io.mahlune.ui.strings.stringResource

/** The app's own look: large titles, cover shelves, capsule tabs, on phones, tablets and computers. TV keeps its own. */
internal val phoneLook: Boolean get() = !platformIsTelevision && !televisionLookInTests

/** A test's way to the pages only a TV has (Trending music, Recommended): this test host is a computer. */
internal var televisionLookInTests = false

/** A phone or tablet, moved by a finger: pages slide in, and the drawer is a pane of glass over the page. */
internal val phoneShell: Boolean get() = phoneLook && platformUsesTouch && !desktopLayoutHole

/** A section's search, for a page bar drawn inside the section; null where it has none. */
internal val LocalSectionSearch = staticCompositionLocalOf<(() -> Unit)?> { null }

/** The device's own volume, 0..1. */
@Stable
internal interface SystemVolume {
    val level: Float

    fun set(level: Float)
}

/** The device's volume while composed; null where an app does not draw it. */
@Composable
internal expect fun rememberSystemVolume(): SystemVolume?

/** The system's list of speakers and headphones to play on. */
internal class RoutePicker(val airPlay: Boolean, val open: () -> Unit)

/** Null where there is none. */
@Composable
internal expect fun rememberRoutePicker(): RoutePicker?

/** A round glass button of the phone's top bars. */
@Composable
internal fun GlassCircleButton(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    content: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val touch = remember { MutableInteractionSource() }
    Box(
        modifier.size(44.dp).glassPress(touch).liquidGlass(22.dp)
            .clickable(touch, indication = null, role = Role.Button, onClick = onClick)
            .a11yActionLabel(label),
        contentAlignment = Alignment.Center,
    ) { if (content != null) content() else Icon(icon, null, Modifier.size(22.dp), tint = DesignColors.InkStrong) }
}

/** The signed-in YouTube account, for the button that opens the side panel; null when signed out. */
internal val LocalYouTubeProfile = staticCompositionLocalOf<YtAccountInfo?> { null }

/** The top bar's way to the side panel: the YouTube account's picture, which turns while music plays, or a person. */
@Composable
internal fun ProfileButton(onClick: () -> Unit) {
    val profile = LocalYouTubeProfile.current
    val picture: (@Composable () -> Unit)? = profile?.let { { Box(Modifier.size(36.dp).spinsWithMusic().a11ySilent()) { AccountPicture(it) } } }
    GlassCircleButton(Icons.Rounded.Person, stringResource(Res.string.cd_menu), content = picture, onClick = onClick)
}

/** A drilled-in page's bar: round back button, centred title, search. */
@Composable
internal fun PhonePageBar(title: String, onBack: () -> Unit, onSearch: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlassCircleButton(Icons.Rounded.ArrowBackIosNew, stringResource(Res.string.cd_back), onClick = onBack)
        Text(
            title,
            style = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = DesignColors.InkStrong, textAlign = TextAlign.Center),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        if (onSearch != null) {
            GlassCircleButton(Icons.Rounded.Search, stringResource(Res.string.cd_search), onClick = onSearch)
        } else {
            Box(Modifier.size(44.dp))
        }
    }
}

/** Play and Shuffle side by side, over a list of songs. */
@Composable
internal fun PlayShuffleButtons(onPlay: () -> Unit, onShuffle: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        WideButton(Icons.Rounded.PlayArrow, stringResource(Res.string.cd_play), Modifier.weight(1f), onPlay)
        WideButton(Icons.Rounded.Shuffle, stringResource(Res.string.cd_shuffle), Modifier.weight(1f), onShuffle)
    }
}

@Composable
private fun WideButton(icon: ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier.height(48.dp).clip(CircleShape).background(DesignColors.FieldPill).glassEdge(DesignColors.isDark).clickable(role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(24.dp), tint = DesignColors.Accent)
        Text(label, style = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = DesignColors.Accent), maxLines = 1)
    }
}

/** On a phone, the hairline under a list row, from [start] to the screen's edge. */
@Composable
internal fun Modifier.rowLine(start: Dp = 76.dp): Modifier {
    if (!phoneLook) return this
    val color = DesignColors.Divider
    return drawBehind {
        val from = start.toPx()
        val line = 0.5.dp.toPx()
        val y = size.height - line / 2
        val rtl = layoutDirection == LayoutDirection.Rtl
        drawLine(color, Offset(if (rtl) 0f else from, y), Offset(if (rtl) size.width - from else size.width, y), line)
    }
}

/** A picked or plain capsule in a row of them: the phone's tabs. */
@Composable
internal fun Modifier.phoneTab(active: Boolean): Modifier {
    val shape = RoundedCornerShape(50)
    val color by animateColorAsState(if (active) DesignColors.Accent else DesignColors.FieldPill, tween(260))
    return clip(shape).background(color).glassEdge(DesignColors.isDark)
}
