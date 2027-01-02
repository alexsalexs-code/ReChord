// Minimal JNI surface for the own USB driver prototype.
// Real libusb I/O is not vendored yet; this only proves the native
// descriptor/route-policy code compiles into the Preview APK and loads.
#include <jni.h>

#include "redrex_usb/descriptors.h"
#include "redrex_usb/route_policy.h"

extern "C" JNIEXPORT jstring JNICALL
Java_com_music_bitchord_usbtest_UsbSimActivity_nativeStatus(JNIEnv* env, jobject) {
    redrex_usb::RoutePolicy policy;
    auto state = policy.on(redrex_usb::Event::DacConnected);
    (void)state;
    return env->NewStringUTF("redrex_usb nativo cargado (parser UAC2 + política de ruta)");
}
