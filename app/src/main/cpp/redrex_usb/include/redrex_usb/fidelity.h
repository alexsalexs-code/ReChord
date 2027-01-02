#pragma once
// Puntaje de fidelidad estilo panel de información de audio (idea tipo
// Poweramp), pero explicable: cada punto perdido dice por qué y cómo
// arreglarlo. Sin humo: si no va bit-perfect, se dice.
#include <string>
#include <vector>
#include "redrex_usb/route_policy.h"

namespace redrex_usb {

struct FidelityReport {
    int score = 0;                       // 0..100
    std::vector<std::string> notes;      // qué suma y qué resta, en claro
};

inline FidelityReport fidelity(Route route, bool exactRate, bool exactBits,
                               bool dspBypassed, bool hardwareVolume) {
    FidelityReport r;
    switch (route) {
    case Route::UsbDirect:
        r.score += 50; r.notes.push_back("+50 USB directo, sin mezclador de Android");
        break;
    case Route::AndroidMixerBitPerfect:
        r.score += 40; r.notes.push_back("+40 bit-perfect del mezclador de Android 14+");
        break;
    case Route::AndroidMixer:
        r.score += 15; r.notes.push_back("+15 salida normal: Android puede remuestrear");
        break;
    case Route::None:
        r.notes.push_back("0 sin ruta de salida");
        break;
    }
    if (exactRate) { r.score += 20; r.notes.push_back("+20 frecuencia exacta, sin remuestreo"); }
    else r.notes.push_back("0 frecuencia no exacta: revisa el formato de la canción");
    if (exactBits) { r.score += 15; r.notes.push_back("+15 bits exactos del archivo"); }
    else r.notes.push_back("0 bits no exactos: el DAC no acepta ese formato");
    if (dspBypassed) { r.score += 10; r.notes.push_back("+10 EQ/crossfade/normalización en bypass"); }
    else r.notes.push_back("0 DSP activo: apaga EQ y crossfade para señal intacta");
    if (hardwareVolume) { r.score += 5; r.notes.push_back("+5 volumen por hardware en el DAC"); }
    else r.notes.push_back("0 volumen por software: usa el volumen del DAC si lo tiene");
    if (r.score > 100) r.score = 100;
    return r;
}

}  // namespace redrex_usb
