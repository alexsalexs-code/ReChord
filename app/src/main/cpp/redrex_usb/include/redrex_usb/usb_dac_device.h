#pragma once
// Native USB DAC session on top of libusb (vendored, LGPL-2.1).
// Android hands us an already-open file descriptor from
// UsbDeviceConnection.getFileDescriptor(); libusb_wrap_sys_device adopts it,
// so no root and no /dev/bus/usb access is needed.
#include <atomic>
#include <cstdint>
#include <memory>
#include <string>
#include <thread>
#include <vector>

#include "redrex_usb/descriptors.h"
#include "redrex_usb/ring_buffer.h"

struct libusb_context;
struct libusb_device_handle;
struct libusb_transfer;

namespace redrex_usb {

struct DeviceStats {
    uint64_t framesWritten = 0;   // PCM frames accepted from the player
    uint64_t underruns = 0;       // iso packets padded with silence
    uint64_t transferErrors = 0;
    bool streaming = false;
};

class UsbDacDevice {
public:
    UsbDacDevice();
    ~UsbDacDevice();
    UsbDacDevice(const UsbDacDevice&) = delete;
    UsbDacDevice& operator=(const UsbDacDevice&) = delete;

    // fd: Android UsbDeviceConnection fd (ownership stays with Android;
    // we must not close it). rawDescriptors: getRawDescriptors() blob.
    bool open(int fd, const uint8_t* rawDescriptors, size_t len,
              std::string* error);
    // Choose format, claim interface, set alt setting + clock frequency,
    // and start the isochronous pipeline.
    bool start(const StreamRequest& req, std::string* error);
    void stop();
    void close();

    // Queue interleaved PCM matching the started format. Returns bytes
    // accepted (may be less when the ring is full; caller retries).
    size_t writePcm(const uint8_t* data, size_t bytes);

    // Hardware volume via UAC2 Feature Unit, in 1/256 dB steps.
    // Returns false when the DAC exposes no volume control.
    bool setVolumeDb256(int16_t db256);
    bool getVolumeDb256(int16_t* db256);
    bool volumeRange(int16_t* minDb256, int16_t* maxDb256, int16_t* stepDb256);
    bool setMute(bool muted);
    bool getMute(bool* muted);

    DeviceStats stats() const;
    const DacCapabilities& capabilities() const { return caps_; }
    bool isOpen() const { return handle_ != nullptr; }

private:
    static void isoCallback(libusb_transfer* transfer);
    void fillTransfer(libusb_transfer* transfer);
    bool setClockFrequency(uint32_t sampleRate, std::string* error);
    bool controlRequest(uint8_t request, uint16_t value, uint16_t index,
                        uint8_t* data, uint16_t length, bool in);
    void releaseStreamingInterface();

    libusb_context* ctx_ = nullptr;
    libusb_device_handle* handle_ = nullptr;
    DacCapabilities caps_;
    FormatChoice choice_{};
    StreamRequest request_{};
    bool interfaceClaimed_ = false;
    bool audioControlClaimed_ = false;
    // Iso packet sizing for the running stream: packets carry a variable
    // frame count (e.g. 5/6 frames at 44.1 kHz) so the average rate is
    // exact instead of rounding every packet up to the next kilohertz.
    uint32_t maxPacketBytes_ = 0;
    uint32_t frameBytes_ = 0;
    uint32_t serviceIntervalUs_ = 125;
    uint64_t packetAccumulator_ = 0;
    std::atomic<bool> streaming_{false};
    // Dedicated libusb event thread: iso callbacks must fire even when the
    // player is not actively writing (pause, underrun, disconnect).
    std::thread eventThread_;
    std::atomic<bool> eventThreadRun_{false};
    void eventLoop();

    static constexpr int kNumTransfers = 8;
    static constexpr int kPacketsPerTransfer = 8;  // 8 service intervals each
    std::vector<libusb_transfer*> transfers_;
    std::vector<std::vector<uint8_t>> transferBuffers_;
    RingBuffer ring_{1 << 18};  // 256 KiB, ~0.7 s of 24/96 stereo
    std::atomic<uint64_t> framesWritten_{0};
    std::atomic<uint64_t> transferErrors_{0};
};

}  // namespace redrex_usb
