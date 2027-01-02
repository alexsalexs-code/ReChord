/*
 * Copyright (C) 2026 RedRex Project
 * Licensed under the GNU General Public License v3.0 (GPL-3.0).
 */
package dev.usbdac

import com.music.bitchord.playback.audio.bitperfect.usb.redrex.UsbDacController
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.ln

/**
 * An open UAC2 DAC session over the RedRex native driver. The Android USB
 * connection and claimed interfaces are held until [close]; streams can be
 * parked and re-opened on the same session for rate changes.
 */
class DacSession internal constructor(
    val info: DacDeviceInfo,
    val config: DacConfig,
    val capabilities: DacCapabilities,
    internal val controller: UsbDacController,
    internal val parsed: ParsedDescriptors,
    val volume: DacVolume?,
    private val eventsFlow: MutableSharedFlow<DacEvent>,
) {
    val events: SharedFlow<DacEvent> = eventsFlow

    private val mutableState = MutableStateFlow(DacState.OPEN)
    val state: StateFlow<DacState> = mutableState

    // Close is synchronous in this driver: the host connection is released
    // before close() returns, so hand-back is never left pending.
    private val mutableUsbHandBack =
        MutableStateFlow<UsbHostHandBack>(UsbHostHandBack.Released)
    val usbHandBack: StateFlow<UsbHostHandBack> = mutableUsbHandBack

    private val lock = Any()
    private var closed = false
    private var currentStream: DacStream? = null

    /**
     * Negotiates a PCM format this driver can really stream, or throws
     * [DacException] with [DacErrorCode.UNSUPPORTED] so the app falls back.
     * DSD/DoP, strict clock verification and DACs without a writable UAC2
     * clock are refused rather than approximated.
     */
    fun negotiate(request: StreamRequest): StreamFormat {
        synchronized(lock) {
            if (closed) throw DacException(DacErrorCode.BUSY, "USB DAC session closed")
        }
        if (request.encoding != StreamEncoding.PCM) {
            throw DacException(
                DacErrorCode.UNSUPPORTED,
                "DSD/DoP is not supported by the RedRex USB driver",
            )
        }
        if (request.sampleRate <= 0 || request.channels <= 0 || request.bits <= 0) {
            throw DacException(DacErrorCode.INVALID_ARGUMENT, "invalid PCM stream request")
        }
        if (request.channels > 2 || request.bits > 32) {
            throw DacException(
                DacErrorCode.UNSUPPORTED,
                "only mono/stereo PCM up to 32-bit is supported by the RedRex USB driver",
            )
        }
        if (config.requireVerifiedRate ||
            config.clockReadbackPolicy == ClockReadbackPolicy.REQUIRE_VERIFIED
        ) {
            throw DacException(
                DacErrorCode.CLOCK_UNVERIFIED,
                "RedRex USB driver cannot verify the DAC clock yet",
            )
        }
        if (parsed.writableClock == null) {
            throw DacException(
                DacErrorCode.UNSUPPORTED,
                "DAC has no writable UAC2 clock source",
            )
        }
        val exact = negotiateAtRate(request, request.sampleRate)
        if (exact != null) return exact
        if (request.ratePolicy == RatePolicy.NEAREST_SUPPORTED) {
            val nearestFirst = STANDARD_RATES
                .filter { it != request.sampleRate }
                .sortedBy { abs(ln(it.toDouble() / request.sampleRate.toDouble())) }
            for (rate in nearestFirst) {
                negotiateAtRate(request, rate)?.let { return it }
            }
        }
        throw DacException(
            DacErrorCode.UNSUPPORTED,
            "no UAC2 PCM alt setting fits ${request.sampleRate}Hz/${request.bits}bit/" +
                "${request.channels}ch",
        )
    }

    fun openStream(format: StreamFormat): DacStream {
        if (format.encoding != StreamEncoding.PCM) {
            throw DacException(
                DacErrorCode.UNSUPPORTED,
                "DSD/DoP is not supported by the RedRex USB driver",
            )
        }
        synchronized(lock) {
            if (closed) throw DacException(DacErrorCode.BUSY, "USB DAC session closed")
            if (currentStream != null) {
                throw DacException(DacErrorCode.BUSY, "USB DAC stream already open")
            }
            applyInterfaceDelayQuirk()
            val stream = DacStream(this, format, config)
            currentStream = stream
            return stream
        }
    }

    /** No feedback endpoint is consumed, so there is no trace to hand back. */
    fun feedbackTraceJson(): String? = null

    fun close(handBack: HandBack = config.handBack) {
        val stream: DacStream?
        synchronized(lock) {
            if (closed) return
            closed = true
            stream = currentStream
            currentStream = null
        }
        runCatching { stream?.close() }
        if (handBack == HandBack.RESTORE_ORIGINAL) {
            runCatching { volume?.handBack() }
        }
        volume?.close()
        runCatching { controller.close() }
        if (mutableState.value != DacState.LOST) mutableState.value = DacState.CLOSED
        mutableUsbHandBack.value = UsbHostHandBack.Released
    }

    internal fun emit(event: DacEvent) {
        eventsFlow.tryEmit(event)
    }

    internal fun markLost() {
        mutableState.value = DacState.LOST
    }

    internal fun streamClosed(stream: DacStream) {
        synchronized(lock) {
            if (currentStream === stream) currentStream = null
        }
    }

    private fun applyInterfaceDelayQuirk() {
        val delayMs = config.quirks
            .filter { it.vendorId == info.vendorId && it.productId == info.productId }
            .flatMap { it.quirks }
            .filterIsInstance<DacQuirk.InterfaceDelayMs>()
            .maxOfOrNull { it.delayMs }
            ?.coerceIn(0L, 1_000L)
            ?: return
        if (delayMs > 0L) {
            try {
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun negotiateAtRate(request: StreamRequest, rate: Int): StreamFormat? {
        if (rate !in MIN_RATE_HZ..MAX_RATE_HZ) return null
        val candidates = parsed.altSettings
            .filter { alt ->
                alt.channels in 1..2 &&
                    (alt.channels == request.channels ||
                        (request.channels == 1 && alt.channels == 2)) &&
                    alt.validBits >= request.bits &&
                    (config.allowUnsynchronizedAsync ||
                        alt.syncType != SyncType.ASYNCHRONOUS) &&
                    fitsBandwidth(alt, rate, alt.channels)
            }
            .sortedWith(
                compareBy<AltSetting> { if (it.validBits == request.bits) 0 else 1 }
                    .thenBy { it.validBits }
                    .thenBy { if (it.channels == request.channels) 0 else 1 }
                    .thenBy { it.subslotBytes },
            )
        for (candidate in candidates) {
            // The native side re-selects an alt setting from (rate, bits,
            // channels) when the stream starts, so only promise the format
            // it will actually pick for this candidate's depth/channels.
            val picked = nativePick(rate, candidate.validBits, candidate.channels) ?: continue
            if (picked.channels !in 1..2) continue
            if (picked.channels != request.channels &&
                !(request.channels == 1 && picked.channels == 2)
            ) {
                continue
            }
            if (picked.validBits < request.bits) continue
            val clock = parsed.writableClock ?: return null
            return StreamFormat(
                sampleRate = rate,
                channels = picked.channels,
                validBits = picked.validBits,
                subslotBytes = picked.subslotBytes,
                encoding = StreamEncoding.PCM,
                altSetting = picked.altSetting,
                endpointAddress = picked.endpointAddress,
                clock = ClockChoice(
                    interfaceNumber = parsed.audioControlInterface.coerceAtLeast(0),
                    sourceId = clock.id,
                    path = listOf(clock.id),
                    resolution = ClockResolution.FALLBACK_FIRST_SOURCE,
                ),
                pacing = picked.pacing,
                dsdBitRate = null,
            )
        }
        return null
    }

    /** Mirror of the native `selectFormat` scoring in descriptors.cpp. */
    private fun nativePick(rate: Int, bits: Int, channels: Int): AltSetting? {
        var best: AltSetting? = null
        var bestScore = -1
        for (alt in parsed.altSettings) {
            if (alt.channels != 0 && alt.channels < channels) continue
            if (alt.validBits != 0 && alt.validBits < bits) continue
            if (!fitsBandwidth(alt, rate, channels)) continue
            var score = 0
            if (alt.validBits == bits) score += 40
            if (alt.subslotBytes * 8 == bits) score += 10
            if (alt.syncType == SyncType.ASYNCHRONOUS) score += 15
            if (alt.channels == channels) score += 10
            score -= alt.subslotBytes
            if (score > bestScore) {
                bestScore = score
                best = alt
            }
        }
        return best
    }

    private fun fitsBandwidth(alt: AltSetting, rate: Int, channels: Int): Boolean {
        if (alt.maxPacketBytes <= 0) return false
        val intervalUs = alt.serviceIntervalUs.coerceAtLeast(125)
        // One frame of headroom over the average packet, as the native side.
        val framesPerPacket =
            (rate.toLong() * intervalUs + 999_999L) / 1_000_000L + 1L
        val bytesPerFrame = channels.toLong() * alt.subslotBytes
        return framesPerPacket * bytesPerFrame <= alt.maxPacketBytes
    }

    private companion object {
        const val MIN_RATE_HZ = 8_000
        const val MAX_RATE_HZ = 768_000
        val STANDARD_RATES = listOf(
            8_000, 11_025, 16_000, 22_050, 32_000, 44_100, 48_000,
            88_200, 96_000, 176_400, 192_000, 352_800, 384_000, 705_600, 768_000,
        )
    }
}
