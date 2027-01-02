package com.music.bitchord.usbtest

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/**
 * Simulation screen for the own USB DAC driver (branch usb-driver-propio).
 *
 * Reversible by design: this build installs as com.rechord.preview.usbtest,
 * beside the regular Preview (com.rechord.preview). The switch is OFF by
 * default and nothing here touches playback, lists or downloads. With the
 * switch off the app behaves exactly as before. Uninstalling this test app
 * leaves the regular Preview untouched.
 *
 * The simulation buttons need no physical DAC and every simulated state
 * is labeled as such. Below them, the real-DAC section uses the vendored
 * libusb driver: detect a USB audio device, request permission, open it
 * and stream a short test tone. Without a DAC attached it only reports
 * that none was found; playback keeps the normal route either way.
 */
class UsbSimActivity : Activity() {

    private external fun nativeStatus(): String

    private lateinit var log: TextView
    private var simulatedDacConnected = false
    private var currentRate = 0
    private val dacController by lazy { UsbDacController(this) }
    @Volatile private var toneThread: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("usbtest", Context.MODE_PRIVATE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        root.addView(TextView(this).apply {
            text = "RedRex USB Sim\nSIMULACIÓN — sin DAC real conectado"
            textSize = 20f
        })

        val switch = Switch(this).apply {
            text = "Controlador USB propio (prueba)"
            isChecked = prefs.getBoolean("enabled", false) // off by default
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("enabled", checked).apply()
                if (checked) {
                    append("Interruptor ENCENDIDO. En espera de DAC: " +
                        "salida normal por el mezclador (sin fingir USB directo).")
                } else {
                    simulatedDacConnected = false
                    toneThread?.interrupt(); toneThread = null
                    dacController.stop(); dacController.close()
                    append("Interruptor APAGADO. Comportamiento normal de RedRex.")
                }
            }
        }
        root.addView(switch)

        log = TextView(this).apply { textSize = 15f }
        fun button(label: String, action: () -> Unit) {
            root.addView(Button(this).apply {
                text = label
                setOnClickListener {
                    if (!switch.isChecked) {
                        append("Primero enciende el interruptor de prueba.")
                    } else action()
                }
            })
        }

        button("Simular conectar DAC + dar permiso") {
            simulatedDacConnected = true
            append("DAC falso detectado (UAC2, 24/16 bits). " +
                "Ruta: Activo (USB directo) — SIMULADO. " +
                "EQ/crossfade/normalización en bypass, volumen en el DAC.")
        }
        button("Simular canción 24 bits / 96 kHz") {
            if (!simulatedDacConnected) append("Sin DAC simulado: salida normal.")
            else { currentRate = 96000
                append("Formato elegido: 24 bits, reloj a 96000 Hz exactos, " +
                    "sin remuestreo. Muestras intactas (bit-perfect simulado).") }
        }
        button("Simular canción 16 bits / 44.1 kHz") {
            if (!simulatedDacConnected) append("Sin DAC simulado: salida normal.")
            else { currentRate = 44100
                append("Cambio de frecuencia a 44100 Hz sin soltar el DAC " +
                    "ni pedir permiso otra vez.") }
        }
        button("Simular pausa larga y reanudar") {
            append("En pausa: conexión retenida. Al reanudar sigue directo " +
                "sin pedir permiso USB otra vez.")
        }
        button("Simular desconectar DAC") {
            simulatedDacConnected = false
            append("DAC desconectado: reproducción en pausa, " +
                "NO sale por la bocina del teléfono.")
        }
        button("Simular formato incompatible (32 bits)") {
            append("DAC de 24 bits: se rechaza el modo directo en vez de " +
                "bajar calidad en silencio. Cascada: mixer bit-perfect " +
                "de Android, luego salida normal.")
        }

