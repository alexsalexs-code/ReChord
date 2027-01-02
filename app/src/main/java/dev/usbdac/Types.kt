/*
 * Copyright (C) 2026 RedRex Project
 *
 * Licensed under the GNU General Public License v3.0 (GPL-3.0).
 *
 * Own Direct USB DAC facade for RedRex. It keeps the API surface the app
 * already uses, but is backed only by the vendored libusb driver in
 * `app/src/main/cpp/redrex_usb` (PCM over UAC2). Anything that driver cannot
 * really do (DSD, DoP, UAC1, UAC3, feedback-locked pacing, verified clock
 * readback) is reported as unsupported / unverified instead of being faked,
 * so the app's existing fallback cascade (Android 14+ bit-perfect mixer,
 * then normal output) stays honest.
 */
package dev.usbdac

import android.hardware.usb.UsbDevice

enum class UacVersion { UNKNOWN, V1, V2, V3 }

enum class LinkSpeed { UNKNOWN, LOW, FULL, HIGH, SUPER }

enum class AltFormat { PCM, PCM_U8, PCM_FLOAT32, DOP, DSD_NATIVE }

enum class StreamEncoding { PCM, PCM_U8, PCM_FLOAT32, DOP, DSD_NATIVE }

enum class SyncType { NONE, ASYNCHRONOUS, ADAPTIVE, SYNCHRONOUS }

enum class StreamState { BUFFERING, PLAYING, PAUSED, DRAINING, DRAINED, CLOSED, FAILED }

enum class DacState { OPEN, LOST, CLOSED }

enum class HandBack { KEEP, RESTORE_ORIGINAL }

enum class RatePolicy { EXACT, NEAREST_SUPPORTED }

enum class AsyncFallbackPolicy { FORBID, FULL_SPEED_UAC1 }

enum class ClockReadbackPolicy { REQUIRE_VERIFIED, ALLOW_UNUSABLE_AFTER_SUCCESSFUL_SET }

enum class QuirkPolicy { VERIFIED_ONLY, SOURCE_BACKED }

enum class UsbQueueProfile { BALANCED, LOW_LATENCY, LOW_CPU }

enum class PlaybackConfigurationFallback { NONE, LEGACY_FIRST_IF_DESCRIPTOR_INCOMPATIBLE }

enum class DacErrorCode {
    UNSUPPORTED,
    IMPLICIT_FEEDBACK_UNSUPPORTED,
    INVALID_ARGUMENT,
    CONFIGURATION_UNAVAILABLE,
    CONFIGURATION_SELECTION_FAILED,
    PLATFORM_UNSUPPORTED,
    DEVICE_LOST,
    PERMISSION_DENIED,
    BUSY,
    CLAIM,
    OPEN_FAILED,
    EXCLUSIVE_UNAVAILABLE,
    TRANSFER,
    CONTROL,
    RECONFIGURE_DRAIN_TIMEOUT,
    CLOCK_UNVERIFIED,
    VOLUME_UNAVAILABLE,
    UNKNOWN,
}

enum class BitPerfectBlocker {
    NO_STREAM,
    LOST_FRAMES,
    FORMAT_CHANGED,
    CLOCK_UNVERIFIED,
    SOFTWARE_GAIN,
    UNSYNCHRONIZED_ASYNC,
    FEEDBACK_UNLOCKED,
    PAYLOAD_UNVERIFIED,
    UNKNOWN,
}

enum class ClockResolution { RESOLVED, FALLBACK_FIRST_SOURCE, UNRESOLVED }

data class RateRange(val minHz: Int, val maxHz: Int, val stepHz: Int)

data class VolumeRange(val minDb: Double, val maxDb: Double, val resDb: Double)

/** How the DAC's sample clock is paced, as far as this driver really drives it. */
sealed interface Pacing {
    val description: String

    data class ExplicitFeedback(val endpointAddress: Int) : Pacing {
        override val description: String
            get() = "explicit feedback endpoint 0x${Integer.toHexString(endpointAddress)}"
    }

    data class ImplicitFeedback(
        val interfaceNumber: Int,
        val altSetting: Int,
        val endpointAddress: Int,
    ) : Pacing {
        override val description: String
            get() = "implicit feedback endpoint 0x${Integer.toHexString(endpointAddress)}"
    }

    data object Adaptive : Pacing {
        override val description: String = "adaptive endpoint pacing"
    }

    data object Synchronous : Pacing {
        override val description: String = "synchronous endpoint pacing"
    }

    /** Asynchronous endpoint driven at the nominal rate; feedback is not consumed. */
    data object Unsynchronized : Pacing {
        override val description: String = "host-paced asynchronous endpoint, feedback not consumed"
    }

    data object Unknown : Pacing {
        override val description: String = "unknown endpoint pacing"
    }
}

data class ClockChoice(
    val interfaceNumber: Int,
    val sourceId: Int,
    val path: List<Int> = emptyList(),
    val resolution: ClockResolution = ClockResolution.RESOLVED,
) {
    val description: String
        get() = "clock source $sourceId on interface $interfaceNumber (${resolution.name.lowercase()})"
}

