package com.music.bitchord.playback.audio.bitperfect.usb.redrex

import java.nio.ByteBuffer

/** JNI declarations for libredrex_usb.so. See cpp/src/jni_bridge.cpp. */
internal object UsbDacNative {
    init {
        // libusb first: libredrex_usb.so links against it dynamically.
        System.loadLibrary("usb-1.0")
        System.loadLibrary("redrex_usb")
    }

    external fun nativeCreate(): Long
    external fun nativeDestroy(handle: Long)
    /** @return null on success, error message otherwise. */
    external fun nativeOpen(handle: Long, fd: Int, descriptors: ByteArray): String?
    /** @return null on success, error message otherwise. */
    external fun nativeStart(handle: Long, sampleRate: Int, bits: Int, channels: Int): String?
    external fun nativeStop(handle: Long)
    external fun nativeClose(handle: Long)
    /** PCM must live in a direct ByteBuffer. Returns bytes accepted. */
    external fun nativeWrite(handle: Long, buffer: ByteBuffer, offset: Int, length: Int): Int
    external fun nativeSetVolumeDb256(handle: Long, db256: Int): Boolean
    /** [min, max, step] in 1/256 dB, or null when the DAC does not answer. */
    external fun nativeVolumeRangeDb256(handle: Long): IntArray?
    /** [current] in 1/256 dB, or null when the DAC does not answer. */
    external fun nativeGetVolumeDb256(handle: Long): IntArray?
    external fun nativeSetMute(handle: Long, muted: Boolean): Boolean
    /** 1 muted, 0 not muted, -1 unknown/unsupported. */
    external fun nativeGetMute(handle: Long): Int
    /** [framesWritten, underruns, transferErrors, streaming] */
    external fun nativeStats(handle: Long): LongArray
}
