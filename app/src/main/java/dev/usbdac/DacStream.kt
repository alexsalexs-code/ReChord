/*
 * Copyright (C) 2026 RedRex Project
 * Licensed under the GNU General Public License v3.0 (GPL-3.0).
 */
package dev.usbdac

import com.music.bitchord.playback.audio.bitperfect.usb.redrex.PcmFormat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer
import kotlin.math.roundToLong

/** PCM sink the app writes to. Implemented by [DacStream]; DoP wraps it. */
interface PcmOutput {
    val writableBytes: Int
    val playedFrames: Long
    val latencyFrames: Long
    val isDrained: Boolean
    val bitPerfect: StateFlow<BitPerfectState>
    fun write(buffer: ByteBuffer): Int
    fun play()
    fun pause()
    fun flush()
    fun drain()
    fun close()
    fun setSoftwareGain(gain: Float)
}

/**
 * One PCM stream over the RedRex native driver.
 *
 * The facade owns a byte ring sized from [DacConfig] so the app can
 * pre-buffer while paused, and a pump thread feeds the native ring keeping
 * only about `busQueueMs` queued towards the DAC. Played frames are an
 * estimate from that queue model (the native side reports accepted frames,
 * underruns and transfer errors, not a played counter), capped at what was
 * accepted; they are never used to claim verification.
 */
