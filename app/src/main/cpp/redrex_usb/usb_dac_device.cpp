#include "redrex_usb/usb_dac_device.h"

#include <libusb.h>

#include <cstring>
#include <sys/select.h>

namespace redrex_usb {
namespace {
// UAC2 class-specific requests
constexpr uint8_t kCur = 0x01;
constexpr uint8_t kRange = 0x02;
// Clock source control selectors
constexpr uint16_t kClockFreqControl = 0x01;
// Feature unit control selectors
constexpr uint16_t kMuteControl = 0x01;
constexpr uint16_t kVolumeControl = 0x02;

std::string usbError(const char* what, int rc) {
    return std::string(what) + ": " + libusb_error_name(rc);
}
}  // namespace

UsbDacDevice::UsbDacDevice() = default;

UsbDacDevice::~UsbDacDevice() { close(); }

bool UsbDacDevice::open(int fd, const uint8_t* rawDescriptors, size_t len,
                        std::string* error) {
    auto caps = parseDescriptors(rawDescriptors, len);
    if (!caps) {
        if (error) *error = "could not parse USB descriptors";
        return false;
    }
    caps_ = *caps;
    int rc = libusb_init(&ctx_);
    if (rc != LIBUSB_SUCCESS) {
        if (error) *error = usbError("libusb_init", rc);
        return false;
    }
    // Adopt Android's fd. libusb must not close it; Android owns it.
    rc = libusb_wrap_sys_device(ctx_, static_cast<intptr_t>(fd), &handle_);
    if (rc != LIBUSB_SUCCESS) {
        if (error) *error = usbError("libusb_wrap_sys_device", rc);
        close();
        return false;
    }
    // Claim the AudioControl interface for the session so clock/volume
    // control requests have an owner. Best effort: some stacks accept the
    // control transfers without the claim, and a busy AC interface must not
    // by itself block playback.
    if (caps_.audioControlInterface != 0xFF) {
        libusb_detach_kernel_driver(handle_, caps_.audioControlInterface);
        audioControlClaimed_ =
            libusb_claim_interface(handle_, caps_.audioControlInterface) ==
            LIBUSB_SUCCESS;
    }
    return true;
}

bool UsbDacDevice::controlRequest(uint8_t request, uint16_t value,
                                  uint16_t index, uint8_t* data,
                                  uint16_t length, bool in) {
    uint8_t type = LIBUSB_REQUEST_TYPE_CLASS | LIBUSB_RECIPIENT_INTERFACE |
                   (in ? LIBUSB_ENDPOINT_IN : LIBUSB_ENDPOINT_OUT);
    int rc = libusb_control_transfer(handle_, type, request, value, index,
                                     data, length, 1000);
    return rc == length;
}

bool UsbDacDevice::setClockFrequency(uint32_t sampleRate, std::string* error) {
    bool sawWritable = false;
    for (const auto& clock : caps_.clocks) {
        if (!clock.frequencyWritable()) continue;
        sawWritable = true;
        uint8_t buf[4] = {static_cast<uint8_t>(sampleRate),
                          static_cast<uint8_t>(sampleRate >> 8),
                          static_cast<uint8_t>(sampleRate >> 16),
                          static_cast<uint8_t>(sampleRate >> 24)};
        uint16_t value = static_cast<uint16_t>(kClockFreqControl << 8);
        uint16_t index = static_cast<uint16_t>(
            (clock.id << 8) | caps_.audioControlInterface);
        if (!controlRequest(kCur, value, index, buf, 4, false)) continue;
        // A readable clock that positively reports another rate means the
        // DAC is not running at the requested rate: fail instead of playing
        // at the wrong speed. An unreadable readback is left unverified.
        if (clock.frequencyReadable()) {
            uint8_t readback[4] = {0, 0, 0, 0};
            if (controlRequest(kCur, value, index, readback, 4, true)) {
                uint32_t actual = static_cast<uint32_t>(readback[0]) |
                                  (static_cast<uint32_t>(readback[1]) << 8) |
                                  (static_cast<uint32_t>(readback[2]) << 16) |
                                  (static_cast<uint32_t>(readback[3]) << 24);
                if (actual != 0 && actual != sampleRate) {
                    if (error) {
                        *error = "clock readback " + std::to_string(actual) +
                                 "Hz != requested " +
                                 std::to_string(sampleRate) + "Hz";
                    }
                    return false;
                }
            }
        }
        return true;
    }
    if (error) {
        *error = sawWritable ? "clock frequency CUR request failed"
                             : "no writable UAC2 clock source";
    }
    return false;
}

bool UsbDacDevice::start(const StreamRequest& req, std::string* error) {
    if (!handle_) {
        if (error) *error = "device not open";
        return false;
    }
    if (streaming_) {
        if (error) *error = "stream already started";
        return false;
    }
    auto choice = selectFormat(caps_, req);
    if (!choice) {
        if (error) *error = "no alt setting fits the requested format";
        return false;
    }
    choice_ = *choice;
    request_ = req;
    const AltSetting& alt = *choice_.alt;

    // Detach kernel snd-usb-audio if bound; on Android this usually no-ops
    // because the fd already grants access.
    libusb_detach_kernel_driver(handle_, alt.interfaceNumber);
    int rc = libusb_claim_interface(handle_, alt.interfaceNumber);
    if (rc != LIBUSB_SUCCESS) {
        if (error) *error = usbError("claim interface", rc);
        return false;
    }
    interfaceClaimed_ = true;

    if (!setClockFrequency(req.sampleRate, error)) {
        releaseStreamingInterface();
        return false;
    }

    rc = libusb_set_interface_alt_setting(handle_, alt.interfaceNumber,
                                          alt.altSetting);
    if (rc != LIBUSB_SUCCESS) {
        if (error) *error = usbError("set alt setting", rc);
        releaseStreamingInterface();
        return false;
    }

    const EndpointInfo* ep = alt.isoOutEndpoint();
    frameBytes_ = req.channels * (alt.subslotSize ? alt.subslotSize : 4);
    serviceIntervalUs_ = ep->serviceIntervalUs();
    // Largest packet the accumulator in fillTransfer can emit; individual
    // packets vary (5/6 frames at 44.1 kHz) so the average rate is exact.
    uint32_t maxFramesPerPacket = static_cast<uint32_t>(
        (static_cast<uint64_t>(req.sampleRate) * serviceIntervalUs_ + 999999) /
        1000000);
    if (maxFramesPerPacket == 0) maxFramesPerPacket = 1;
    maxPacketBytes_ = maxFramesPerPacket * frameBytes_;
    if (maxPacketBytes_ > ep->effectiveMaxPacket())
        maxPacketBytes_ = ep->effectiveMaxPacket();
    packetAccumulator_ = 0;
    uint32_t packetBytes = maxPacketBytes_;

    ring_.clear();
    transfers_.reserve(kNumTransfers);
    transferBuffers_.assign(kNumTransfers,
                            std::vector<uint8_t>(packetBytes * kPacketsPerTransfer));
    for (int i = 0; i < kNumTransfers; ++i) {
        libusb_transfer* t = libusb_alloc_transfer(kPacketsPerTransfer);
        if (!t) {
            if (error) *error = "libusb_alloc_transfer failed";
            stop();
            return false;
        }
        libusb_fill_iso_transfer(t, handle_, ep->address,
                                 transferBuffers_[i].data(),
                                 static_cast<int>(transferBuffers_[i].size()),
                                 kPacketsPerTransfer, &UsbDacDevice::isoCallback,
                                 this, 1000);
        libusb_set_iso_packet_lengths(t, packetBytes);
        transfers_.push_back(t);
        fillTransfer(t);
        rc = libusb_submit_transfer(t);
        if (rc != LIBUSB_SUCCESS) {
            if (error) *error = usbError("submit iso transfer", rc);
            stop();
            return false;
        }
    }
    streaming_ = true;
    eventThreadRun_ = true;
    eventThread_ = std::thread(&UsbDacDevice::eventLoop, this);
    return true;
}

void UsbDacDevice::eventLoop() {
    while (eventThreadRun_.load(std::memory_order_relaxed)) {
        timeval tv{0, 100000};  // 100 ms: bounded so stop() can join promptly
        libusb_handle_events_timeout_completed(ctx_, &tv, nullptr);
    }
}

void UsbDacDevice::fillTransfer(libusb_transfer* t) {
    // libusb lays iso packets out contiguously by their lengths, so the
    // write offset accumulates actual packet bytes, not a fixed stride.
    size_t offset = 0;
    for (int i = 0; i < t->num_iso_packets; ++i) {
        auto& pkt = t->iso_packet_desc[i];
        // Variable packet lengths from a rate accumulator: at 44.1 kHz and
        // a 125 us interval this alternates 5/6 frames, averaging exactly
        // 44.1 kHz instead of rounding every packet up to 48 kHz.
        packetAccumulator_ +=
            static_cast<uint64_t>(request_.sampleRate) * serviceIntervalUs_;
        uint32_t frames =
            static_cast<uint32_t>(packetAccumulator_ / 1000000);
        packetAccumulator_ %= 1000000;
        uint32_t bytes = frames * frameBytes_;
        if (bytes > maxPacketBytes_) bytes = maxPacketBytes_;
        ring_.readPadded(t->buffer + offset, bytes);
        offset += bytes;
        pkt.length = static_cast<int>(bytes);
        pkt.actual_length = static_cast<int>(bytes);
    }
}

void UsbDacDevice::isoCallback(libusb_transfer* t) {
    auto* self = static_cast<UsbDacDevice*>(t->user_data);
    if (!self->streaming_) return;
    if (t->status != LIBUSB_TRANSFER_COMPLETED) {
        self->transferErrors_.fetch_add(1, std::memory_order_relaxed);
        if (t->status == LIBUSB_TRANSFER_NO_DEVICE) {
            self->streaming_ = false;
            return;
        }
    }
    self->fillTransfer(t);
    if (libusb_submit_transfer(t) != LIBUSB_SUCCESS)
        self->transferErrors_.fetch_add(1, std::memory_order_relaxed);
}

size_t UsbDacDevice::writePcm(const uint8_t* data, size_t bytes) {
    size_t accepted = ring_.write(data, bytes);
    uint32_t bytesPerFrame =
        request_.channels * (choice_.alt && choice_.alt->subslotSize
                                 ? choice_.alt->subslotSize : 4);
    if (bytesPerFrame) framesWritten_.fetch_add(accepted / bytesPerFrame);
    return accepted;  // iso callbacks run on the dedicated event thread
}

namespace {
// Channels carrying a control, master (0) first. Many DACs expose volume
// only per channel; writing every listed channel keeps them together.
std::vector<uint8_t> volumeChannels(const FeatureUnit& unit) {
    std::vector<uint8_t> channels;
    for (size_t i = 0; i < unit.controlsPerChannel.size() && i < 256; ++i) {
        if (unit.channelHasVolume(i)) channels.push_back(static_cast<uint8_t>(i));
    }
    return channels;
}
std::vector<uint8_t> muteChannels(const FeatureUnit& unit) {
    std::vector<uint8_t> channels;
    for (size_t i = 0; i < unit.controlsPerChannel.size() && i < 256; ++i) {
        if (unit.channelHasMute(i)) channels.push_back(static_cast<uint8_t>(i));
    }
    return channels;
}
}  // namespace

bool UsbDacDevice::setVolumeDb256(int16_t db256) {
    const FeatureUnit* unit = caps_.volumeUnit();
    if (!unit || !handle_) return false;
    uint8_t buf[2] = {static_cast<uint8_t>(db256 & 0xFF),
                      static_cast<uint8_t>((db256 >> 8) & 0xFF)};
    bool any = false;
    for (uint8_t channel : volumeChannels(*unit)) {
        uint16_t value = static_cast<uint16_t>((kVolumeControl << 8) | channel);
        uint16_t index = static_cast<uint16_t>(
            (unit->id << 8) | caps_.audioControlInterface);
        if (controlRequest(kCur, value, index, buf, 2, false)) any = true;
    }
    return any;
}

bool UsbDacDevice::getVolumeDb256(int16_t* db256) {
    const FeatureUnit* unit = caps_.volumeUnit();
    if (!unit || !handle_ || !db256) return false;
    for (uint8_t channel : volumeChannels(*unit)) {
        uint8_t buf[2] = {0, 0};
        uint16_t value = static_cast<uint16_t>((kVolumeControl << 8) | channel);
        uint16_t index = static_cast<uint16_t>(
            (unit->id << 8) | caps_.audioControlInterface);
        if (controlRequest(kCur, value, index, buf, 2, true)) {
            *db256 = static_cast<int16_t>(buf[0] | (buf[1] << 8));
            return true;
        }
    }
    return false;
}

bool UsbDacDevice::volumeRange(int16_t* minDb256, int16_t* maxDb256,
                               int16_t* stepDb256) {
    const FeatureUnit* unit = caps_.volumeUnit();
    if (!unit || !handle_) return false;
    for (uint8_t channel : volumeChannels(*unit)) {
        uint8_t buf[8] = {0};
        uint16_t value = static_cast<uint16_t>((kVolumeControl << 8) | channel);
        uint16_t index = static_cast<uint16_t>(
            (unit->id << 8) | caps_.audioControlInterface);
        if (!controlRequest(kRange, value, index, buf, sizeof(buf), true))
            continue;
        uint16_t subRanges = static_cast<uint16_t>(buf[0] | (buf[1] << 8));
        if (subRanges < 1) continue;
        auto rd = [&](int off) {
            return static_cast<int16_t>(buf[off] | (buf[off + 1] << 8));
        };
        if (minDb256) *minDb256 = rd(2);
        if (maxDb256) *maxDb256 = rd(4);
        if (stepDb256) *stepDb256 = rd(6);
        return true;
    }
    return false;
}

bool UsbDacDevice::setMute(bool muted) {
    const FeatureUnit* unit = caps_.muteUnit();
    if (!unit || !handle_) return false;
    uint8_t buf[1] = {static_cast<uint8_t>(muted ? 1 : 0)};
    bool any = false;
    for (uint8_t channel : muteChannels(*unit)) {
        uint16_t value = static_cast<uint16_t>((kMuteControl << 8) | channel);
        uint16_t index = static_cast<uint16_t>(
            (unit->id << 8) | caps_.audioControlInterface);
        if (controlRequest(kCur, value, index, buf, 1, false)) any = true;
    }
    return any;
}

bool UsbDacDevice::getMute(bool* muted) {
    const FeatureUnit* unit = caps_.muteUnit();
    if (!unit || !handle_ || !muted) return false;
    for (uint8_t channel : muteChannels(*unit)) {
        uint8_t buf[1] = {0};
        uint16_t value = static_cast<uint16_t>((kMuteControl << 8) | channel);
        uint16_t index = static_cast<uint16_t>(
            (unit->id << 8) | caps_.audioControlInterface);
        if (controlRequest(kCur, value, index, buf, 1, true)) {
            *muted = buf[0] != 0;
            return true;
        }
    }
    return false;
}

void UsbDacDevice::releaseStreamingInterface() {
    if (handle_ && interfaceClaimed_ && choice_.alt) {
        libusb_set_interface_alt_setting(handle_, choice_.alt->interfaceNumber, 0);
        libusb_release_interface(handle_, choice_.alt->interfaceNumber);
    }
    interfaceClaimed_ = false;
}

void UsbDacDevice::stop() {
    streaming_ = false;
    for (auto* t : transfers_) libusb_cancel_transfer(t);
    if (eventThread_.joinable()) {
        // The event thread delivers the cancellation callbacks; give it a
        // bounded window, then stop and join it before freeing transfers.
        for (int i = 0; i < 50; ++i) {
            bool pending = false;
            for (auto* t : transfers_)
                if (t->status == LIBUSB_TRANSFER_CANCELLED) pending = true;
            if (!pending) break;
            timeval tv{0, 10000};
            select(0, nullptr, nullptr, nullptr, &tv);
        }
        eventThreadRun_ = false;
        eventThread_.join();
    }
    for (auto* t : transfers_) libusb_free_transfer(t);
    transfers_.clear();
    transferBuffers_.clear();
    releaseStreamingInterface();
}

void UsbDacDevice::close() {
    stop();
    if (handle_ && audioControlClaimed_) {
        libusb_release_interface(handle_, caps_.audioControlInterface);
        audioControlClaimed_ = false;
    }
    if (handle_) {
        libusb_close(handle_);  // does not close Android's fd (wrapped)
        handle_ = nullptr;
    }
    if (ctx_) {
        libusb_exit(ctx_);
        ctx_ = nullptr;
    }
}

DeviceStats UsbDacDevice::stats() const {
    DeviceStats s;
    s.framesWritten = framesWritten_.load(std::memory_order_relaxed);
    s.underruns = ring_.underruns();
    s.transferErrors = transferErrors_.load(std::memory_order_relaxed);
    s.streaming = streaming_;
    return s;
}

}  // namespace redrex_usb
