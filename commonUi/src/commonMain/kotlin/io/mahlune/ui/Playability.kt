package io.mahlune.ui

import io.mahlune.player.PlayerError
import projectcommon.error.Playability
import projectcommon.error.playabilityOf

internal fun PlayerError.playability(): Playability? = playabilityOf(code)