        root.addView(TextView(this).apply {
            text = "\nDAC real (libusb): conecta audífonos/adaptador USB-C o un DAC"
            textSize = 16f
        })
        button("Detectar DAC real conectado") {
            val dev = dacController.findDac()
            if (dev == null) {
                append("Sin DAC real: no se encontró ningún dispositivo de " +
                    "audio USB. La salida sigue normal (Bluetooth/bocina).")
            } else {
                append("DAC real detectado: ${dev.productName ?: dev.deviceName} " +
                    "(VID ${dev.vendorId}, PID ${dev.productId}). " +
                    if (dacController.hasPermission(dev)) "Ya tiene permiso."
                    else "Aún sin permiso: usa el botón de abrir.")
            }
        }
        button("Abrir DAC real y tono de prueba 16/44.1") {
            val dev = dacController.findDac()
            if (dev == null) {
                append("Sin DAC real conectado: nada que abrir. " +
                    "Conecta uno por USB-C y reintenta.")
            } else {
                dacController.requestPermission(dev) { granted ->
                    if (!granted) {
                        append("Permiso USB denegado: salida normal, sin bucle.")
                    } else {
                        val openError = dacController.open(dev)
                        if (openError != null) {
                            append("No se pudo abrir el DAC real: $openError. " +
                                "Cascada a salida normal.")
                        } else {
                            val startError = dacController.start(
                                PcmFormat(sampleRate = 44100, bits = 16, channels = 2))
                            if (startError != null) {
                                append("DAC abierto pero no arrancó 16/44.1: " +
                                    "$startError. Cascada a salida normal.")
                                dacController.close()
                            } else {
                                append("DAC real abierto, USB directo 16 bits / " +
                                    "44.1 kHz. Enviando tono de prueba suave…")
                                playTestTone()
                            }
                        }
                    }
                }
            }
        }
        button("Estadísticas del DAC real") {
            val st = dacController.stats()
            append("DAC real: frames=${st.framesWritten}, " +
                "underruns=${st.underruns}, errores=${st.transferErrors}, " +
                "streaming=${st.streaming}.")
        }
        button("Detener y cerrar DAC real") {
            toneThread?.interrupt(); toneThread = null
            dacController.stop(); dacController.close()
            append("DAC real detenido y cerrado. Salida normal.")
        }

        val nativeText = try {
            System.loadLibrary("usb-1.0")
            System.loadLibrary("redrex_usb")
            nativeStatus()
        } catch (e: Throwable) {
            "Nativo redrex_usb no cargó: ${e.message}"
        }
        root.addView(TextView(this).apply { text = nativeText; textSize = 13f })
        root.addView(log)

        setContentView(ScrollView(this).apply {
            addView(root, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        })
        append("Estado inicial: interruptor " +
            if (switch.isChecked) "encendido" else "apagado (por defecto)" +
            ". Esta app de prueba se desinstala sin afectar tu Preview normal.")
    }

    /** 3 s of a quiet 440 Hz sine, 16-bit stereo 44.1 kHz, to the DAC. */
    private fun playTestTone() {
        toneThread?.interrupt()
        toneThread = Thread {
            val rate = 44100
            val chunkFrames = 1024
            val chunk = ByteArray(chunkFrames * 4)
            var phase = 0.0
            val step = 2.0 * Math.PI * 440.0 / rate
            val deadline = System.currentTimeMillis() + 3000
            try {
                while (System.currentTimeMillis() < deadline &&
                    !Thread.currentThread().isInterrupted) {
                    for (i in 0 until chunkFrames) {
                        val v = (Math.sin(phase) * 0.15 * 32767).toInt()
                        phase += step
                        chunk[i * 4] = (v and 0xFF).toByte()
                        chunk[i * 4 + 1] = ((v shr 8) and 0xFF).toByte()
                        chunk[i * 4 + 2] = chunk[i * 4]
                        chunk[i * 4 + 3] = chunk[i * 4 + 1]
                    }
                    var sent = 0
                    while (sent < chunk.size &&
                        !Thread.currentThread().isInterrupted) {
                        val n = dacController.writePcm(chunk, sent, chunk.size - sent)
                        if (n <= 0) Thread.sleep(5) else sent += n
                    }
                }
            } catch (_: InterruptedException) {
            }
            runOnUiThread {
                val st = dacController.stats()
                append("Tono terminado. frames=${st.framesWritten}, " +
                    "underruns=${st.underruns}, errores=${st.transferErrors}.")
            }
        }.apply { isDaemon = true; start() }
    }

    override fun onDestroy() {
        toneThread?.interrupt()
        dacController.close()
        super.onDestroy()
    }

    private fun append(line: String) {
        log.text = (log.text.toString() + "\n• " + line).trim()
    }
}
