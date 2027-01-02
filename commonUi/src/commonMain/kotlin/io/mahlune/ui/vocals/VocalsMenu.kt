package io.mahlune.ui.vocals

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.mahlune.player.PlayableItem
import io.mahlune.player.Player
import io.mahlune.ui.ActionIcon
import io.mahlune.ui.DesignColors
import io.mahlune.ui.SliderA11y
import io.mahlune.ui.SlimSeekBar
import io.mahlune.ui.resources.Res
import io.mahlune.ui.resources.dialog_cancel
import io.mahlune.ui.resources.vocals_delete
import io.mahlune.ui.resources.vocals_failed
import io.mahlune.ui.resources.vocals_full
import io.mahlune.ui.resources.vocals_getting
import io.mahlune.ui.resources.vocals_level
import io.mahlune.ui.resources.vocals_music
import io.mahlune.ui.resources.vocals_music_level
import io.mahlune.ui.resources.vocals_split
import io.mahlune.ui.resources.vocals_split_first
import io.mahlune.ui.resources.vocals_split_hint
import io.mahlune.ui.resources.vocals_splitting
import io.mahlune.ui.resources.vocals_streamed
import io.mahlune.ui.resources.vocals_title
import io.mahlune.ui.resources.vocals_voice
import io.mahlune.ui.resources.vocals_waiting
import io.mahlune.ui.strings.stringResource
import kotlin.math.abs

/** Splits the saved song that plays into music and vocals, and then sets how much of each is heard. */
@Composable
internal fun VocalsAction(splits: VocalSplits, player: Player, current: PlayableItem, tint: Color, iconSize: Dp, hitSize: Dp) {
    var open by remember { mutableStateOf(false) }
    val states by splits.states.collectAsStateWithLifecycle()
    val mixes by splits.mixes.collectAsStateWithLifecycle()
    val song = current as? PlayableItem.LocalMedia
    val key = remember(song) { song?.let(splits::key) }
    val state = states[key]
    val mix = mixes[key] ?: 0f

    fun hear(chosen: Float) {
        if (song == null || chosen == mix) return
        // Its own file is as good as the two parts at full: no need to load it anew to get back there.
        if (!splits.mix(song, chosen) && chosen != 0f) player.reloadAsItIs()
    }

    Box {
        ActionIcon(
            Icons.Outlined.RecordVoiceOver,
            stringResource(Res.string.vocals_title),
            iconSize = iconSize,
            hitSize = hitSize,
            tint = if (mix != 0f) DesignColors.Accent else tint,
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
                    MixSlider(mix, ::hear)
                    HorizontalDivider(Modifier.padding(vertical = 4.dp), color = DesignColors.StackNear)
                    DropdownMenuItem(
                        text = { Text(stringResource(Res.string.vocals_delete), color = DesignColors.InkMuted) },
                        onClick = {
                            val partsPlay = splits.mix(song, 0f)
                            open = false
                            splits.remove(song)
                            if (partsPlay) player.reloadAsItIs()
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

/** The middle is the whole song, the left end its music only, the right end its vocals only. Heard while it is dragged. */
@Composable
private fun MixSlider(mix: Float, onMix: (Float) -> Unit) {
    val music = stringResource(Res.string.vocals_music)
    val full = stringResource(Res.string.vocals_full)
    val vocals = stringResource(Res.string.vocals_voice)
    val at = (mix + 1f) / 2f
    val now = when {
        mix == 0f -> full
        mix == -1f -> music
        mix == 1f -> vocals
        mix < 0f -> stringResource(Res.string.vocals_level, percent(1f + mix))
        else -> stringResource(Res.string.vocals_music_level, percent(1f - mix))
    }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(now, Modifier.fillMaxWidth(), color = DesignColors.Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        SlimSeekBar(
            fraction = at,
            enabled = true,
            onSeek = { onMix(mixAt(it)) },
            onScrub = { if (it != null) onMix(mixAt(it)) },
            trackColor = DesignColors.OutlineSoft,
            fillColor = Color.Transparent,
            skipFractions = listOf(minOf(at, 0.5f) to maxOf(at, 0.5f)),
            skipColor = DesignColors.Accent,
            modifier = Modifier.fillMaxWidth(),
            thumbSize = 20.dp,
            trackHeight = 5.dp,
            barHeight = 44.dp,
            a11y = SliderA11y(stringResource(Res.string.vocals_title), now, 0.05f),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            for ((label, place) in listOf(music to -1f, full to 0f, vocals to 1f)) {
                Text(
                    label,
                    Modifier.clickable(role = Role.Button) { onMix(place) }.padding(vertical = 10.dp),
                    color = if (mix == place) DesignColors.Accent else DesignColors.InkSecondary,
                    fontSize = 13.sp,
                )
            }
        }
    }
}

/** Near the middle and the ends it holds on to them: a finger can't stop on a point. */
internal fun mixAt(fraction: Float): Float {
    val mix = (fraction * 2f - 1f).coerceIn(-1f, 1f)
    return when {
        abs(mix) < 0.08f -> 0f
        mix < -0.95f -> -1f
        mix > 0.95f -> 1f
        else -> mix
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
