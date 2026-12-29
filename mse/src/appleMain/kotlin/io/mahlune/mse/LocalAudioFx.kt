package io.mahlune.mse

import io.mahlune.mse.cinterop.mse_local_fx_attach
import io.mahlune.mse.cinterop.mse_local_fx_create
import io.mahlune.mse.cinterop.mse_local_fx_destroy
import io.mahlune.mse.cinterop.mse_local_fx_set
import kotlinx.cinterop.COpaque
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.objcPtr
import kotlinx.cinterop.usePinned
import platform.AVFoundation.AVPlayerItem

/** The in-app equalizer for files AVPlayer plays: the same native effect the streamed audio goes through. */
@OptIn(ExperimentalForeignApi::class)
class LocalAudioFx {
    private var handle = mse_local_fx_create()

    /** [bands] in dB, ten of them; all zeros with a [width] of 1 passes the samples through untouched. */
    fun set(bands: FloatArray, bassDb: Float, width: Float, preampDb: Float) {
        require(bands.size == 10) { "expected 10 bands, got ${bands.size}" }
        bands.usePinned { mse_local_fx_set(handle, it.addressOf(0), bassDb, width, preampDb) }
    }

    /** Runs [item]'s audio through the effect. False when it has no audio track to tap. */
    fun attach(item: AVPlayerItem): Boolean =
        handle != null && mse_local_fx_attach(handle, interpretCPointer<COpaque>(item.objcPtr())) != 0

    fun release() {
        mse_local_fx_destroy(handle)
        handle = null
    }
}