class DacStream internal constructor(
    private val session: DacSession,
    val format: StreamFormat,
    private val config: DacConfig,
) : PcmOutput {

    private val frameBytes: Int = format.bytesPerFrame.coerceAtLeast(1)
    private val lock = Any()

    private val ringCapacityBytes: Int = run {
        val byCapacity = format.sampleRate.toLong() *
            config.bufferCapacityMs.coerceAtLeast(50) / 1_000L * frameBytes
        byCapacity.coerceIn(64L * 1024L, 8L * 1024L * 1024L).toInt()
    }
    private val ring = ByteArray(ringCapacityBytes)
    private var ringHead = 0
    private var ringSize = 0

    private val mutableState = MutableStateFlow(StreamState.PAUSED)
    val state: StateFlow<StreamState> = mutableState

    private val blockerReason: String =
        "RedRex USB driver does not consume feedback or verify the DAC clock"
    private val mutableBitPerfect = MutableStateFlow<BitPerfectState>(
        BitPerfectState.NotVerified(blockerFor(1f), blockerReason),
    )
    override val bitPerfect: StateFlow<BitPerfectState> = mutableBitPerfect

    @Volatile
    private var softwareGain: Float = 1f

    @Volatile
    private var closed = false

    @Volatile
    private var failure: DacException? = null

    private var playing = false
    private var draining = false
    private var nativeStarted = false
    private var generation = 0L
    private var pumpThread: Thread? = null

    // Frame accounting. Totals run since the stream opened; the epoch pair
    // restarts on flush, matching the app's accepted-frame counter.
    private var totalAcceptedFrames = 0L
    private var epochAcceptedFrames = 0L
    private var nativeAcceptedFrames = 0L
    private var epochPlayedBase = 0L
    private var queueFramesEstimate = 0.0
    private var lastQueueUpdateNs = 0L

    private val nativeBase = runCatching { session.controller.stats() }.getOrNull()
    private var pausedUnderrunStart: Long? = null
    private var pausedUnderruns = 0L
    private var lastLostFrames = 0L

    private var zeroAcceptSinceNs = 0L
    private var lastPumpNs = 0L
    private var maxPumpGapUs = 0L
    private var pumpGapOver10ms = 0L
    private var pumpGapOver50ms = 0L
    private var lastTurnaroundUs = 0L
    private var maxTurnaroundUs = 0L

    override val writableBytes: Int
        get() = synchronized(lock) {
            val free = ringCapacityBytes - ringSize
            (free / frameBytes) * frameBytes
        }

    override val playedFrames: Long
        get() = synchronized(lock) {
            updateQueueModelLocked()
            playedEpochLocked()
        }

    override val latencyFrames: Long
        get() = synchronized(lock) {
            updateQueueModelLocked()
            ringSize / frameBytes + queueFramesEstimate.roundToLong()
        }

    override val isDrained: Boolean
        get() = synchronized(lock) {
            updateQueueModelLocked()
            checkDrainedLocked()
            mutableState.value == StreamState.DRAINED
        }

    override fun write(buffer: ByteBuffer): Int {
        failure?.let { throw it }
        if (closed) throw DacException(DacErrorCode.BUSY, "USB stream closed")
        val remaining = buffer.remaining()
        if (remaining <= 0) return 0
        val gain = softwareGain
        synchronized(lock) {
            val free = ringCapacityBytes - ringSize
            val accepted = minOf(remaining, (free / frameBytes) * frameBytes)
            if (accepted <= 0) return 0
            val bytes = ByteArray(accepted)
            val view = buffer.duplicate()
            view.limit(view.position() + accepted)
            view.get(bytes)
            if (gain != 1f) applyGain(bytes, gain)
            ringPutLocked(bytes)
            val frames = (accepted / frameBytes).toLong()
            totalAcceptedFrames += frames
            epochAcceptedFrames += frames
            buffer.position(buffer.position() + accepted)
            return accepted
        }
    }

    override fun play() {
        synchronized(lock) {
            if (closed || failure != null || playing) return
            startNativeLocked()
            playing = true
            draining = false
            zeroAcceptSinceNs = 0L
            resumeUnderrunAccountingLocked()
            mutableState.value = StreamState.PLAYING
            ensurePumpLocked()
        }
    }

    override fun pause() {
        synchronized(lock) {
            if (closed || !playing) return
            playing = false
            draining = false
            zeroAcceptSinceNs = 0L
            // The native side keeps clocking silence so the DAC stays claimed
            // and locked; its underrun counter is offset for the pause.
            pausedUnderrunStart = runCatching { session.controller.stats().underruns }.getOrNull()
            mutableState.value = StreamState.PAUSED
        }
    }

    override fun flush() {
        synchronized(lock) {
            if (closed) return
            generation++
            ringHead = 0
            ringSize = 0
            playing = false
            draining = false
            updateQueueModelLocked()
            epochPlayedBase = nativeAcceptedFrames - queueFramesEstimate.roundToLong()
            epochAcceptedFrames = 0L
            if (nativeStarted) {
                // Discard whatever the native ring still holds from before
                // the seek; the next play claims and clocks the DAC again.
                runCatching { session.controller.stop() }
                nativeStarted = false
            }
            queueFramesEstimate = 0.0
            epochPlayedBase = nativeAcceptedFrames
            pausedUnderrunStart = null
            mutableState.value = StreamState.PAUSED
        }
    }

    override fun drain() {
        synchronized(lock) {
            if (closed || failure != null) return
            if (ringSize > 0 || epochAcceptedFrames > 0L) startNativeLocked()
            playing = true
            draining = true
            resumeUnderrunAccountingLocked()
            mutableState.value = StreamState.DRAINING
            if (nativeStarted) ensurePumpLocked()
            updateQueueModelLocked()
            checkDrainedLocked()
        }
    }

    override fun close() {
        val pump: Thread?
        synchronized(lock) {
            if (closed) return
            closed = true
            playing = false
            draining = false
            if (nativeStarted) {
                runCatching { session.controller.stop() }
                nativeStarted = false
            }
            mutableState.value = StreamState.CLOSED
            pump = pumpThread
        }
        if (pump != null && pump !== Thread.currentThread()) {
            pump.interrupt()
            runCatching { pump.join(250L) }
        }
        session.streamClosed(this)
    }

    override fun setSoftwareGain(gain: Float) {
        val next = if (gain.isFinite()) gain.coerceIn(0f, 1f) else 1f
        val previousBlocker = (mutableBitPerfect.value as? BitPerfectState.NotVerified)?.blocker
        softwareGain = next
        val blocker = blockerFor(next)
        mutableBitPerfect.value = BitPerfectState.NotVerified(blocker, blockerReason)
        if (previousBlocker != null && previousBlocker != blocker) {
            session.emit(DacEvent.BitPerfectChanged)
        }
    }

    fun stats(): DacStreamStats {
        val native = runCatching { session.controller.stats() }.getOrNull()
        synchronized(lock) {
            updateQueueModelLocked()
            if (native != null) {
                if (nativeStarted && playing && !native.streaming && !closed && failure == null) {
                    failLocked(
                        DacException(DacErrorCode.DEVICE_LOST, "USB DAC stopped streaming"),
                    )
                }
            }
            val underruns = if (native == null) {
                0L
            } else {
                var value = native.underruns - (nativeBase?.underruns ?: 0L) - pausedUnderruns
                pausedUnderrunStart?.let { value -= native.underruns - it }
                value.coerceAtLeast(0L)
            }
            val transferErrors = if (native == null) {
                0L
            } else {
                (native.transferErrors - (nativeBase?.transferErrors ?: 0L)).coerceAtLeast(0L)
            }
            val framesPerPacket = maxOf(1L, (format.sampleRate.toLong() + 7_999L) / 8_000L)
            val lost = transferErrors * 8L * framesPerPacket
            if (lost > lastLostFrames && failure == null && !closed) {
                lastLostFrames = lost
                session.emit(DacEvent.LostFrames)
            }
            val playedTotal = (nativeAcceptedFrames - queueFramesEstimate.roundToLong())
                .coerceAtLeast(0L)
            val queued = ringSize / frameBytes + queueFramesEstimate.roundToLong()
            val latencyMs = if (format.sampleRate > 0) {
                queued * 1_000.0 / format.sampleRate
            } else {
                0.0
            }
            return DacStreamStats(
                state = mutableState.value,
                bitPerfect = false,
                bitPerfectBlocker = blockerFor(softwareGain),
                softwareGain = softwareGain,
                underruns = underruns,
                lostFrames = lost,
                urbTimeouts = transferErrors,
                completedTransfers = playedTotal / (8L * framesPerPacket),
                framesWritten = totalAcceptedFrames,
                framesCompleted = playedTotal,
                playedFrames = playedTotal,
                latencyFrames = queued,
                latencyMs = latencyMs,
                queuedFrames = queued,
                bufferMs = latencyMs.roundToLong(),
                bufferTargetMs = config.bufferTargetMs.toLong(),
                bufferCapacityMs = config.bufferCapacityMs.toLong(),
                transferQueueDepth = 8,
                lastTurnaroundUs = lastTurnaroundUs,
                maxTurnaroundUs = maxTurnaroundUs,
                lastSubmitGapUs = 0L,
                maxSubmitGapUs = maxPumpGapUs,
                effectiveRateHz = if (nativeStarted) format.sampleRate.toDouble() else 0.0,
                feedbackActive = false,
                feedbackAgeMs = null,
                feedbackRateHz = null,
                feedbackStale = false,
                feedbackLocked = false,
                workerGapOver10ms = pumpGapOver10ms,
                workerGapOver50ms = pumpGapOver50ms,
                maxWorkerGapUs = maxPumpGapUs,
                maxWorkerLoopGapUs = maxPumpGapUs,
            )
        }
    }

    private fun blockerFor(gain: Float): BitPerfectBlocker = when {
        format.pacing == Pacing.Unsynchronized && gain < 1f -> BitPerfectBlocker.SOFTWARE_GAIN
        format.pacing == Pacing.Unsynchronized -> BitPerfectBlocker.UNSYNCHRONIZED_ASYNC
        else -> BitPerfectBlocker.CLOCK_UNVERIFIED
    }

    private fun startNativeLocked() {
        if (nativeStarted) return
        val error = runCatching {
            session.controller.start(
                PcmFormat(
                    sampleRate = format.sampleRate,
                    bits = format.validBits,
                    channels = format.channels,
                ),
            )
        }.getOrElse { it.message ?: "USB DAC start failed" }
        if (error != null) {
            val mapped = UsbDac.mapNativeError(error, DacErrorCode.OPEN_FAILED)
            failLocked(mapped)
            throw mapped
        }
        nativeStarted = true
        lastQueueUpdateNs = System.nanoTime()
    }

    private fun failLocked(error: DacException) {
        if (failure != null) return
        failure = error
        playing = false
        draining = false
        mutableState.value = StreamState.FAILED
        if (error.code == DacErrorCode.DEVICE_LOST) session.markLost()
        session.emit(DacEvent.StreamFailed(error))
    }

    private fun resumeUnderrunAccountingLocked() {
        val start = pausedUnderrunStart ?: return
        pausedUnderrunStart = null
        val now = runCatching { session.controller.stats().underruns }.getOrNull() ?: return
        pausedUnderruns += (now - start).coerceAtLeast(0L)
    }

    private fun playedEpochLocked(): Long {
        val playedTotal = nativeAcceptedFrames - queueFramesEstimate.roundToLong()
        return (playedTotal - epochPlayedBase).coerceIn(0L, epochAcceptedFrames)
    }

    private fun updateQueueModelLocked() {
        val now = System.nanoTime()
        if (lastQueueUpdateNs == 0L) {
            lastQueueUpdateNs = now
            return
        }
        val elapsedNs = now - lastQueueUpdateNs
        lastQueueUpdateNs = now
        if (!nativeStarted || elapsedNs <= 0L) return
        val drainedFrames = elapsedNs.toDouble() * format.sampleRate / 1_000_000_000.0
        queueFramesEstimate = (queueFramesEstimate - drainedFrames).coerceAtLeast(0.0)
    }

    private fun checkDrainedLocked() {
        if (!draining || closed || failure != null) return
        if (ringSize == 0 && queueFramesEstimate <= 0.5) {
            draining = false
            playing = false
            mutableState.value = StreamState.DRAINED
        }
    }

    private fun ensurePumpLocked() {
        if (pumpThread?.isAlive == true) return
        val thread = Thread({ pumpLoop() }, "RedRex-usb-pump")
        thread.isDaemon = true
        thread.priority = if (config.realtimePriority) Thread.MAX_PRIORITY else Thread.NORM_PRIORITY
        pumpThread = thread
        thread.start()
    }

    private fun pumpLoop() {
        while (!closed) {
            val startedNs = System.nanoTime()
            synchronized(lock) {
                if (lastPumpNs != 0L && playing) {
                    val gapUs = (startedNs - lastPumpNs) / 1_000L
                    if (gapUs > maxPumpGapUs) maxPumpGapUs = gapUs
                    if (gapUs > 10_000L) pumpGapOver10ms++
                    if (gapUs > 50_000L) pumpGapOver50ms++
                }
                lastPumpNs = startedNs
            }
            pumpOnce()
            val nativeStreaming = runCatching { session.controller.stats().streaming }
                .getOrDefault(true)
            synchronized(lock) {
                if (nativeStarted && playing && !nativeStreaming && !closed &&
                    failure == null
                ) {
                    failLocked(
                        DacException(DacErrorCode.DEVICE_LOST, "USB DAC stopped streaming"),
                    )
                }
            }
            synchronized(lock) {
                val turnaroundUs = (System.nanoTime() - startedNs) / 1_000L
                lastTurnaroundUs = turnaroundUs
                if (turnaroundUs > maxTurnaroundUs) maxTurnaroundUs = turnaroundUs
                updateQueueModelLocked()
                checkDrainedLocked()
            }
            try {
                Thread.sleep(PUMP_INTERVAL_MS)
            } catch (_: InterruptedException) {
                if (closed) return
            }
        }
    }

    private fun pumpOnce() {
        val chunk: ByteArray
        val chunkGeneration: Long
        synchronized(lock) {
            if (closed || failure != null || !playing || !nativeStarted || ringSize == 0) return
            updateQueueModelLocked()
            val queueTargetFrames =
                format.sampleRate.toLong() * config.busQueueMs.coerceAtLeast(4) / 1_000L
            val roomFrames = queueTargetFrames - queueFramesEstimate.roundToLong()
            if (roomFrames <= 0L) return
            val chunkFrames = minOf(
                ringSize / frameBytes,
                roomFrames.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                maxOf(1, format.sampleRate * PUMP_CHUNK_MS / 1_000),
            )
            if (chunkFrames <= 0) return
            chunk = ringPeekLocked(chunkFrames * frameBytes)
            chunkGeneration = generation
        }
        val accepted = runCatching { session.controller.writePcm(chunk, 0, chunk.size) }
            .getOrDefault(-1)
        synchronized(lock) {
            if (accepted < 0) {
                if (!closed && failure == null) {
                    failLocked(DacException(DacErrorCode.TRANSFER, "USB DAC write failed"))
                }
                return
            }
            val acceptedFrames = (accepted / frameBytes).toLong()
            if (acceptedFrames == 0L && playing && !closed && failure == null) {
                // The queue model said there was room towards the DAC, yet
                // the native ring took nothing: the DAC is not consuming.
                val nowNs = System.nanoTime()
                if (zeroAcceptSinceNs == 0L) {
                    zeroAcceptSinceNs = nowNs
                } else if (nowNs - zeroAcceptSinceNs > STALL_FAIL_NS) {
                    failLocked(
                        DacException(DacErrorCode.TRANSFER, "USB DAC stopped accepting audio"),
                    )
                }
            } else {
                zeroAcceptSinceNs = 0L
            }
            if (acceptedFrames > 0L) {
                nativeAcceptedFrames += acceptedFrames
                queueFramesEstimate += acceptedFrames.toDouble()
                if (chunkGeneration == generation) {
                    ringConsumeLocked((acceptedFrames * frameBytes).toInt())
                }
            }
        }
    }

    private fun ringPutLocked(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val tail = (ringHead + ringSize) % ringCapacityBytes
            val count = minOf(bytes.size - offset, ringCapacityBytes - tail)
            System.arraycopy(bytes, offset, ring, tail, count)
            ringSize += count
            offset += count
        }
    }

    private fun ringPeekLocked(count: Int): ByteArray {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val pos = (ringHead + offset) % ringCapacityBytes
            val part = minOf(count - offset, ringCapacityBytes - pos)
            System.arraycopy(ring, pos, out, offset, part)
            offset += part
        }
        return out
    }

    private fun ringConsumeLocked(count: Int) {
        val consumed = minOf(count, ringSize)
        ringHead = (ringHead + consumed) % ringCapacityBytes
        ringSize -= consumed
    }

    /** Scales interleaved integer PCM in place; gain 1 never reaches here. */
    private fun applyGain(bytes: ByteArray, gain: Float) {
        val subslot = format.subslotBytes
        if (subslot !in 2..4) return
        var offset = 0
        while (offset + subslot <= bytes.size) {
            var value = 0L
            for (b in subslot - 1 downTo 0) {
                value = (value shl 8) or (bytes[offset + b].toLong() and 0xFFL)
            }
            val shift = 64 - subslot * 8
            val signed = (value shl shift) shr shift
            val scaled = (signed * gain.toDouble()).roundToLong()
            val limit = (1L shl (subslot * 8 - 1)) - 1L
            val clamped = scaled.coerceIn(-limit - 1L, limit)
            for (b in 0 until subslot) {
                bytes[offset + b] = ((clamped shr (8 * b)) and 0xFFL).toByte()
            }
            offset += subslot
        }
    }

    private companion object {
        const val PUMP_INTERVAL_MS = 5L
        const val PUMP_CHUNK_MS = 20
        const val STALL_FAIL_NS = 1_000_000_000L
    }
}

/**
 * DoP output. This driver does not implement DoP, so writes fail honestly
 * with [DacErrorCode.UNSUPPORTED] and the app falls back instead of sending
 * DoP markers to a DAC as PCM noise. Capabilities never advertise DoP, so
 * the app should not normally construct this at all.
 */
class DsdDopOutput(
    val target: PcmOutput,
    val channels: Int,
    val slotBytes: Int,
    val confirmedDop: Boolean,
) : PcmOutput {
    override val writableBytes: Int = 0
    override val playedFrames: Long get() = target.playedFrames
    override val latencyFrames: Long get() = target.latencyFrames
    override val isDrained: Boolean get() = target.isDrained
    override val bitPerfect: StateFlow<BitPerfectState> get() = target.bitPerfect

    override fun write(buffer: ByteBuffer): Int =
        throw DacException(DacErrorCode.UNSUPPORTED, "DoP is not supported by the RedRex USB driver")

    override fun play() = target.play()
    override fun pause() = target.pause()
    override fun flush() = target.flush()
    override fun drain() = target.drain()
    override fun close() = target.close()
    override fun setSoftwareGain(gain: Float) = target.setSoftwareGain(gain)
}