/**
 * Runtime bit-perfect verdict. This driver never reports [Verified]: it does
 * not consume the feedback endpoint and cannot prove the DAC clock, so a
 * direct stream is always [NotVerified] with the first honest blocker.
 */
sealed interface BitPerfectState {
    val isVerified: Boolean

    data object Verified : BitPerfectState {
        override val isVerified: Boolean = true
    }

    data class NotVerified(
        val blocker: BitPerfectBlocker,
        val reason: String = "",
    ) : BitPerfectState {
        override val isVerified: Boolean = false
    }

    data object Unknown : BitPerfectState {
        override val isVerified: Boolean = false
    }
}

data class AltSetting(
    val interfaceNumber: Int,
    val altSetting: Int,
    val endpointAddress: Int,
    val format: AltFormat,
    val channels: Int,
    val subslotBytes: Int,
    val validBits: Int,
    val rateRanges: List<RateRange>,
    val sampleRates: List<Int>,
    val syncType: SyncType,
    val feedbackEndpoint: Int?,
    val maxPacketBytes: Int,
    val serviceIntervalUs: Int,
    val uacVersion: UacVersion,
    val pacing: Pacing = Pacing.Unknown,
)

data class DacCapabilities(
    val uacVersion: UacVersion,
    val linkSpeed: LinkSpeed,
    val altSettings: List<AltSetting>,
    val pcmSampleRates: List<Int>,
    val pcmBitDepths: List<Int>,
    val channelCounts: List<Int>,
    val supportsPcm: Boolean,
    val supportsDop: Boolean,
    val dopMaxDsdBitRate: Int?,
    val supportsNativeDsd: Boolean,
    val nativeDsdBitRates: List<Int>,
    val hasExplicitFeedback: Boolean,
    val volume: VolumeRange?,
    val hasHardwareVolume: Boolean,
    val hasMute: Boolean,
)

class DacDeviceInfo internal constructor(
    val vendorId: Int,
    val productId: Int,
    val productName: String,
    val manufacturerName: String,
    val deviceId: Int,
    internal val usbDevice: UsbDevice?,
)

class DacException(
    val code: DacErrorCode,
    val detail: String = "",
) : Exception(detail.ifBlank { code.name })

sealed interface DacEvent {
    data object DeviceLost : DacEvent
    data class StreamFailed(val error: DacException) : DacEvent
    data object LostFrames : DacEvent
    data object FeedbackStale : DacEvent
    data class CompatibilityFallback(val tier: Tier, val reason: String) : DacEvent {
        enum class Tier(val wireName: String) {
            STANDARD("standard"),
            EXTENDED("extended"),
            LEGACY("legacy"),
        }
    }

    data object VolumeChanged : DacEvent
    data class VolumeWriteFailed(val error: DacException) : DacEvent
    data object BitPerfectChanged : DacEvent
    data class Unknown(val description: String) : DacEvent
}

sealed interface UsbHostHandBack {
    data object Pending : UsbHostHandBack
    data object Released : UsbHostHandBack
}

/** No configuration switching is implemented, so there is never a pending restore. */
class PendingUsbConfigurationRestore internal constructor() {
    val isReady: Boolean = true
    fun finish(): Boolean = true
}

class DacPlaybackOpenException(
    val failure: Throwable,
    val pendingCleanup: PendingUsbConfigurationRestore,
) : Exception(failure.message, failure)

data class DacPlaybackPreparation(
    val session: DacSession,
    val format: StreamFormat,
)

sealed interface DacQuirk {
    data class InterfaceDelayMs(val delayMs: Long) : DacQuirk
    data class ControlMessageDelayUs(val delayUs: Long) : DacQuirk
}

data class QuirkOverride(
    val vendorId: Int,
    val productId: Int,
    val quirks: List<DacQuirk>,
)

sealed interface StartupVolume {
    data object Keep : StartupVolume
    data class Attenuate(val capDb: Double) : StartupVolume
}

data class DacConfig(
    val bufferTargetMs: Int = 500,
    val bufferCapacityMs: Int = 1_000,
    val startThresholdMs: Int = 100,
    val requireVerifiedRate: Boolean = false,
    val allowUnsynchronizedAsync: Boolean = true,
    val asyncFallbackPolicy: AsyncFallbackPolicy = AsyncFallbackPolicy.FULL_SPEED_UAC1,
    val clockReadbackPolicy: ClockReadbackPolicy =
        ClockReadbackPolicy.ALLOW_UNUSABLE_AFTER_SUCCESSFUL_SET,
    val quirkPolicy: QuirkPolicy = QuirkPolicy.VERIFIED_ONLY,
    val quirks: List<QuirkOverride> = emptyList(),
    val realtimePriority: Boolean = true,
    val startupVolume: StartupVolume = StartupVolume.Attenuate(-40.0),
    val requireHardwareVolume: Boolean = true,
    val captureFeedbackTrace: Boolean = false,
    val handBack: HandBack = HandBack.RESTORE_ORIGINAL,
    val cancelInFlightOnFlush: Boolean = true,
    val adaptiveQueue: Boolean = false,
    val busQueueMs: Int = 16,
    val transfersInFlight: Int = 8,
    val transferPeriodUs: Int? = null,
) {
    /**
     * Queue presets. The native pipeline is fixed (8 transfers x 8 packets);
     * these values only steer how much audio the facade keeps queued towards
     * the DAC, so they are honoured as targets, not as exact bus timings.
     */
    fun withUsbQueueProfile(profile: UsbQueueProfile): DacConfig = when (profile) {
        UsbQueueProfile.BALANCED -> copy(busQueueMs = 16, transfersInFlight = 8, transferPeriodUs = null)
        UsbQueueProfile.LOW_LATENCY -> copy(busQueueMs = 8, transfersInFlight = 8, transferPeriodUs = 1_000)
        UsbQueueProfile.LOW_CPU -> copy(busQueueMs = 16, transfersInFlight = 4, transferPeriodUs = null)
    }
}

