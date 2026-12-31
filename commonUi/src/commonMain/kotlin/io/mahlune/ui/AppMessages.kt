package io.mahlune.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ArrowCircleDown
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** Like [LocalSnackbar], for a message about a new download: a tap on it opens the Downloads page. */
internal val LocalDownloadMessage = compositionLocalOf<(String) -> Unit> { {} }

/** A passing message; [onTap] makes it a button. It times itself ([AppMessageHost]), so the host must not. */
internal class AppMessage(override val message: String, val tapIcon: ImageVector = Icons.Rounded.ArrowCircleDown, val onTap: (() -> Unit)? = null) : SnackbarVisuals {
    override val actionLabel: String? = null
    override val withDismissAction = false
    override val duration = SnackbarDuration.Indefinite
}

/** Long enough to read, no longer: about 2.6 s for "Added to downloads". */
internal fun messageMillis(message: String): Long = (1_900L + 40L * message.length).coerceIn(2_200L, 5_000L)

/** The app's messages: a small glass pill, for the caller to place. It can be swiped away. */
@Composable
internal fun AppMessageHost(state: SnackbarHostState, modifier: Modifier) {
    SnackbarHost(state, modifier) { data ->
        key(data) {
            val message = data.visuals as? AppMessage
            val accessibility = LocalAccessibilityManager.current
            LaunchedEffect(data) {
                if (message == null) return@LaunchedEffect
                val millis = messageMillis(message.message)
                delay(accessibility?.calculateRecommendedTimeoutMillis(millis, containsText = true, containsControls = message.onTap != null) ?: millis)
                data.dismiss()
            }
            val swipe = rememberSwipeToDismissBoxState()
            LaunchedEffect(swipe.currentValue) {
                if (swipe.currentValue != SwipeToDismissBoxValue.Settled) data.dismiss()
            }
            SwipeToDismissBox(swipe, backgroundContent = {}) { MessagePill(data, message?.tapIcon, message?.onTap) }
        }
    }
}

@Composable
private fun MessagePill(data: SnackbarData, tapIcon: ImageVector?, onTap: (() -> Unit)?) {
    val action = data.visuals.actionLabel
    Row(
        Modifier
            .padding(horizontal = DesignSpacing.Space16, vertical = DesignSpacing.Space8)
            .widthIn(max = 460.dp)
            .shadow(10.dp, RoundedCornerShape(22.dp))
            .liquidGlass(22.dp, dense = true)
            .then(
                when {
                    onTap != null -> Modifier.clickable(role = Role.Button) {
                        data.dismiss()
                        onTap()
                    }
                    action != null -> Modifier.clickable(role = Role.Button) { data.performAction() }
                    else -> Modifier
                },
            )
            .semantics { liveRegion = LiveRegionMode.Polite }
            .heightIn(min = 44.dp)
            .padding(horizontal = DesignSpacing.Space16, vertical = DesignSpacing.Space8),
        horizontalArrangement = Arrangement.spacedBy(DesignSpacing.Space8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onTap != null && tapIcon != null) Icon(tapIcon, null, Modifier.size(20.dp), tint = DesignColors.Accent)
        Text(
            data.visuals.message,
            Modifier.weight(1f, fill = false),
            style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = DesignColors.Ink),
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
        )
        if (action != null) Text(action, style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Bold, color = DesignColors.Accent))
        if (onTap != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp), tint = DesignColors.InkSoft)
    }
}
