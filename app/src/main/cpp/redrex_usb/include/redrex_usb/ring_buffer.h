#pragma once
// Single-producer / single-consumer byte ring buffer.
// Producer: JNI write() from the player thread.
// Consumer: libusb iso transfer callback thread.
// Lock-free with acquire/release atomics; capacity must be a power of two.
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace redrex_usb {

class RingBuffer {
public:
    explicit RingBuffer(size_t capacityPow2)
        : buf_(capacityPow2), mask_(capacityPow2 - 1) {}

    size_t write(const uint8_t* src, size_t n) {
        size_t head = head_.load(std::memory_order_relaxed);
        size_t tail = tail_.load(std::memory_order_acquire);
        size_t freeSpace = buf_.size() - (head - tail);
        if (n > freeSpace) n = freeSpace;
        size_t pos = head & mask_;
        size_t first = std::min(n, buf_.size() - pos);
        std::memcpy(buf_.data() + pos, src, first);
        if (n > first) std::memcpy(buf_.data(), src + first, n - first);
        head_.store(head + n, std::memory_order_release);
        return n;
    }

    // Read exactly n bytes, zero-padding (silence) when underrunning.
    // Returns bytes of real audio; the rest is silence.
    size_t readPadded(uint8_t* dst, size_t n) {
        size_t tail = tail_.load(std::memory_order_relaxed);
        size_t head = head_.load(std::memory_order_acquire);
        size_t avail = head - tail;
        size_t real = std::min(n, avail);
        size_t pos = tail & mask_;
        size_t first = std::min(real, buf_.size() - pos);
        std::memcpy(dst, buf_.data() + pos, first);
        if (real > first) std::memcpy(dst + first, buf_.data(), real - first);
        if (real < n) std::memset(dst + real, 0, n - real);
        tail_.store(tail + real, std::memory_order_release);
        if (real < n) underruns_.fetch_add(1, std::memory_order_relaxed);
        return real;
    }

    size_t available() const {
        return head_.load(std::memory_order_acquire) -
               tail_.load(std::memory_order_acquire);
    }
    uint64_t underruns() const { return underruns_.load(std::memory_order_relaxed); }
    void clear() {
        tail_.store(head_.load(std::memory_order_acquire),
                    std::memory_order_release);
    }

private:
    std::vector<uint8_t> buf_;
    size_t mask_;
    std::atomic<size_t> head_{0};
    std::atomic<size_t> tail_{0};
    std::atomic<uint64_t> underruns_{0};
};

}  // namespace redrex_usb
