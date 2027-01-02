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
    for (const auto& clock : caps_.clocks) {
        if (!clock.frequencyWritable()) continue;
        uint8_t buf[4] = {static_cast<uint8_t>(sampleRate),
                          static_cast<uint8_t>(sampleRate >> 8),
                          static_cast<uint8_t>(sampleRate >> 16),
                          static_cast<uint8_t>(sampleRate >> 24)};
        uint16_t value = static_cast<uint16_t>(kClockFreqControl << 8);
        uint16_t index = static_cast<uint16_t>(
            (clock.id << 8) | caps_.audioControlInterface);
        if (!controlRequest(kCur, value, index, buf, 4, false)) {
            if (error) *error = "clock frequency CUR request failed";
            return false;
        }
        return true;
    }
    return true;  // no writable clock: DAC default rate, not fatal in v0.1
}

bool UsbDacDevice::start(const StreamRequest& req, std::string* error) {
    if (!handle_) {
        if (error) *error = "device not open";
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

    if (!setClockFrequency(req.sampleRate, error)) return false;

    rc = libusb_set_interface_alt_setting(handle_, alt.interfaceNumber,
                                          alt.altSetting);
    if (rc != LIBUSB_SUCCESS) {
        if (error) *error = usbError("set alt setting", rc);
        return false;
    }

    const EndpointInfo* ep = alt.isoOutEndpoint();
    uint32_t bytesPerFrame = req.channels * (alt.subslotSize ? alt.subslotSize : 4);
    uint32_t framesPerPacket = (req.sampleRate + 7999) / 8000;
    uint32_t packetBytes = framesPerPacket * bytesPerFrame;
    if (packetBytes > ep->effectiveMaxPacket())
        packetBytes = ep->effectiveMaxPacket();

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
    for (int i = 0; i < t->num_iso_packets; ++i) {
        auto& pkt = t->iso_packet_desc[i];
        ring_.readPadded(t->buffer + pkt.length * 0 +
                             static_cast<size_t>(i) * pkt.length,
                         pkt.length);
        pkt.actual_length = pkt.length;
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

bool UsbDacDevice::setVolumeDb256(int16_t db256) {
    const FeatureUnit* unit = caps_.volumeUnit();
    if (!unit || !handle_) return false;
    uint8_t buf[2] = {static_cast<uint8_t>(db256 & 0xFF),
                      static_cast<uint8_t>((db256 >> 8) & 0xFF)};
    uint16_t value = static_cast<uint16_t>((kVolumeControl << 8) | 0);  // master ch
    uint16_t index = static_cast<uint16_t>(
        (unit->id << 8) | caps_.audioControlInterface);
    return controlRequest(kCur, value, index, buf, 2, false);
}

bool UsbDacDevice::volumeRange(int16_t* minDb256, int16_t* maxDb256,
                               int16_t* stepDb256) {
    const FeatureUnit* unit = caps_.volumeUnit();
    if (!unit || !handle_) return false;
    uint8_t buf[8] = {0};
    uint16_t value = static_cast<uint16_t>((kVolumeControl << 8) | 0);
    uint16_t index = static_cast<uint16_t>(
        (unit->id << 8) | caps_.audioControlInterface);
    if (!controlRequest(kRange, value, index, buf, sizeof(buf), true))
        return false;
    auto rd = [&](int off) {
        return static_cast<int16_t>(buf[off] | (buf[off + 1] << 8));
    };
    if (minDb256) *minDb256 = rd(2);
    if (maxDb256) *maxDb256 = rd(4);
    if (stepDb256) *stepDb256 = rd(6);
    return true;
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
    if (handle_ && interfaceClaimed_ && choice_.alt) {
        libusb_set_interface_alt_setting(handle_, choice_.alt->interfaceNumber, 0);
        libusb_release_interface(handle_, choice_.alt->interfaceNumber);
        interfaceClaimed_ = false;
    }
}

void UsbDacDevice::close() {
    stop();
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
