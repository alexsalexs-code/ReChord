#pragma once
// RedRex USB DAC driver prototype (GPL-3.0).
// UAC2 descriptor model + parser. Pure C++17, no Android/libusb dependency,
// so it can be unit-tested on the host.
#include <cstdint>
#include <optional>
#include <string>
#include <vector>

namespace redrex_usb {

struct EndpointInfo {
    uint8_t address = 0;        // bEndpointAddress (0x01..0x0F out, 0x81.. in)
    uint8_t attributes = 0;     // bmAttributes: transfer type + sync type
    uint16_t maxPacketSize = 0; // wMaxPacketSize (raw, incl. multiplier bits)
    uint8_t interval = 0;       // bInterval
    bool isIsochronous() const { return (attributes & 0x03) == 0x01; }
    bool isOut() const { return (address & 0x80) == 0; }
    // Sync type: 0 none, 1 async, 2 adaptive, 3 synchronous.
    uint8_t syncType() const { return (attributes >> 2) & 0x03; }
    // Effective bytes per service interval, applying the high-bandwidth
    // multiplier bits of wMaxPacketSize.
    uint16_t effectiveMaxPacket() const {
        uint16_t base = maxPacketSize & 0x07FF;
        uint16_t mult = ((maxPacketSize >> 11) & 0x03) + 1;
        return static_cast<uint16_t>(base * mult);
    }
    // High-speed isochronous service interval: 125us * 2^(bInterval-1).
    uint32_t serviceIntervalUs() const {
        if (interval <= 1) return 125;
        uint32_t shift = interval - 1;
        if (shift > 7) shift = 7;
        return 125u << shift;
    }
};

struct AltSetting {
    uint8_t interfaceNumber = 0;
    uint8_t altSetting = 0;
    uint8_t terminalLink = 0;   // bTerminalLink of AS_GENERAL
    uint8_t formatType = 0;     // 1 = Type I PCM
    uint8_t channels = 0;       // bNrChannels of AS_GENERAL (0 = unstated)
    uint32_t bmFormats = 0;     // bmFormats of AS_GENERAL; bit 0 = PCM
    uint8_t subslotSize = 0;    // bSubslotSize (bytes per sample slot)
    uint8_t bitResolution = 0;  // bBitResolution
    std::vector<EndpointInfo> endpoints;
    const EndpointInfo* isoOutEndpoint() const {
        for (const auto& e : endpoints)
            if (e.isIsochronous() && e.isOut()) return &e;
        return nullptr;
    }
    const EndpointInfo* feedbackEndpoint() const {
        for (const auto& e : endpoints)
            if (e.isIsochronous() && !e.isOut()) return &e;
        return nullptr;
    }
};

struct ClockSource {
    uint8_t id = 0;
    // bmAttributes: D1..0 clock type, D3..2 frequency control
    // (00 none, 01 read-only, 11 read/write), D5..4 validity control.
    uint8_t attributes = 0;
    bool frequencyWritable() const { return ((attributes >> 2) & 0x03) == 0x03; }
    bool frequencyReadable() const { return ((attributes >> 2) & 0x03) != 0x00; }
};

struct FeatureUnit {
    uint8_t id = 0;
    uint8_t sourceId = 0;
    // bmaControls per channel (master first), 2-bit fields:
    // D1..0 mute, D3..2 volume (01 read-only, 11 read/write).
    std::vector<uint32_t> controlsPerChannel;
    bool channelHasMute(size_t channel) const {
        return channel < controlsPerChannel.size() &&
               (controlsPerChannel[channel] & 0x03) != 0;
    }
    bool channelHasVolume(size_t channel) const {
        return channel < controlsPerChannel.size() &&
               ((controlsPerChannel[channel] >> 2) & 0x03) != 0;
    }
    bool hasVolume() const {
        for (size_t i = 0; i < controlsPerChannel.size(); ++i)
            if (channelHasVolume(i)) return true;
        return false;
    }
    bool hasMute() const {
        for (size_t i = 0; i < controlsPerChannel.size(); ++i)
            if (channelHasMute(i)) return true;
        return false;
    }
};

struct DacCapabilities {
    uint16_t vendorId = 0;
    uint16_t productId = 0;
    uint8_t audioControlInterface = 0xFF;
    std::vector<AltSetting> altSettings;  // playback (AS) alt settings only
    std::vector<ClockSource> clocks;
    std::vector<FeatureUnit> featureUnits;
    bool isUac2 = false;

    const FeatureUnit* volumeUnit() const {
        for (const auto& f : featureUnits)
            if (f.hasVolume()) return &f;
        return nullptr;
    }
    const FeatureUnit* muteUnit() const {
        for (const auto& f : featureUnits)
            if (f.hasMute()) return &f;
        return nullptr;
    }
};

// Parse a raw USB descriptor blob (as returned by
// UsbDeviceConnection.getRawDescriptors() on Android, which starts with the
// device descriptor followed by the configuration descriptor tree).
// Returns nullopt on malformed input; never reads out of bounds.
std::optional<DacCapabilities> parseDescriptors(const uint8_t* data, size_t len);

struct StreamRequest {
    uint32_t sampleRate = 48000;
    uint8_t bits = 24;
    uint8_t channels = 2;
};

struct FormatChoice {
    const AltSetting* alt = nullptr;
    uint32_t sampleRate = 0;
    bool exactRate = false;   // DAC clock can be set to the requested rate
    bool exactBits = false;   // bit resolution matches exactly
    std::string reason;
};

// Pick the best alt setting for a request. UAC2 DACs accept the sample rate
// via the clock source control, so any alt setting whose endpoint bandwidth
// fits rate*channels*subslot is a candidate; we prefer exact bit depth,
// then smallest sufficient subslot, then async endpoints (feedback-driven).
std::optional<FormatChoice> selectFormat(const DacCapabilities& caps,
                                         const StreamRequest& req);

}  // namespace redrex_usb
