package com.example.midipianotouch

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var devicesText: TextView

    private val refresh = object : Runnable {
        override fun run() {
            updateStatus()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        column.addView(TextView(this).apply {
            text = "MIDI Piano Touch"
            textSize = 24f
        })

        column.addView(TextView(this).apply {
            text = "1) Ative o serviço de acessibilidade.\n" +
                "2) Ligue o piano por cabo USB (OTG).\n" +
                "3) Toque em Calibrar e abra o jogo de piano do Roblox.\n" +
                "4) Grave cada tecla: toque no piano e depois na tela.\n" +
                "5) Toque Concluir e use o piano normalmente."
            textSize = 15f
            setPadding(0, pad, 0, pad)
        })

        status = TextView(this).apply {
            textSize = 16f
            setPadding(0, 0, 0, pad)
        }
        column.addView(status)

        column.addView(TextView(this).apply {
            text = "Dispositivos MIDI vistos pelo Android:"
            textSize = 14f
        })
        devicesText = TextView(this).apply {
            textSize = 13f
            setPadding(0, 0, 0, pad)
        }
        column.addView(devicesText)

        column.addView(makeButton("1. Ativar serviço de acessibilidade") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })

        column.addView(makeButton("2. Calibrar teclas (começa em 10 s)") {
            val service = MidiTouchService.instance
            if (service == null) {
                toast("Ative o serviço de acessibilidade primeiro.")
            } else {
                service.startCalibrationDelayed(10)
                toast("Abra o jogo agora. A calibração começa em 10 segundos.")
                moveTaskToBack(true)
            }
        })

        column.addView(makeButton("Limpar calibração") {
            val service = MidiTouchService.instance
            if (service == null) {
                toast("Ative o serviço de acessibilidade primeiro.")
            } else {
                service.clearMap()
                toast("Calibração apagada.")
                updateStatus()
            }
        })

        setContentView(ScrollView(this).apply { addView(column) })
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    private fun updateStatus() {
        val service = MidiTouchService.instance
        devicesText.text = service?.diagnostics() ?: "(serviço desativado)"
        status.text = if (service == null) {
            "Serviço: DESATIVADO\nPiano: -\nTeclas calibradas: -"
        } else {
            "Serviço: ativo\n" +
                "Piano: ${service.deviceName ?: "não detectado (conecte o cabo USB)"}\n" +
                "Teclas calibradas: ${service.mappedCount}"
        }
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { _: View -> onClick() }
        }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
