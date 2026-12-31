package io.mahlune.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.MediaRouter2
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

private class AndroidVolume(private val audio: AudioManager) : SystemVolume {
    private val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    override var level by mutableFloatStateOf(steps() / max.toFloat())
        private set

    private fun steps() = audio.getStreamVolume(AudioManager.STREAM_MUSIC)

    fun read() {
        // Android has some fifteen steps: the slider stays under the finger between two of them.
        if ((level * max).roundToInt() != steps()) level = steps() / max.toFloat()
    }

    override fun set(level: Float) {
        this.level = level.coerceIn(0f, 1f)
        val step = (this.level * max).roundToInt()
        try {
            if (step != steps()) audio.setStreamVolume(AudioManager.STREAM_MUSIC, step, 0)
        } catch (_: SecurityException) {
            // Do Not Disturb refuses some changes.
            read()
        }
    }
}

@Composable
internal actual fun rememberSystemVolume(): SystemVolume? {
    val context = LocalContext.current.applicationContext
    val volume = remember(context) {
        (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).takeIf { !it.isVolumeFixed }?.let(::AndroidVolume)
    } ?: return null
    DisposableEffect(context, volume) {
        // The volume buttons move it too, and headphones have a volume of their own.
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = volume.read()
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(VOLUME_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        volume.read()
        onDispose { context.unregisterReceiver(receiver) }
    }
    return volume
}

/** AudioManager.VOLUME_CHANGED_ACTION, which the SDK hides. */
private const val VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"

@Composable
internal actual fun rememberRoutePicker(): RoutePicker? {
    val context = LocalContext.current
    return remember(context) { RoutePicker(airPlay = false) { showOutputs(context) } }
}

/** Android's own output list, where each version keeps it; the Bluetooth settings where there is none. */
private fun showOutputs(context: Context) {
    if (Build.VERSION.SDK_INT >= 34 && runCatching { MediaRouter2.getInstance(context).showSystemOutputSwitcher() }.getOrDefault(false)) return
    if (Build.VERSION.SDK_INT >= 31) {
        val dialog = Intent("com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG")
            .setPackage("com.android.systemui").putExtra("package_name", context.packageName)
        if (runCatching { context.packageManager.queryBroadcastReceivers(dialog, 0).isNotEmpty() }.getOrDefault(false)) {
            context.sendBroadcast(dialog)
            return
        }
    }
    val panel = Intent("com.android.settings.panel.action.MEDIA_OUTPUT")
        .putExtra("com.android.settings.panel.extra.PACKAGE_NAME", context.packageName)
    if (Build.VERSION.SDK_INT >= 29 && open(context, panel)) return
    open(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
}

private fun open(context: Context, intent: Intent): Boolean =
    runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
