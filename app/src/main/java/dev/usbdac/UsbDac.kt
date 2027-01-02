/*
 * Copyright (C) 2026 RedRex Project
 * Licensed under the GNU General Public License v3.0 (GPL-3.0).
 */
package dev.usbdac

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.music.bitchord.playback.audio.bitperfect.usb.redrex.UsbDacController
import kotlinx.coroutines.flow.MutableSharedFlow
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Entry point of the RedRex Direct USB driver (PCM over UAC2 via vendored
 * libusb). UAC1/UAC3 devices, DSD and DoP are not supported: [describe]
 * returns null for non-UAC2 devices and negotiation refuses the rest, so
 * the app falls back to the Android mixer routes.
 */
object UsbDac {

    val nativeVersion: String = "redrex_usb/1.0"

    @Volatile
    private var logLevel: Int = 2

    fun setLogLevel(level: Int) {
        logLevel = level
    }

    internal class OriginalVolume(val db: Double, val muted: Boolean?)

    private val originalVolumes = ConcurrentHashMap<String, OriginalVolume>()

    internal fun rememberOriginalVolume(key: String, db: Double, muted: Boolean?) {
        originalVolumes.putIfAbsent(key, OriginalVolume(db, muted))
    }

    internal fun originalVolume(key: String): OriginalVolume? = originalVolumes[key]

    internal fun clearOriginalVolume(key: String) {
        originalVolumes.remove(key)
    }

    /**
     * Describes a UAC2 playback DAC from its Android interfaces, without
     * opening it. Returns null for anything else (UAC1, UAC3, capture-only,
     * vendor-class), which the app treats as "no Direct USB here".
     */
    fun describe(device: UsbDevice): DacDeviceInfo? {
        var hasUac2Audio = false
        var hasStreamingIsoOut = false
        for (i in 0 until device.interfaceCount) {
            val iface = runCatching { device.getInterface(i) }.getOrNull() ?: continue
            if (iface.interfaceClass != UsbConstants.USB_CLASS_AUDIO) continue
            if (iface.interfaceProtocol == UAC2_PROTOCOL) hasUac2Audio = true
            if (iface.interfaceSubclass != SUBCLASS_AUDIO_STREAMING) continue
            for (e in 0 until iface.endpointCount) {
                val endpoint = runCatching { iface.getEndpoint(e) }.getOrNull() ?: continue
                if (endpoint.type == UsbConstants.USB_ENDPOINT_XFER_ISOC &&
                    endpoint.direction == UsbConstants.USB_DIR_OUT
                ) {
                    hasStreamingIsoOut = true
                }
            }
        }
        if (!hasUac2Audio || !hasStreamingIsoOut) return null
        return DacDeviceInfo(
            vendorId = device.vendorId,
            productId = device.productId,
            productName = runCatching { device.productName }.getOrNull().orEmpty(),
            manufacturerName = runCatching { device.manufacturerName }.getOrNull().orEmpty(),
            deviceId = device.deviceId,
            usbDevice = device,
        )
    }

    fun open(context: Context, device: DacDeviceInfo, config: DacConfig): DacSession {
        val usbDevice = device.usbDevice
            ?: throw DacException(DacErrorCode.OPEN_FAILED, "USB device no longer available")
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: throw DacException(DacErrorCode.PLATFORM_UNSUPPORTED, "no USB host service")
        if (!runCatching { manager.hasPermission(usbDevice) }.getOrDefault(false)) {
            throw DacException(DacErrorCode.PERMISSION_DENIED, "USB permission not granted")
        }
        val rawDescriptors = readRawDescriptors(manager, usbDevice)
            ?: throw DacException(DacErrorCode.OPEN_FAILED, "could not read USB descriptors")
        val parsed = DescriptorParser.parse(rawDescriptors)
            ?: throw DacException(DacErrorCode.UNSUPPORTED, "could not parse USB descriptors")
        if (parsed.uacVersion != UacVersion.V2) {
            throw DacException(
                DacErrorCode.UNSUPPORTED,
                "only UAC2 DACs are supported by the RedRex USB driver",
            )
        }
        if (parsed.altSettings.isEmpty()) {
            throw DacException(
                DacErrorCode.UNSUPPORTED,
                "DAC exposes no PCM UAC2 alt setting this driver can stream",
            )
        }

        val controller = UsbDacController(appContext)
        val openError = runCatching { controller.open(usbDevice) }
            .getOrElse { it.message ?: "USB DAC open failed" }
        if (openError != null) {
            throw mapNativeError(openError, DacErrorCode.OPEN_FAILED)
        }

        val events = MutableSharedFlow<DacEvent>(extraBufferCapacity = 64)
        val registryKey = "${usbDevice.deviceId}:${device.vendorId}:${device.productId}"
        var volume: DacVolume? = null
        try {
            volume = probeVolume(controller, parsed, config, registryKey) { event ->
                events.tryEmit(event)
            }
            if (config.requireHardwareVolume && volume?.available != true) {
                throw DacException(
                    DacErrorCode.VOLUME_UNAVAILABLE,
                    "DAC hardware volume control unavailable",
                )
            }
        } catch (error: Throwable) {
            // Never leave a DAC turned down by a failed open if its own
            // level can still be written back.
            runCatching { volume?.handBack() }
            runCatching { volume?.close() }
            runCatching { controller.close() }
            throw error
        }

        val capabilities = DacCapabilities(
            uacVersion = UacVersion.V2,
            linkSpeed = parsed.linkSpeed,
            altSettings = parsed.altSettings,
            // UAC2 descriptors do not list rates and the clock range is not
            // queried, so rates stay unknown until live negotiation.
            pcmSampleRates = emptyList(),
            pcmBitDepths = parsed.altSettings.map { it.validBits }.distinct().sorted(),
            channelCounts = parsed.altSettings.map { it.channels }.distinct().sorted(),
            supportsPcm = true,
            supportsDop = false,
            dopMaxDsdBitRate = null,
            supportsNativeDsd = false,
            nativeDsdBitRates = emptyList(),
            hasExplicitFeedback = parsed.hasExplicitFeedback,
            volume = volume?.takeIf { it.available }?.range,
            hasHardwareVolume = volume?.available == true,
            hasMute = volume != null && volume.available && volume.hasMute,
        )
        return DacSession(
            info = device,
            config = config,
            capabilities = capabilities,
            controller = controller,
            parsed = parsed,
            volume = volume,
            eventsFlow = events,
        )
    }

