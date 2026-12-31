package io.mahlune.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.delay
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.outputVolume
import platform.AVKit.AVRoutePickerView
import platform.CoreGraphics.CGRectMake
import platform.MediaPlayer.MPVolumeView
import platform.UIKit.UIApplication
import platform.UIKit.UIButton
import platform.UIKit.UIControlEventTouchUpInside
import platform.UIKit.UIControlEventValueChanged
import platform.UIKit.UISlider

/**
 * iOS lets an app change the volume only through an [MPVolumeView]'s slider: one sits in the window, off to the side,
 * and the app's own slider drives it.
 */
@OptIn(ExperimentalForeignApi::class)
private class IosVolume : SystemVolume {
    private val view = MPVolumeView(CGRectMake(-1000.0, -1000.0, 100.0, 40.0))
    private val session = AVAudioSession.sharedInstance()
    override var level by mutableFloatStateOf(session.outputVolume)
        private set

    fun attach() {
        UIApplication.sharedApplication.keyWindow?.insertSubview(view, atIndex = 0)
    }

    fun detach() = view.removeFromSuperview()

    fun read() {
        level = session.outputVolume
    }

    override fun set(level: Float) {
        val slider = view.subviews.firstNotNullOfOrNull { it as? UISlider } ?: return
        this.level = level
        slider.setValue(level, animated = false)
        slider.sendActionsForControlEvents(UIControlEventValueChanged)
    }
}

@Composable
internal actual fun rememberSystemVolume(): SystemVolume? {
    val volume = remember { IosVolume() }
    DisposableEffect(volume) {
        volume.attach()
        onDispose { volume.detach() }
    }
    // The volume buttons move it too.
    LaunchedEffect(volume) {
        while (true) {
            delay(400)
            volume.read()
        }
    }
    return volume
}

/** iOS opens its AirPlay sheet only from an [AVRoutePickerView]'s button: one sits off to the side, pressed by the app's own. */
@OptIn(ExperimentalForeignApi::class)
@Composable
internal actual fun rememberRoutePicker(): RoutePicker? {
    val picker = remember { AVRoutePickerView(CGRectMake(-1000.0, -1000.0, 44.0, 44.0)) }
    DisposableEffect(picker) {
        UIApplication.sharedApplication.keyWindow?.insertSubview(picker, atIndex = 0)
        onDispose { picker.removeFromSuperview() }
    }
    return remember(picker) {
        RoutePicker(airPlay = true) {
            picker.subviews.firstNotNullOfOrNull { it as? UIButton }?.sendActionsForControlEvents(UIControlEventTouchUpInside)
        }
    }
}
