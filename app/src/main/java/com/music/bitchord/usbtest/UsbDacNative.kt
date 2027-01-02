package com.music.bitchord.usbtest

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
    /** [framesWritten, underruns, transferErrors, streaming] */
    external fun nativeStats(handle: Long): LongArray
}
