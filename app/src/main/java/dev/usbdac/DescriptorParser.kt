/*
 * Copyright (C) 2026 RedRex Project
 * Licensed under the GNU General Public License v3.0 (GPL-3.0).
 */
package dev.usbdac

/**
 * UAC2 descriptor parsing for the facade, mirroring (and where the spec
 * requires, correcting) the native parser in `redrex_usb/descriptors.cpp`.
 * Only PCM alternate settings this driver can really stream are exposed;
 * DSD/DoP/float/U8 alternates are left out so capabilities never promise
 * them. Sample rates are not listed in UAC2 descriptors and this driver
 * does not query the clock range, so rate lists stay empty (unknown) and
 * live negotiation decides.
 */
internal class ParsedClock(val id: Int, val attributes: Int) {
    // bmAttributes: D1..0 clock type, D3..2 frequency control, D5..4 validity.
    val frequencyWritable: Boolean get() = ((attributes shr 2) and 0x03) == 0x03
    val frequencyReadable: Boolean get() = ((attributes shr 2) and 0x03) != 0x00
}

internal class ParsedFeatureUnit(
    val id: Int,
    val sourceId: Int,
    val controlsPerChannel: List<Int>,
) {
    // bmaControls: 2-bit fields, D1..0 mute, D3..2 volume (01 read, 11 read/write).
    val hasVolume: Boolean get() = controlsPerChannel.any { ((it shr 2) and 0x03) != 0 }
    val hasMute: Boolean get() = controlsPerChannel.any { (it and 0x03) != 0 }
}

internal class ParsedDescriptors(
    val vendorId: Int,
    val productId: Int,
    val uacVersion: UacVersion,
    val linkSpeed: LinkSpeed,
    val audioControlInterface: Int,
    val altSettings: List<AltSetting>,
    val clocks: List<ParsedClock>,
    val featureUnits: List<ParsedFeatureUnit>,
) {
    val hasExplicitFeedback: Boolean get() = altSettings.any { it.feedbackEndpoint != null }
    val volumeUnit: ParsedFeatureUnit? get() = featureUnits.firstOrNull { it.hasVolume }
    val writableClock: ParsedClock? get() = clocks.firstOrNull { it.frequencyWritable }
}

internal object DescriptorParser {

    private class AltBuilder(val interfaceNumber: Int, val altSetting: Int) {
        var endpointAddress: Int = 0
        var feedbackEndpoint: Int? = null
        var maxPacketBytes: Int = 0
        var serviceIntervalUs: Int = 125
        var syncType: SyncType = SyncType.NONE
        var channels: Int = 0
        var subslotBytes: Int = 0
        var validBits: Int = 0
        var formatType: Int = 0
        var bmFormats: Long = 0L
        var sawGeneral: Boolean = false
    }

