#pragma once
// Política de ruta de salida USB, inspirada en las prevenciones observadas
// en reproductores con USB directo (p. ej. Cloud): respaldo en cascada,
// no soltar el DAC en pausa, reconfigurar sin reconectar, desconexión
// segura y señal intacta. Lógica pura, probada en host y en simulación.
#include <cstdint>
#include <string>

namespace redrex_usb {

enum class Route { None, UsbDirect, AndroidMixerBitPerfect, AndroidMixer };
enum class Event {
    DacConnected, PermissionGranted, PermissionDenied, DacDisconnected,
    DirectFailed, MixerBitPerfectUnavailable, SongFormatChanged,
    LongPause, Resume, UserTurnedOff, AppClosed
};

struct PolicyState {
    Route route = Route::None;
    bool dacClaimed = false;       // interfaz reclamada, no soltar en pausa
    bool permissionAsked = false;
    bool formatBlocked = false;    // formato incompatible: no reintentar en bucle
    bool playbackPaused = false;
    uint32_t currentRate = 0;
    std::string label;             // lo que se muestra en pantalla, sin humo
};

class RoutePolicy {
public:
    PolicyState on(Event e, uint32_t newRate = 0) {
        switch (e) {
        case Event::DacConnected:
            s_.permissionAsked = true;
            s_.label = "Esperando permiso USB";
            break;
        case Event::PermissionGranted:
            s_.dacClaimed = true;
            s_.route = Route::UsbDirect;
            s_.playbackPaused = false;
            s_.label = "Activo (USB directo)";
            break;
        case Event::PermissionDenied:
            // Sin permiso no hay directo; cascada al mezclador, sin insistir.
            s_.dacClaimed = false;
            s_.route = Route::AndroidMixer;
            s_.label = "Salida normal por el mezclador (sin permiso USB)";
            break;
        case Event::DirectFailed:
            // Cascada: primero bit-perfect de Android 14+, luego mezclador.
            if (s_.route == Route::UsbDirect) {
                s_.route = Route::AndroidMixerBitPerfect;
                s_.label = "Activo (mixer bit-perfect de Android)";
            } else {
                s_.route = Route::AndroidMixer;
                s_.label = "Salida normal por el mezclador";
            }
            break;
        case Event::MixerBitPerfectUnavailable:
            s_.route = Route::AndroidMixer;
            s_.label = "Android no ofrece mixer bit-perfect para este DAC; "
                       "salida normal por el mezclador";
            break;
        case Event::SongFormatChanged:
            // Reconfigurar el reloj sin soltar el DAC ni pedir permiso.
            if (s_.dacClaimed && !s_.formatBlocked) {
                s_.currentRate = newRate;
                s_.label = "Ruta USB directo reconfigurada sin soltar el DAC";
            }
            break;
        case Event::LongPause:
            // Mantener la conexión: nada de soltar ni re-pedir permiso.
            s_.playbackPaused = true;
            s_.label = "En pausa: bit-perfect activo, conexión retenida";
            break;
        case Event::Resume:
            s_.playbackPaused = false;
            if (s_.dacClaimed) {
                s_.route = Route::UsbDirect;
                s_.label = "Activo (USB directo)";
            }
            break;
        case Event::DacDisconnected:
            // Pausar: nunca que salga de golpe por la bocina del teléfono.
            s_.dacClaimed = false;
            s_.formatBlocked = false;
            s_.route = Route::None;
            s_.playbackPaused = true;
            s_.label = "DAC desconectado: reproducción en pausa";
            break;
        case Event::UserTurnedOff:
        case Event::AppClosed:
            s_.dacClaimed = false;
            s_.route = Route::AndroidMixer;
            s_.label = "USB directo apagado: salida normal por el mezclador";
            break;
        }
        return s_;
    }

    // Formato incompatible: se bloquea el reintento hasta desconectar.
    void blockFormat() { s_.formatBlocked = true; }
    bool formatBlocked() const { return s_.formatBlocked; }
    const PolicyState& state() const { return s_; }

    // Con USB directo la señal va intacta: EQ, crossfade y normalización
    // se desactivan solos; el volumen se mueve en el DAC.
    bool dspBypassed() const { return s_.route == Route::UsbDirect; }

private:
    PolicyState s_;
};

}  // namespace redrex_usb
