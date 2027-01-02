package com.music.bitchord.playback.audio.bitperfect.usb.redrex

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class PcmFormat(val sampleRate: Int, val bits: Int, val channels: Int = 2)

data class DacStats(
    val framesWritten: Long,
    val underruns: Long,
    val transferErrors: Long,
    val streaming: Boolean,
)

/** Hardware volume range in dB, as reported by the DAC's Feature Unit. */
data class DacVolumeRangeDb(
    val minDb: Double,
    val maxDb: Double,
    val stepDb: Double,
)

/**
 * Public API of the own USB DAC driver (test branch).
 *
 * Flow: [findDac] -> [requestPermission] -> [open] -> [start] ->
 * [writePcm] in a loop -> [stop]/[close]. All native work happens in
 * libredrex_usb.so; this class only owns the Android side (UsbManager,
 * permission, fd lifetime).
 */
class UsbDacController(private val context: Context) {

    private val usbManager =
        context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var connection: UsbDeviceConnection? = null
    private var handle: Long = 0
    private var scratch: ByteBuffer =
        ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.LITTLE_ENDIAN)

    /** First connected device exposing a USB Audio streaming interface. */
    fun findDac(): UsbDevice? = usbManager.deviceList.values.firstOrNull { dev ->
        (0 until dev.interfaceCount).any { i ->
            val iface = dev.getInterface(i)
            iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                iface.interfaceSubclass == SUBCLASS_AUDIO_STREAMING
        }
    }

    fun hasPermission(device: UsbDevice): Boolean =
        usbManager.hasPermission(device)

    /**
     * Ask Android for USB permission. [onResult] fires on the main thread
     * with true when granted. The user sees the system dialog once per DAC.
     */
    fun requestPermission(device: UsbDevice, onResult: (Boolean) -> Unit) {
        if (hasPermission(device)) {
            onResult(true)
            return
        }
        val action = "com.music.redrex.USB_PERMISSION"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != action) return
                ctx.unregisterReceiver(this)
                val granted = intent.getBooleanExtra(
                    UsbManager.EXTRA_PERMISSION_GRANTED, false,
                )
                onResult(granted)
            }
        }
        val filter = IntentFilter(action)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pending = PendingIntent.getBroadcast(
            context, 0, Intent(action).setPackage(context.packageName), flags,
        )
        usbManager.requestPermission(device, pending)
    }

    /** Open the DAC. Requires permission. Returns null on success. */
    fun open(device: UsbDevice): String? {
        val conn = usbManager.openDevice(device)
            ?: return "UsbManager.openDevice returned null"
        connection = conn
        handle = UsbDacNative.nativeCreate()
        // Android owns the fd; native code wraps it with
        // libusb_wrap_sys_device and never closes it.
        val error = UsbDacNative.nativeOpen(handle, conn.fileDescriptor, conn.rawDescriptors)
        if (error != null) close()
        return error
    }

    /** Claim the streaming interface and start iso transfers. */
    fun start(format: PcmFormat): String? =
        if (handle == 0L) "DAC not open"
        else UsbDacNative.nativeStart(handle, format.sampleRate, format.bits, format.channels)

    /**
     * Queue interleaved PCM in the format given to [start].
     * Returns bytes accepted; retry the remainder when the ring is full.
     */
    fun writePcm(data: ByteArray, offset: Int = 0, length: Int = data.size): Int {
        if (handle == 0L) return -1
        if (scratch.capacity() < length) {
            scratch = ByteBuffer.allocateDirect(length).order(ByteOrder.LITTLE_ENDIAN)
        }
        scratch.clear()
        scratch.put(data, offset, length)
        return UsbDacNative.nativeWrite(handle, scratch, 0, length)
    }

    /** Hardware volume in dB (e.g. -12.0). False when unsupported. */
    fun setVolumeDb(db: Double): Boolean =
        handle != 0L && UsbDacNative.nativeSetVolumeDb256(handle, (db * 256).toInt())

    /** Hardware volume range in dB, or null when the DAC does not answer. */
    fun volumeRange(): DacVolumeRangeDb? {
        if (handle == 0L) return null
        val values = UsbDacNative.nativeVolumeRangeDb256(handle) ?: return null
        if (values.size < 3) return null
        return DacVolumeRangeDb(values[0] / 256.0, values[1] / 256.0, values[2] / 256.0)
    }

    /** Current hardware volume in dB, or null when the DAC does not answer. */
    fun getVolumeDb(): Double? {
        if (handle == 0L) return null
        val values = UsbDacNative.nativeGetVolumeDb256(handle) ?: return null
        if (values.isEmpty()) return null
        return values[0] / 256.0
    }

    /** Hardware mute. False when unsupported. */
    fun setMute(muted: Boolean): Boolean =
        handle != 0L && UsbDacNative.nativeSetMute(handle, muted)

    /** Current hardware mute, or null when unknown/unsupported. */
    fun getMute(): Boolean? {
        if (handle == 0L) return null
        return when (UsbDacNative.nativeGetMute(handle)) {
            1 -> true
            0 -> false
            else -> null
        }
    }

    fun stats(): DacStats {
        if (handle == 0L) return DacStats(0, 0, 0, false)
        val s = UsbDacNative.nativeStats(handle)
        return DacStats(s[0], s[1], s[2], s[3] != 0L)
    }

    fun stop() {
        if (handle != 0L) UsbDacNative.nativeStop(handle)
    }

    fun close() {
        if (handle != 0L) {
            UsbDacNative.nativeClose(handle)
            UsbDacNative.nativeDestroy(handle)
            handle = 0
        }
        connection?.close()
        connection = null
    }

    companion object {
        private const val SUBCLASS_AUDIO_STREAMING = 0x02
    }
}
