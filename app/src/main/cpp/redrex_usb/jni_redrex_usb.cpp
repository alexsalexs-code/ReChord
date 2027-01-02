// JNI bridge for the own USB DAC driver (branch usb-driver-propio).
// libusb 1.0.29 is vendored beside this file (LGPL-2.1, separate .so,
// dynamically linked). Real USB I/O runs through UsbDacDevice; the
// simulation screen keeps working without any DAC attached.
#include <jni.h>

#include <cstdint>
#include <string>

#include "redrex_usb/descriptors.h"
#include "redrex_usb/route_policy.h"
#include "redrex_usb/usb_dac_device.h"

using redrex_usb::StreamRequest;
using redrex_usb::UsbDacDevice;

namespace {
UsbDacDevice* fromHandle(jlong h) {
    return reinterpret_cast<UsbDacDevice*>(static_cast<intptr_t>(h));
}
jstring toJString(JNIEnv* env, const std::string& s) {
    return env->NewStringUTF(s.c_str());
}
}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_music_bitchord_usbtest_UsbSimActivity_nativeStatus(JNIEnv* env, jobject) {
    redrex_usb::RoutePolicy policy;
    auto state = policy.on(redrex_usb::Event::DacConnected);
    (void)state;
    return env->NewStringUTF(
        "redrex_usb nativo cargado (libusb 1.0.29 vendorizado + parser UAC2 "
        "+ política de ruta). Sin DAC real conectado, la ruta sigue normal.");
}

JNIEXPORT jlong JNICALL
Java_com_music_bitchord_usbtest_UsbDacNative_nativeCreate(JNIEnv*, jobject) {
    return static_cast<jlong>(
        reinterpret_cast<intptr_t>(new UsbDacDevice()));
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_usbtest_UsbDacNative_nativeDestroy(JNIEnv*, jobject,
                                                            jlong h) {
    delete fromHandle(h);
}

// Returns null on success, error message otherwise.
JNIEXPORT jstring JNICALL
Java_com_music_bitchord_usbtest_UsbDacNative_nativeOpen(
    JNIEnv* env, jobject, jlong h, jint fd, jbyteArray descriptors) {
    jsize len = env->GetArrayLength(descriptors);
    jbyte* bytes = env->GetByteArrayElements(descriptors, nullptr);
    std::string error;
    bool ok = fromHandle(h)->open(fd, reinterpret_cast<uint8_t*>(bytes),
                                  static_cast<size_t>(len), &error);
    env->ReleaseByteArrayElements(descriptors, bytes, JNI_ABORT);
    return ok ? nullptr : toJString(env, error);
}

JNIEXPORT jstring JNICALL
Java_com_music_bitchord_usbtest_UsbDacNative_nativeStart(
    JNIEnv* env, jobject, jlong h, jint sampleRate, jint bits, jint channels) {
    StreamRequest req{static_cast<uint32_t>(sampleRate),
                      static_cast<uint8_t>(bits),
                      static_cast<uint8_t>(channels)};
    std::string error;
    bool ok = fromHandle(h)->start(req, &error);
    return ok ? nullptr : toJString(env, error);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_usbtest_UsbDacNative_nativeStop(JNIEnv*, jobject,
                                                        jlong h) {
    fromHandle(h)->stop();
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_usbtest_UsbDacNative_nativeClose(JNIEnv*, jobject,
                                                         jlong h) {
    fromHandle(h)->close();
}

// Writes PCM from a direct ByteBuffer; returns bytes accepted.
JNIEXPORT jint JNICALL
Java_com_music_bitchord_usbtest_UsbDacNative_nativeWrite(
    JNIEnv* env, jobject, jlong h, jobject buffer, jint offset, jint length) {
    auto* base = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
    if (!base) return -1;
    size_t accepted = fromHandle(h)->writePcm(base + offset,
                                              static_cast<size_t>(length));
    return static_cast<jint>(accepted);
}

JNIEXPORT jboolean JNICALL
Java_com_music_bitchord_usbtest_UsbDacNative_nativeSetVolumeDb256(
    JNIEnv*, jobject, jlong h, jint db256) {
    return fromHandle(h)->setVolumeDb256(static_cast<int16_t>(db256))
               ? JNI_TRUE : JNI_FALSE;
}

// Returns [framesWritten, underruns, transferErrors, streaming?1:0]
JNIEXPORT jlongArray JNICALL
Java_com_music_bitchord_usbtest_UsbDacNative_nativeStats(JNIEnv* env, jobject,
                                                         jlong h) {
    auto s = fromHandle(h)->stats();
    jlong values[4] = {static_cast<jlong>(s.framesWritten),
                       static_cast<jlong>(s.underruns),
                       static_cast<jlong>(s.transferErrors),
                       s.streaming ? 1 : 0};
    jlongArray out = env->NewLongArray(4);
    env->SetLongArrayRegion(out, 0, 4, values);
    return out;
}

}  // extern "C"
