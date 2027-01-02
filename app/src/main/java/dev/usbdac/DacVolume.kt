/*
 * Copyright (C) 2026 RedRex Project
 * Licensed under the GNU General Public License v3.0 (GPL-3.0).
 */
package dev.usbdac

import com.music.bitchord.playback.audio.bitperfect.usb.redrex.UsbDacController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Hardware Feature Unit volume backed by the RedRex native driver.
 *
 * Writes are queued on one thread, mirroring the contract the app expects:
 * a confirmed write lands in [knownState], a failed one is reported as
 * [DacEvent.VolumeWriteFailed] so the app's writer can retry it. The level
 * the DAC had before this driver first turned it down is remembered per
 * attachment so [handBack] can give it back; nothing is invented when the
 * DAC does not answer a read.
 */
class DacVolume internal constructor(
    private val controller: UsbDacController,
    val range: VolumeRange,
    val hasMute: Boolean,
    availableInitial: Boolean,
    initialDb: Double,
    initialMuted: Boolean?,
    startupLimitDb: Double,
    private val registryKey: String,
    private val onEvent: (DacEvent) -> Unit,
) {
    data class State(val db: Double, val muted: Boolean?)

    data class Startup(val limitDb: Double)

    var available: Boolean = availableInitial
        private set

    val startup: Startup = Startup(startupLimitDb)

    private val mutableState = MutableStateFlow(State(initialDb, initialMuted))
    val state: StateFlow<State> = mutableState

    private val mutableKnownState =
        MutableStateFlow<State?>(if (availableInitial) State(initialDb, initialMuted) else null)
    val knownState: StateFlow<State?> = mutableKnownState

    @Volatile
    private var closed = false

    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "RedRex-usb-volume").apply { isDaemon = true }
    }

    fun setDb(db: Double) {
        if (closed) return
        if (!available) {
            onEvent(DacEvent.VolumeWriteFailed(unavailableError()))
            return
        }
        val target = clampDb(db)
        executor.execute {
            if (closed) return@execute
            if (runCatching { controller.setVolumeDb(target) }.getOrDefault(false)) {
                noteState(target, mutableState.value.muted)
            } else {
                onEvent(
                    DacEvent.VolumeWriteFailed(
                        DacException(DacErrorCode.CONTROL, "hardware volume write failed"),
                    ),
                )
            }
        }
    }

    fun setMute(muted: Boolean) {
        if (closed) return
        if (!available || !hasMute) {
            onEvent(DacEvent.VolumeWriteFailed(unavailableError()))
            return
        }
        executor.execute {
            if (closed) return@execute
            if (runCatching { controller.setMute(muted) }.getOrDefault(false)) {
                noteState(mutableState.value.db, muted)
            } else {
                onEvent(
                    DacEvent.VolumeWriteFailed(
                        DacException(DacErrorCode.CONTROL, "hardware mute write failed"),
                    ),
                )
            }
        }
    }

    /** Blocking read-back. Throws [DacException] when the DAC does not answer. */
    fun refresh(): State {
        val db = runCatching { controller.getVolumeDb() }.getOrNull()
            ?: throw unavailableError()
        val muted = if (hasMute) runCatching { controller.getMute() }.getOrNull() else null
        val next = State(clampDb(db), muted)
        mutableState.value = next
        mutableKnownState.value = next
        return next
    }

    /** Synchronous first write before audio starts; throws on failure. */
    fun applyInitialHandoff(db: Double, muted: Boolean = false) {
        if (!available) throw unavailableError()
        val target = clampDb(db)
        if (!runCatching { controller.setVolumeDb(target) }.getOrDefault(false)) {
            throw DacException(DacErrorCode.CONTROL, "hardware volume write failed")
        }
        var nextMuted = mutableState.value.muted
        if (hasMute) {
            if (!runCatching { controller.setMute(muted) }.getOrDefault(false)) {
                throw DacException(DacErrorCode.CONTROL, "hardware mute write failed")
            }
            nextMuted = muted
        }
        noteState(target, nextMuted)
    }

    /**
     * Gives the DAC back the level it had before this driver first turned it
     * down on this attachment. Returns true when a level had to be written.
     */
    fun handBack(): Boolean {
        val original = UsbDac.originalVolume(registryKey) ?: return false
        val current = runCatching { refresh() }.getOrNull()
        val levelMatches = current != null && abs(current.db - original.db) <= MATCH_DB
        val muteMatches = !hasMute || original.muted == null || current?.muted == original.muted
        if (levelMatches && muteMatches) {
            UsbDac.clearOriginalVolume(registryKey)
            return false
        }
        applyInitialHandoff(original.db, original.muted ?: false)
        UsbDac.clearOriginalVolume(registryKey)
        return true
    }

    internal fun noteState(db: Double, muted: Boolean?) {
        val next = State(clampDb(db), muted)
        mutableState.value = next
        mutableKnownState.value = next
    }

    internal fun markUnavailable() {
        available = false
        mutableKnownState.value = null
    }

    internal fun close() {
        closed = true
        executor.shutdown()
    }

    private fun clampDb(db: Double): Double =
        if (db.isFinite()) db.coerceIn(range.minDb, range.maxDb) else range.minDb

    private fun unavailableError(): DacException =
        DacException(DacErrorCode.VOLUME_UNAVAILABLE, "hardware volume control unavailable")

    private companion object {
        const val MATCH_DB = 1.0
    }
}
