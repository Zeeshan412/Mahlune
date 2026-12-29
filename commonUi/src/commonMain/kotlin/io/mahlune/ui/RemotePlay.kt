package io.mahlune.ui

import io.mahlune.player.PlayableItem
import io.mahlune.player.Player
import io.mahlune.player.QueueSource
import io.mahlune.remoteplay.RemoteController
import io.mahlune.remoteplay.RemoteDevice
import io.mahlune.remoteplay.RemoteDeviceIdentity
import io.mahlune.remoteplay.RemoteDeviceVolumeHost
import io.mahlune.remoteplay.RemoteDevices
import io.mahlune.remoteplay.RemoteDevicesApi
import io.mahlune.remoteplay.RemoteHost
import io.mahlune.remoteplay.RemoteLiveHost
import io.mahlune.remoteplay.defaultRemoteDeviceName
import io.mahlune.remoteplay.remoteDeviceName
import io.mahlune.settings.AppSettings
import io.mahlune.settings.SettingsStore
import io.mahlune.settings.flow
import io.mahlune.mahluneaccount.MahluneAccountState
import io.mahlune.mahluneaccount.MahluneAccounts
import kmpcommon.log.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/**
 * Remote play among the devices of one mahlune account, against its service: [devices] is this device controlling
 * another ([controls]: a phone plays on a TV or a computer, a computer on a TV), and a TV or desktop ([hosts]) lets
 * itself be controlled.
 *
 * Such a device publishes itself, listens on the local network and serves [player] to its controllers while an
 * account is signed in and [AppSettings.remoteControlAllowed] is on; once either turns false it stops listening and
 * withdraws its record. An app that merely closes withdraws nothing: the account lists the device as offline.
 * [queueSource] rebuilds the source of a queue a controller sent, from its resume token. [onPlayTaken] runs on the
 * main thread each time a controller put a song up ([RemoteHost]). [player] is this device's
 * own, and [live] its own live mode, which a controller then steers. [playingOn] names the device this one plays on
 * ([RemotePlayMode]): meanwhile nobody controls this one. [deviceVolume] is this device's system volume, for its
 * controllers. [scope] is a main one: the player is driven on it.
 */
class RemotePlay internal constructor(
    api: RemoteDevicesApi,
    accounts: MahluneAccounts,
    player: Player,
    settings: SettingsStore,
    queueSource: (resumeToken: String, queued: List<PlayableItem>) -> QueueSource?,
    scope: CoroutineScope,
    logger: Logger?,
    onPlayTaken: () -> Unit = {},
    live: RemoteLiveHost? = null,
    playingOn: StateFlow<String?> = MutableStateFlow(null),
    deviceVolume: RemoteDeviceVolumeHost? = null,
) {
    /** Whether others may control this device: a TV or a desktop. */
    val hosts: Boolean = !platformUsesTouch

    /** Whether this device plays on others: a phone or a computer. A TV is only played on. */
    val controls: Boolean = !platformIsTelevision

    /** Whether this device plays on [device]: a phone on any, a computer on a TV only. */
    internal fun playsOn(device: RemoteDevice): Boolean = controls && (!hosts || device.kind == RemoteDeviceIdentity.KIND_TV)

    private val kind = if (platformIsTelevision) RemoteDeviceIdentity.KIND_TV else RemoteDeviceIdentity.KIND_DESKTOP

    @Volatile
    private var deviceName: String? = null

    private val naming = scope.launch(Dispatchers.IO) {
        deviceName = remoteDeviceName(defaultRemoteDeviceName(), fallback = "").ifEmpty { null }
    }

    /**
     * The controlling end: the account's devices, the connection to the one picked, and that device as a player.
     * [RemotePlayMode] routes the app's playback through it.
     */
    val devices = RemoteDevices(
        api,
        accounts::sessionToken,
        accounts::sessionEnded,
        scope,
        logger,
        controllerName = { deviceName },
        controllerId = accounts::installId,
    )

    private val host = if (hosts) {
        RemoteHost(player, ::identity, scope, queueSource = queueSource, onPlayTaken = onPlayTaken, live = live, playingOn = playingOn, deviceVolume = deviceVolume)
    } else {
        null
    }

    /** The devices controlling this one now. */
    val controllers: StateFlow<List<RemoteController>> = host?.controllers ?: MutableStateFlow(emptyList())

    init {
        if (host != null) {
            scope.launch {
                val signedIn = accounts.state.map { it is MahluneAccountState.SignedIn }
                combine(signedIn, settings.flow(AppSettings.remoteControlAllowed)) { signed, allowed -> signed && allowed }
                    .distinctUntilChanged()
                    .collectLatest { published ->
                        if (!published) {
                            devices.unpublish()
                            return@collectLatest
                        }
                        naming.join()
                        while (true) {
                            devices.publish(host, ::identity)
                            // It returns when its session ended; one that replaced it without a sign-out is published next.
                            delay(REPUBLISH_WAIT_MS)
                        }
                    }
            }
        }
    }

    private fun identity() = RemoteDeviceIdentity(deviceName ?: kind, kind)

    private companion object {
        const val REPUBLISH_WAIT_MS = 30_000L
    }
}
