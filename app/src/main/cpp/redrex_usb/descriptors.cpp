#include "redrex_usb/descriptors.h"

namespace redrex_usb {
namespace {

// USB descriptor types
constexpr uint8_t kDevice = 0x01;
constexpr uint8_t kInterface = 0x04;
constexpr uint8_t kEndpoint = 0x05;
constexpr uint8_t kCsInterface = 0x24;
constexpr uint8_t kCsEndpoint = 0x25;
// Audio interface subclasses
constexpr uint8_t kAudioControl = 0x01;
constexpr uint8_t kAudioStreaming = 0x02;
// AC descriptor subtypes (UAC2)
constexpr uint8_t kAcHeader = 0x01;
constexpr uint8_t kAcClockSource = 0x0A;
constexpr uint8_t kAcFeatureUnit = 0x06;
// AS descriptor subtypes (UAC2)
constexpr uint8_t kAsGeneral = 0x01;
constexpr uint8_t kAsFormatType = 0x02;

uint16_t le16(const uint8_t* p) {
    return static_cast<uint16_t>(p[0] | (p[1] << 8));
}

}  // namespace

std::optional<DacCapabilities> parseDescriptors(const uint8_t* data, size_t len) {
    if (!data || len < 2) return std::nullopt;
    DacCapabilities caps;
    std::optional<AltSetting> current;  // AS alt setting being built
    uint8_t currentSubclass = 0;
    bool sawAudio = false;

    auto flush = [&]() {
        if (current && current->isoOutEndpoint()) caps.altSettings.push_back(*current);
        current.reset();
    };

    size_t off = 0;
    while (off + 2 <= len) {
        uint8_t dlen = data[off];
        uint8_t dtype = data[off + 1];
        if (dlen < 2 || off + dlen > len) return std::nullopt;
        const uint8_t* d = data + off;

        switch (dtype) {
            case kDevice:
                if (dlen >= 12) {
                    caps.vendorId = le16(d + 8);
                    caps.productId = le16(d + 10);
                }
                break;
            case kInterface: {
                flush();
                if (dlen < 9) break;
                uint8_t iface = d[2], alt = d[3], cls = d[5], sub = d[6], proto = d[7];
                currentSubclass = (cls == 0x01) ? sub : 0;
                if (cls == 0x01) {
                    sawAudio = true;
                    if (proto == 0x20) caps.isUac2 = true;
                    if (sub == kAudioControl) caps.audioControlInterface = iface;
                    if (sub == kAudioStreaming && alt != 0) {
                        current = AltSetting{};
                        current->interfaceNumber = iface;
                        current->altSetting = alt;
                    }
                }
                break;
            }
            case kEndpoint:
                if (current && dlen >= 7) {
                    EndpointInfo e;
                    e.address = d[2];
                    e.attributes = d[3];
                    e.maxPacketSize = le16(d + 4);
                    e.interval = d[6];
                    current->endpoints.push_back(e);
                }
                break;
            case kCsInterface: {
                if (dlen < 3) break;
                uint8_t subtype = d[2];
                if (currentSubclass == kAudioControl) {
                    if (subtype == kAcHeader && dlen >= 5) {
                        // bcdADC at offset 3: 0x0200 => UAC2
                        if (le16(d + 3) >= 0x0200) caps.isUac2 = true;
                    } else if (subtype == kAcClockSource && dlen >= 8) {
                        ClockSource c;
                        c.id = d[3];
                        c.attributes = d[4];
                        caps.clocks.push_back(c);
                    } else if (subtype == kAcFeatureUnit && dlen >= 6) {
                        FeatureUnit f;
                        f.id = d[3];
                        f.sourceId = d[4];
                        // Remaining bytes before iFeature: 4 bytes per channel.
                        for (size_t i = 5; i + 4 <= static_cast<size_t>(dlen - 1); i += 4) {
                            uint32_t v = static_cast<uint32_t>(d[i]) |
                                         (static_cast<uint32_t>(d[i + 1]) << 8) |
                                         (static_cast<uint32_t>(d[i + 2]) << 16) |
                                         (static_cast<uint32_t>(d[i + 3]) << 24);
                            f.controlsPerChannel.push_back(v);
                        }
                        caps.featureUnits.push_back(std::move(f));
                    }
                } else if (currentSubclass == kAudioStreaming && current) {
                    if (subtype == kAsGeneral && dlen >= 4) {
                        current->terminalLink = d[3];
                        // UAC2 AS_GENERAL: bFormatType at d[5], bmFormats
                        // (4 bytes, PCM = bit 0) at d[6..9], bNrChannels
                        // at d[10], bmChannelConfig at d[11..14].
                        if (dlen >= 6) current->formatType = d[5];
                        if (dlen >= 10) {
                            current->bmFormats =
                                static_cast<uint32_t>(d[6]) |
                                (static_cast<uint32_t>(d[7]) << 8) |
                                (static_cast<uint32_t>(d[8]) << 16) |
                                (static_cast<uint32_t>(d[9]) << 24);
                        }
                        if (dlen >= 11) current->channels = d[10];
                    } else if (subtype == kAsFormatType && dlen >= 6) {
                        if (current->formatType == 0) current->formatType = d[3];
                        if (d[3] == 0x01) {  // Type I
                            current->subslotSize = d[4];
                            current->bitResolution = d[5];
                            if (current->channels == 0) current->channels = 2;
                        }
                    }
                }
                break;
            }
            case kCsEndpoint:
                // AS endpoint general: bmAttributes bit 7 = maxPacketsOnly etc.
                // Nothing required for v0.1 selection.
                break;
            default:
                break;
        }
        off += dlen;
    }
    flush();
    if (!sawAudio) return std::nullopt;
    return caps;
}

std::optional<FormatChoice> selectFormat(const DacCapabilities& caps,
                                         const StreamRequest& req) {
    const AltSetting* best = nullptr;
    int bestScore = -1;
    for (const auto& alt : caps.altSettings) {
        const EndpointInfo* ep = alt.isoOutEndpoint();
        if (!ep) continue;
        if (alt.formatType != 0 && alt.formatType != 0x01) continue;  // Type I only
        // bmFormats bit 0 = PCM; a stated mask without it (float/DSD only)
        // is not something this driver can stream.
        if (alt.bmFormats != 0 && (alt.bmFormats & 0x01) == 0) continue;
        if (alt.channels != 0 && alt.channels < req.channels) continue;
        if (alt.bitResolution != 0 && alt.bitResolution < req.bits) continue;
        // Bandwidth: bytes per service interval at the requested rate.
        uint32_t bytesPerFrame = static_cast<uint32_t>(req.channels) *
                                 (alt.subslotSize ? alt.subslotSize : 4);
        // frames per interval, rounded up, plus one frame of headroom
        uint64_t framesPerInterval =
            (static_cast<uint64_t>(req.sampleRate) * ep->serviceIntervalUs() +
             999999) / 1000000 + 1;
        if (framesPerInterval * bytesPerFrame > ep->effectiveMaxPacket()) continue;

        int score = 0;
        if (alt.bitResolution == req.bits) score += 40;
        if (alt.subslotSize * 8 == req.bits) score += 10;
        if (ep->syncType() == 1) score += 15;              // async + feedback
        if (alt.channels == req.channels) score += 10;
        score -= alt.subslotSize;                          // prefer tighter slots
        if (score > bestScore) {
            bestScore = score;
            best = &alt;
        }
    }
    if (!best) return std::nullopt;
    FormatChoice choice;
    choice.alt = best;
    choice.sampleRate = req.sampleRate;
    choice.exactBits = (best->bitResolution == req.bits);
    // Rate is set through the clock source; exact when a writable clock exists.
    choice.exactRate = false;
    for (const auto& c : caps.clocks)
        if (c.frequencyWritable()) choice.exactRate = true;
    choice.reason = choice.exactRate
        ? "alt setting fits; sample rate set via clock source"
        : "alt setting fits; no writable clock, DAC default rate applies";
    return choice;
}

}  // namespace redrex_usb
