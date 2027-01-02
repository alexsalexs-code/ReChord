# libusb vendorizado en RedRex

- Versión: **libusb 1.0.29**, release oficial de
  https://github.com/libusb/libusb/releases/download/v1.0.29/libusb-1.0.29.tar.bz2
- SHA-256 del tarball verificado antes de vendorizar:
  `5977fc950f8d1395ccea9bd48c06b3f808fd3c2c961b44b0c2e6e29fc3a70a85`
- Solo se vendorizó el subconjunto que compila en Android (backend Linux
  usbfs + netlink + eventos/hilos POSIX) y el `android/config.h` oficial,
  sin modificar las fuentes.
- Licencia: **LGPL-2.1-or-later**, texto completo en `COPYING` junto a
  este archivo. Se compila como librería compartida separada
  `libusb-1.0.so` y `libredrex_usb.so` la enlaza dinámicamente, para que
  pueda reemplazarse en una copia reconstruida de RedRex (GPL-3.0, código
  fuente público).
- Al pasar a `main`/release oficial hay que atribuir libusb en la
  pantalla de licencias de la app.