class StreamRequest private constructor(
    val sampleRate: Int,
    val channels: Int,
    val bits: Int,
    val ratePolicy: RatePolicy,
    val encoding: StreamEncoding,
    val dsdBitRate: Int?,
) {
    companion object {
        fun pcm(
            sampleRate: Int,
            channels: Int,
            bits: Int,
            ratePolicy: RatePolicy = RatePolicy.EXACT,
        ): StreamRequest = StreamRequest(sampleRate, channels, bits, ratePolicy, StreamEncoding.PCM, null)

        fun dop(dsdBitRate: Int, channels: Int): StreamRequest =
            StreamRequest(dsdBitRate / 16, channels, 24, RatePolicy.EXACT, StreamEncoding.DOP, dsdBitRate)

        fun dsdNative(dsdBitRate: Int, channels: Int): StreamRequest =
            StreamRequest(dsdBitRate / 8, channels, 1, RatePolicy.EXACT, StreamEncoding.DSD_NATIVE, dsdBitRate)
    }
}

data class StreamFormat(
    val sampleRate: Int,
    val channels: Int,
    val validBits: Int,
    val subslotBytes: Int,
    val encoding: StreamEncoding,
    val altSetting: Int,
    val endpointAddress: Int,
    val clock: ClockChoice?,
    val pacing: Pacing,
    val dsdBitRate: Int? = null,
) {
    val bytesPerFrame: Int get() = channels * subslotBytes
    val counterRateHz: Int get() = sampleRate
}

data class DacStreamStats(
    val state: StreamState? = null,
    val bitPerfect: Boolean = false,
    val bitPerfectBlocker: BitPerfectBlocker? = null,
    val softwareGain: Float = 1f,
    val underruns: Long = 0L,
    val lostFrames: Long = 0L,
    val shortPackets: Long = 0L,
    val zeroPackets: Long = 0L,
    val urbTimeouts: Long = 0L,
    val completedTransfers: Long = 0L,
    val framesWritten: Long = 0L,
    val framesCompleted: Long = 0L,
    val playedFrames: Long = 0L,
    val latencyFrames: Long = 0L,
    val latencyMs: Double = 0.0,
    val queuedFrames: Long = 0L,
    val bufferMs: Long = 0L,
    val bufferTargetMs: Long = 0L,
    val bufferCapacityMs: Long = 0L,
    val transferQueueDepth: Int = 0,
    val lastTurnaroundUs: Long = 0L,
    val maxTurnaroundUs: Long = 0L,
    val lastSubmitGapUs: Long = 0L,
    val maxSubmitGapUs: Long = 0L,
    val effectiveRateHz: Double = 0.0,
    val feedbackActive: Boolean = false,
    val feedbackReports: Long = 0L,
    val feedbackTimeouts: Long = 0L,
    val feedbackErrors: Long = 0L,
    val feedbackRejected: Long = 0L,
    val feedbackAgeMs: Long? = null,
    val feedbackRateHz: Double? = null,
    val feedbackStale: Boolean = false,
    val feedbackLocked: Boolean = false,
    val workerGapOver10ms: Long = 0L,
    val workerGapOver50ms: Long = 0L,
    val maxWorkerGapUs: Long = 0L,
    val maxWorkerLoopGapUs: Long = 0L,
    val maxEventPumpElapsedUs: Long = 0L,
    val maxEventPumpTimeoutOverrunUs: Long = 0L,
    val callbackRetirementOver10ms: Long = 0L,
    val callbackRetirementLossOver10ms: Long = 0L,
    val maxCallbackRetirementUs: Long = 0L,
    val adaptiveQueueSlots: Long = 0L,
    val adaptiveQueueUs: Long = 0L,
    val adaptiveQueueChanges: Long = 0L,
    val feedbackEmpty: Long = 0L,
    val implicitInTransfers: Long = 0L,
    val implicitFifoDepth: Int = 0,
    val implicitFifoHighWater: Int = 0,
    val implicitWaits: Long = 0L,
    val implicitEmptyBus: Long = 0L,
    val implicitOverruns: Long = 0L,
    val implicitOutOfOrder: Long = 0L,
    val implicitInvalidPackets: Long = 0L,
)
