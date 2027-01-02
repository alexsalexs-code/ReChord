# Controlador USB propio — rama de prueba reversible

Rama `usb-driver-propio`. No toca `main` ni la release oficial.

## Reversibilidad
- Esta compilación Preview usa `com.rechord.preview.usbtest`, distinto de la
  Preview normal `com.rechord.preview`: se instala al lado, sin reemplazarla.
- Desinstalar "RedRex USB Test" deja la Preview normal intacta.
- Interruptor de prueba apagado por defecto; apagado = comportamiento actual.
- Sin migraciones ni cambios de datos. Borrar la rama revierte todo.
- No se tocó el reproductor ni los efectos aprobados en la Preview #17.

## Qué incluye esta build (Preview #22+)
- **libusb 1.0.29 oficial vendorizado** en
  `app/src/main/cpp/redrex_usb/libusb/` (SHA-256 del tarball verificado:
  `5977fc950f8d1395ccea9bd48c06b3f808fd3c2c961b44b0c2e6e29fc3a70a85`).
  LGPL-2.1-or-later, compilado como `libusb-1.0.so` separado y enlazado
  dinámicamente; licencia en `libusb/COPYING`.
- **Controlador real conectado**: detección de DAC USB y permiso con
  `UsbManager`, apertura con `libusb_wrap_sys_device` sobre el fd de
  Android, parser UAC2 propio, selección de formato sin bajar calidad en
  silencio, reloj del DAC, pipeline isócrono (8 transferencias × 8
  paquetes) con hilo de eventos libusb dedicado, volumen por hardware
  (Feature Unit UAC2) y la política de ruta/cascada ya probada en
  simulación (USB directo → mixer bit-perfect Android → salida normal;
  desconexión = pausa, nunca bocina).
- Pantalla **RedRex USB Sim** con la simulación completa de la #21 más una
  sección de DAC real: detectar, abrir + tono de prueba 16/44.1,
  estadísticas y detener/cerrar.

## Qué excluye / qué no está validado
- **Sin DAC físico no hay validación de audio real**: ritmo isócrono,
  quirks por fabricante y volumen por hardware quedan por probar con un
  DAC o audífonos/adaptador USB-C reales.
- El controlador aún no alimenta la reproducción normal de RedRex; vive en
  la pantalla de prueba con el interruptor apagado por defecto.
- Solo UAC2 por ahora (sin UAC1/UAC3 ni DSD nativo).
- La dependencia `usbdac` existente sigue declarada en esta rama como en
  `main`: la Preview #21 compiló, probablemente reutilizando la caché de
  Gradle de CI. Si esa caché se pierde, la compilación puede fallar al
  descargar `usbdac-0.2.6.aar` (HTTP 404) antes de compilar. Quitarla de
  verdad exige retirar también el código que usa su API (~6 archivos
  Kotlin), paso que corresponde al merge a `main` con la auditoría, no a
  esta build de prueba.

## Qué probar sin DAC físico
1. Instalar al lado de la Preview normal: no debe reemplazarla ni pedir
   desinstalar nada.
2. Abrir RedRex normal: reproducción, listas y descargas como siempre.
3. Abrir **RedRex USB Sim**: interruptor apagado por defecto; la
   simulación completa sigue pasando (conectar DAC falso, 24/96, cambio
   44.1, pausa larga, desconexión, formato incompatible).
4. Botón **Detectar DAC real conectado** sin nada conectado: debe decir
   que no se encontró ningún dispositivo de audio USB y que la salida
   sigue normal. Nada de cierres.
5. Con audífonos/adaptador USB-C o DAC: detectar → abrir + tono de prueba;
   debería sonar un tono suave de 3 s y las estadísticas mostrar frames
   sin errores crecientes.

## Pendiente para pasar a main
- Probar esta Preview y, si funciona, el sí explícito de Alex para merge.
- Retirar `usbdac` (dependencia + código que usa su API) al integrar el
  controlador propio en la ruta de reproducción, o mantenerlo tras la
  cascada si la auditoría lo recomienda.
- Decisión de `applicationId` de producción antes de la primera release.
- Atribuir libusb (LGPL) en la pantalla de licencias.
- Auditoría total de `main` en curso en paralelo.
