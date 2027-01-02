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
 * There is no physical DAC involved: every state shown is simulated and
 * labeled as such. Real USB I/O (libusb) is not vendored yet.
 */
class UsbSimActivity : Activity() {

    private external fun nativeStatus(): String

    private lateinit var log: TextView
    private var simulatedDacConnected = false
    private var currentRate = 0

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

        val nativeText = try {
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

    private fun append(line: String) {
        log.text = (log.text.toString() + "\n• " + line).trim()
    }
}