    fun parse(raw: ByteArray): ParsedDescriptors? {
        if (raw.size < 2) return null
        var vendorId = 0
        var productId = 0
        var bcdUsb = 0
        var bcdAdc = 0
        var audioControlInterface = -1
        var sawAudio = false
        var sawUac2Protocol = false
        var sawUac3Protocol = false
        val clocks = ArrayList<ParsedClock>()
        val featureUnits = ArrayList<ParsedFeatureUnit>()
        val alts = ArrayList<AltSetting>()
        var currentSubclass = 0
        var current: AltBuilder? = null

        fun flush() {
            val alt = current ?: return
            current = null
            if (alt.endpointAddress == 0 || alt.subslotBytes !in 2..4) return
            if (alt.validBits !in 16..32 || alt.validBits > alt.subslotBytes * 8) return
            if (alt.formatType != 0 && alt.formatType != 1) return
            // bmFormats bit 0 = PCM. A zero mask means the descriptor did not
            // say; Type I alone is then taken as PCM, as the native side does.
            if (alt.bmFormats != 0L && (alt.bmFormats and 0x01L) == 0L) return
            val channels = if (alt.channels == 0) 2 else alt.channels
            alts += AltSetting(
                interfaceNumber = alt.interfaceNumber,
                altSetting = alt.altSetting,
                endpointAddress = alt.endpointAddress,
                format = AltFormat.PCM,
                channels = channels,
                subslotBytes = alt.subslotBytes,
                validBits = alt.validBits,
                rateRanges = emptyList(),
                sampleRates = emptyList(),
                syncType = alt.syncType,
                feedbackEndpoint = alt.feedbackEndpoint,
                maxPacketBytes = alt.maxPacketBytes,
                serviceIntervalUs = alt.serviceIntervalUs,
                uacVersion = UacVersion.V2,
                pacing = when (alt.syncType) {
                    // The feedback endpoint is not consumed by this driver.
                    SyncType.ASYNCHRONOUS -> Pacing.Unsynchronized
                    SyncType.ADAPTIVE -> Pacing.Adaptive
                    SyncType.SYNCHRONOUS -> Pacing.Synchronous
                    SyncType.NONE -> Pacing.Unknown
                },
            )
        }

        fun le16(offset: Int): Int =
            (raw[offset].toInt() and 0xFF) or ((raw[offset + 1].toInt() and 0xFF) shl 8)

        var off = 0
        while (off + 2 <= raw.size) {
            val length = raw[off].toInt() and 0xFF
            val type = raw[off + 1].toInt() and 0xFF
            if (length < 2 || off + length > raw.size) return null
            when (type) {
                0x01 -> { // device
                    if (length >= 12) {
                        bcdUsb = le16(off + 2)
                        vendorId = le16(off + 8)
                        productId = le16(off + 10)
                    }
                }
                0x04 -> { // interface
                    flush()
                    if (length >= 9) {
                        val iface = raw[off + 2].toInt() and 0xFF
                        val alt = raw[off + 3].toInt() and 0xFF
                        val cls = raw[off + 5].toInt() and 0xFF
                        val sub = raw[off + 6].toInt() and 0xFF
                        val protocol = raw[off + 7].toInt() and 0xFF
                        currentSubclass = if (cls == 0x01) sub else 0
                        if (cls == 0x01) {
                            sawAudio = true
                            if (protocol == 0x20) sawUac2Protocol = true
                            if (protocol == 0x30) sawUac3Protocol = true
                            if (sub == 0x01) audioControlInterface = iface
                            if (sub == 0x02 && alt != 0) current = AltBuilder(iface, alt)
                        }
                    } else {
                        currentSubclass = 0
                    }
                }
                0x05 -> { // endpoint
                    val alt = current
                    if (alt != null && length >= 7) {
                        val address = raw[off + 2].toInt() and 0xFF
                        val attributes = raw[off + 3].toInt() and 0xFF
                        val maxPacketRaw = le16(off + 4)
                        val interval = raw[off + 6].toInt() and 0xFF
                        val isIso = (attributes and 0x03) == 0x01
                        if (isIso && (address and 0x80) == 0 && alt.endpointAddress == 0) {
                            alt.endpointAddress = address
                            val base = maxPacketRaw and 0x07FF
                            val multiplier = ((maxPacketRaw shr 11) and 0x03) + 1
                            alt.maxPacketBytes = base * multiplier
                            alt.serviceIntervalUs = serviceIntervalUs(interval)
                            alt.syncType = when ((attributes shr 2) and 0x03) {
                                1 -> SyncType.ASYNCHRONOUS
                                2 -> SyncType.ADAPTIVE
                                3 -> SyncType.SYNCHRONOUS
                                else -> SyncType.NONE
                            }
                        } else if (isIso && (address and 0x80) != 0 && alt.feedbackEndpoint == null) {
                            alt.feedbackEndpoint = address
                        }
                    }
                }
                0x24 -> { // class-specific interface
                    if (length >= 3) {
                        val subtype = raw[off + 2].toInt() and 0xFF
                        when {
                            currentSubclass == 0x01 && subtype == 0x01 && length >= 5 -> {
                                bcdAdc = le16(off + 3)
                            }
                            currentSubclass == 0x01 && subtype == 0x0A && length >= 8 -> {
                                clocks += ParsedClock(
                                    id = raw[off + 3].toInt() and 0xFF,
                                    attributes = raw[off + 4].toInt() and 0xFF,
                                )
                            }
                            currentSubclass == 0x01 && subtype == 0x06 && length >= 6 -> {
                                val controls = ArrayList<Int>()
                                var i = off + 5
                                while (i + 4 <= off + length - 1) {
                                    var value = 0
                                    for (b in 0 until 4) {
                                        value = value or ((raw[i + b].toInt() and 0xFF) shl (8 * b))
                                    }
                                    controls += value
                                    i += 4
                                }
                                featureUnits += ParsedFeatureUnit(
                                    id = raw[off + 3].toInt() and 0xFF,
                                    sourceId = raw[off + 4].toInt() and 0xFF,
                                    controlsPerChannel = controls,
                                )
                            }
                            currentSubclass == 0x02 && current != null && subtype == 0x01 -> {
                                val alt = current!!
                                alt.sawGeneral = true
                                if (length >= 6) alt.formatType = raw[off + 5].toInt() and 0xFF
                                if (length >= 10) {
                                    var formats = 0L
                                    for (b in 0 until 4) {
                                        formats = formats or
                                            ((raw[off + 6 + b].toInt() and 0xFF).toLong() shl (8 * b))
                                    }
                                    alt.bmFormats = formats
                                }
                                if (length >= 11) alt.channels = raw[off + 10].toInt() and 0xFF
                            }
                            currentSubclass == 0x02 && current != null && subtype == 0x02 && length >= 6 -> {
                                val alt = current!!
                                if (alt.formatType == 0) alt.formatType = raw[off + 3].toInt() and 0xFF
                                if ((raw[off + 3].toInt() and 0xFF) == 0x01) {
                                    alt.subslotBytes = raw[off + 4].toInt() and 0xFF
                                    alt.validBits = raw[off + 5].toInt() and 0xFF
                                }
                            }
                        }
                    }
                }
                else -> Unit
            }
            off += length
        }
        flush()
        if (!sawAudio) return null
        val uacVersion = when {
            bcdAdc >= 0x0300 || sawUac3Protocol -> UacVersion.V3
            bcdAdc >= 0x0200 || sawUac2Protocol -> UacVersion.V2
            bcdAdc >= 0x0100 -> UacVersion.V1
            else -> UacVersion.UNKNOWN
        }
        val linkSpeed = when {
            bcdUsb >= 0x0300 -> LinkSpeed.SUPER
            bcdUsb >= 0x0200 -> LinkSpeed.HIGH
            bcdUsb > 0 -> LinkSpeed.FULL
            else -> LinkSpeed.UNKNOWN
        }
        return ParsedDescriptors(
            vendorId = vendorId,
            productId = productId,
            uacVersion = uacVersion,
            linkSpeed = linkSpeed,
            audioControlInterface = audioControlInterface,
            altSettings = alts,
            clocks = clocks,
            featureUnits = featureUnits,
        )
    }

    /** High-speed isochronous service interval: 125us * 2^(bInterval-1). */
    private fun serviceIntervalUs(interval: Int): Int {
        if (interval <= 1) return 125
        val shift = (interval - 1).coerceAtMost(7)
        return 125 shl shift
    }
}