    fun openPlaybackForRequest(
        context: Context,
        device: DacDeviceInfo,
        request: StreamRequest,
        config: DacConfig,
        configurationId: Int? = null,
        fallback: PlaybackConfigurationFallback =
            PlaybackConfigurationFallback.LEGACY_FIRST_IF_DESCRIPTOR_INCOMPATIBLE,
    ): DacPlaybackPreparation {
        if (configurationId != null) {
            // No USB configuration switching in this driver; UAC3 legacy
            // fallback therefore cannot be offered either.
            throw DacException(
                DacErrorCode.CONFIGURATION_UNAVAILABLE,
                "USB configuration switching is not supported by the RedRex USB driver",
            )
        }
        val session = open(context, device, config)
        return try {
            DacPlaybackPreparation(session, session.negotiate(request))
        } catch (error: Throwable) {
            runCatching { session.close(HandBack.RESTORE_ORIGINAL) }
            throw error
        }
    }

    /**
     * Builds the volume control from a real range + read-back probe and
     * applies the startup policy. A DAC whose control is lost when turned
     * down is reported unavailable (its original level stays remembered for
     * hand-back) instead of being left quietly stuck.
     */
    private fun probeVolume(
        controller: UsbDacController,
        parsed: ParsedDescriptors,
        config: DacConfig,
        registryKey: String,
        onEvent: (DacEvent) -> Unit,
    ): DacVolume? {
        val unit = parsed.volumeUnit ?: return null
        val rangeDb = runCatching { controller.volumeRange() }.getOrNull()
        val currentDb = runCatching { controller.getVolumeDb() }.getOrNull()
        val hasMute = unit.hasMute
        val currentMuted = if (hasMute) {
            runCatching { controller.getMute() }.getOrNull()
        } else {
            null
        }
        val capDb = (config.startupVolume as? StartupVolume.Attenuate)?.capDb
        val range = if (rangeDb != null) {
            VolumeRange(rangeDb.minDb, rangeDb.maxDb, rangeDb.stepDb)
        } else {
            // No real range answered: keep a placeholder object that reports
            // itself unavailable rather than inventing a usable range.
            VolumeRange(-60.0, 0.0, 0.0)
        }
        val available = rangeDb != null && currentDb != null
        val existingOriginal = originalVolume(registryKey)
        val startupLimit = existingOriginal?.db ?: currentDb ?: capDb ?: range.minDb
        val volume = DacVolume(
            controller = controller,
            range = range,
            hasMute = hasMute,
            availableInitial = available,
            initialDb = currentDb ?: startupLimit,
            initialMuted = currentMuted,
            startupLimitDb = startupLimit,
            registryKey = registryKey,
            onEvent = onEvent,
        )
        if (!available || capDb == null || currentDb == null) return volume

        val target = minOf(currentDb, capDb.coerceIn(range.minDb, range.maxDb))
        if (target >= currentDb - EPSILON_DB) return volume
        rememberOriginalVolume(registryKey, currentDb, currentMuted)
        val written = runCatching { controller.setVolumeDb(target) }.getOrDefault(false)
        val readBack = if (written) {
            runCatching { controller.getVolumeDb() }.getOrNull()
        } else {
            null
        }
        val tolerance = maxOf(range.resDb, 1.0) + 0.5
        if (readBack == null || abs(readBack - target) > tolerance) {
            volume.markUnavailable()
        } else {
            volume.noteState(readBack, currentMuted)
        }
        return volume
    }

    private fun readRawDescriptors(manager: UsbManager, device: UsbDevice): ByteArray? {
        val connection = runCatching { manager.openDevice(device) }.getOrNull() ?: return null
        return try {
            runCatching { connection.rawDescriptors }.getOrNull()
        } finally {
            runCatching { connection.close() }
        }
    }

    internal fun mapNativeError(message: String, fallback: DacErrorCode): DacException {
        val lower = message.lowercase()
        val code = when {
            "no alt setting" in lower || "descriptor" in lower -> DacErrorCode.UNSUPPORTED
            "clock" in lower -> DacErrorCode.CLOCK_UNVERIFIED
            "claim" in lower -> DacErrorCode.CLAIM
            "no such device" in lower || "no device" in lower -> DacErrorCode.DEVICE_LOST
            "permission" in lower -> DacErrorCode.PERMISSION_DENIED
            "submit" in lower || "transfer" in lower -> DacErrorCode.TRANSFER
            else -> fallback
        }
        return DacException(code, message)
    }

    private const val UAC2_PROTOCOL = 0x20
    private const val SUBCLASS_AUDIO_STREAMING = 0x02
    private const val EPSILON_DB = 0.01
}
