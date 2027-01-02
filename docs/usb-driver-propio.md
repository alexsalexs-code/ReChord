# Controlador USB propio — rama de prueba reversible

Rama `usb-driver-propio`. No toca `main` ni la release oficial.

## Reversibilidad
- Esta compilación Preview usa `com.rechord.preview.usbtest`, distinto de la
  Preview normal `com.rechord.preview`: se instala al lado, sin reemplazarla.
- Desinstalar "RedRex USB Test" deja la Preview normal intacta.
- Interruptor de prueba apagado por defecto; apagado = comportamiento actual.
- Sin migraciones ni cambios de datos. Borrar la rama revierte todo.

## Qué probar sin DAC físico
Abre el icono **RedRex USB Sim**: enciende el interruptor y simula conectar
el DAC, canciones 24/96 y 16/44.1, pausa larga, desconexión y formato
incompatible. Todo está etiquetado como simulación; el sonido real sigue
por la ruta normal.

## Pendiente
- Vendorizar libusb oficial (LGPL, enlace dinámico) y conectar la E/S USB
  real; hoy el nativo `redrex_usb` solo prueba parser UAC2 + política de ruta.
- Probar con un DAC/audífonos USB-C reales.
- La dependencia `usbdac` existente sigue como estaba en esta rama; si la
  caché de CI no la tiene, la compilación puede fallar por su descarga 404.
