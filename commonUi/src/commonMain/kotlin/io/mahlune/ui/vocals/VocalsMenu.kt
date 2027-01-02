package io.mahlune.ui.vocals

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.mahlune.player.PlayableItem
import io.mahlune.player.Player
import io.mahlune.ui.ActionIcon
import io.mahlune.ui.DesignColors
import io.mahlune.ui.resources.Res
import io.mahlune.ui.resources.dialog_cancel
import io.mahlune.ui.resources.vocals_delete
import io.mahlune.ui.resources.vocals_failed
import io.mahlune.ui.resources.vocals_full
import io.mahlune.ui.resources.vocals_getting
import io.mahlune.ui.resources.vocals_music
import io.mahlune.ui.resources.vocals_split
import io.mahlune.ui.resources.vocals_split_first
import io.mahlune.ui.resources.vocals_split_hint
import io.mahlune.ui.resources.vocals_splitting
import io.mahlune.ui.resources.vocals_streamed
import io.mahlune.ui.resources.vocals_title
import io.mahlune.ui.resources.vocals_voice
import io.mahlune.ui.resources.vocals_waiting
import io.mahlune.ui.strings.stringResource

/** Splits the saved song that plays into music and vocals, and then picks what of it plays. */
@Composable
internal fun VocalsAction(splits: VocalSplits, player: Player, current: PlayableItem, tint: Color, iconSize: Dp, hitSize: Dp) {
    var open by remember { mutableStateOf(false) }
    val states by splits.states.collectAsStateWithLifecycle()
    val parts by splits.parts.collectAsStateWithLifecycle()
    val song = current as? PlayableItem.LocalMedia
    val key = remember(song) { song?.let(splits::key) }
    val state = states[key]
    val part = parts[key] ?: SongPart.Full

    fun play(chosen: SongPart) {
        open = false
        if (song == null || chosen == part) return
        splits.choose(song, chosen)
        player.reloadAsItIs()
    }

    Box {
        ActionIcon(
            Icons.Outlined.RecordVoiceOver,
            stringResource(Res.string.vocals_title),
            iconSize = iconSize,
            hitSize = hitSize,
            tint = if (part != SongPart.Full) DesignColors.Accent else tint,
            onClick = { open = true },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.width(280.dp)) {
            when {
                song == null -> Note(stringResource(Res.string.vocals_streamed))
                state == null || state == SplitState.Failed -> {
                    DropdownMenuItem(
                        text = { Text(stringResource(if (state == null) Res.string.vocals_split else Res.string.vocals_failed), color = DesignColors.Ink) },
                        onClick = { splits.split(song) },
                    )
                    Note(stringResource(Res.string.vocals_split_hint) + " " + stringResource(Res.string.vocals_split_first))
                }
                state == SplitState.Ready -> {
                    SongPart.entries.forEach { choice ->
                        val selected = choice == part
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(
                                        when (choice) {
                                            SongPart.Full -> Res.string.vocals_full
                                            SongPart.Music -> Res.string.vocals_music
                                            SongPart.Vocals -> Res.string.vocals_voice
                                        },
                                    ),
                                    color = if (selected) DesignColors.Accent else DesignColors.Ink,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            },
                            trailingIcon = if (selected) ({ Icon(Icons.Rounded.Check, null, tint = DesignColors.Accent) }) else null,
                            onClick = { play(choice) },
                            modifier = Modifier.semantics { this.selected = selected },
                        )
                    }
                    HorizontalDivider(Modifier.padding(vertical = 4.dp), color = DesignColors.StackNear)
                    DropdownMenuItem(
                        text = { Text(stringResource(Res.string.vocals_delete), color = DesignColors.InkMuted) },
                        onClick = {
                            play(SongPart.Full)
                            open = false
                            splits.remove(song)
                        },
                    )
                }
                else -> {
                    Note(
                        when (state) {
                            is SplitState.GettingModel -> stringResource(Res.string.vocals_getting, percent(state.progress))
                            is SplitState.Splitting -> stringResource(Res.string.vocals_splitting, percent(state.progress))
                            else -> stringResource(Res.string.vocals_waiting)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(Res.string.dialog_cancel), color = DesignColors.Ink) },
                        onClick = { splits.remove(song) },
                    )
                }
            }
        }
    }
}

@Composable
private fun Note(text: String) = Text(
    text,
    Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
    color = DesignColors.InkSecondary,
    fontSize = 13.sp,
    lineHeight = 18.sp,
)

private fun percent(progress: Float) = (progress * 100).toInt().coerceIn(0, 100)

/** Loads the song anew where it stands; a paused one stays paused. */
private fun Player.reloadAsItIs() {
    val playing = status.value.playWhenReady
    reload()
    if (!playing) pause()
}
