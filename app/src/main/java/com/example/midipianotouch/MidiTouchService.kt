package com.example.midipianotouch

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Serviço de acessibilidade que:
 *  1) escuta o piano MIDI ligado por USB;
 *  2) a cada nota tocada, faz um toque na tela na posição calibrada para aquela nota.
 */
class MidiTouchService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: MidiTouchService? = null

        private const val PREFS = "midi_piano_touch"
        private const val KEY_MAP = "map"
        private const val TAP_MS = 20L
        private const val BATCH_DELAY_MS = 8L

        private val NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

        fun noteName(n: Int): String = NAMES[n % 12] + (n / 12 - 1)
    }

    private val handler = Handler(Looper.getMainLooper())

    private var midiManager: MidiManager? = null

    private class OpenPiano(val device: MidiDevice, val port: MidiOutputPort, val name: String)

    // id do dispositivo -> piano aberto
    private val openPianos = HashMap<Int, OpenPiano>()
    private val opening = HashSet<Int>()

    val deviceName: String?
        get() = if (openPianos.isEmpty()) null else openPianos.values.joinToString(", ") { it.name }

    // nota MIDI -> [x, y] em pixels da tela
    private val keyMap = HashMap<Int, FloatArray>()
    val mappedCount: Int get() = keyMap.size

    private val pendingTaps = ArrayList<FloatArray>()
    private var flushScheduled = false

    private var overlay: View? = null
    private var overlayText: TextView? = null
    private var pendingNote = -1

    // ---------------------------------------------------------------- ciclo de vida

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        loadMap()

        val mm = getSystemService(Context.MIDI_SERVICE) as? MidiManager ?: return
        midiManager = mm
        mm.registerDeviceCallback(deviceCallback, handler)
        @Suppress("DEPRECATION")
        for (info in mm.devices) openDevice(info)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        cleanup()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    private fun cleanup() {
        stopCalibration()
        handler.removeCallbacksAndMessages(null)
        midiManager?.unregisterDeviceCallback(deviceCallback)
        closeAllDevices()
        instance = null
    }

    // ---------------------------------------------------------------- MIDI

    private val deviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(info: MidiDeviceInfo) {
            openDevice(info)
        }

        override fun onDeviceRemoved(info: MidiDeviceInfo) {
            failed.remove(info.id)
            closeDevice(info.id)
        }
    }

    private val failed = HashMap<Int, String>()

    private fun typeName(t: Int): String = when (t) {
        MidiDeviceInfo.TYPE_USB -> "USB"
        MidiDeviceInfo.TYPE_BLUETOOTH -> "Bluetooth"
        MidiDeviceInfo.TYPE_VIRTUAL -> "virtual"
        else -> "tipo $t"
    }

    // Devolve o motivo de ignorar o dispositivo, ou null se ele deve ser usado.
    // A "Porta USB periférica Android" é um dispositivo interno do sistema, não o piano.
    private fun ignoreReason(info: MidiDeviceInfo): String? {
        if (info.outputPortCount < 1) return "sem porta de saída"
        if (info.type != MidiDeviceInfo.TYPE_USB && info.type != MidiDeviceInfo.TYPE_BLUETOOTH) {
            return "não é USB nem Bluetooth"
        }
        val props = info.properties
        val name = (props.getString(MidiDeviceInfo.PROPERTY_NAME) ?: "").lowercase()
        val maker = (props.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER) ?: "").lowercase()
        if (name.contains("peripheral") || name.contains("perif")) return "porta interna do Android"
        if (maker == "android") return "fabricante Android"
        return null
    }

    private fun isRealPiano(info: MidiDeviceInfo): Boolean = ignoreReason(info) == null

    /** Texto para a tela: todos os dispositivos MIDI que o Android mostra e o que o app fez com cada um. */
    fun diagnostics(): String {
        val mm = midiManager ?: return "(MIDI indisponível)"
        @Suppress("DEPRECATION")
        val list = mm.devices
        if (list.isEmpty()) return "Nenhum dispositivo MIDI visível para o Android."
        return list.joinToString("\n") { info ->
            val p = info.properties
            val name = p.getString(MidiDeviceInfo.PROPERTY_NAME) ?: "?"
            val maker = p.getString(MidiDeviceInfo.PROPERTY_MANUFACTURER) ?: "?"
            val status = when {
                openPianos.containsKey(info.id) -> "ABERTO"
                opening.contains(info.id) -> "abrindo..."
                failed.containsKey(info.id) -> "FALHOU: ${failed[info.id]}"
                else -> ignoreReason(info)?.let { "ignorado ($it)" } ?: "aguardando"
            }
            "• $name [$maker] ${typeName(info.type)}, saídas ${info.outputPortCount}, " +
                "entradas ${info.inputPortCount}: $status"
        }
    }

    private fun openDevice(info: MidiDeviceInfo) {
        if (!isRealPiano(info)) return
        if (openPianos.containsKey(info.id) || !opening.add(info.id)) return
        midiManager?.openDevice(
            info,
            MidiManager.OnDeviceOpenedListener { dev -> onDeviceOpened(info, dev) },
            handler
        )
    }

    private fun onDeviceOpened(info: MidiDeviceInfo, dev: MidiDevice?) {
        opening.remove(info.id)
        if (dev == null) {
            failed[info.id] = "o Android não abriu o dispositivo"
            return
        }
        val p = dev.openOutputPort(0)
        if (p == null) {
            failed[info.id] = "porta de saída 0 indisponível"
            dev.close()
            return
        }
        p.connect(receiver)
        val name = info.properties.getString(MidiDeviceInfo.PROPERTY_NAME) ?: "Dispositivo MIDI"
        openPianos[info.id] = OpenPiano(dev, p, name)
    }

    private fun closeDevice(id: Int) {
        val o = openPianos.remove(id) ?: return
        try {
            o.port.disconnect(receiver)
            o.port.close()
            o.device.close()
        } catch (_: Exception) {
        }
    }

    private fun closeAllDevices() {
        for (id in openPianos.keys.toList()) closeDevice(id)
    }

    private val receiver = object : MidiReceiver() {
        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            val end = offset + count
            var i = offset
            val notes = ArrayList<Int>()
            while (i < end) {
                val status = msg[i].toInt() and 0xFF
                when (status and 0xF0) {
                    0x90 -> {
                        if (i + 2 < end) {
                            val velocity = msg[i + 2].toInt() and 0xFF
                            if (velocity > 0) notes.add(msg[i + 1].toInt() and 0x7F)
                        }
                        i += 3
                    }
                    0x80, 0xA0, 0xB0, 0xE0 -> i += 3
                    0xC0, 0xD0 -> i += 2
                    else -> i += 1
                }
            }
            if (notes.isNotEmpty()) {
                handler.post { notes.forEach { onNoteOn(it) } }
            }
        }
    }

    // ---------------------------------------------------------------- notas -> toques

    private fun onNoteOn(note: Int) {
        if (overlay != null) {
            pendingNote = note
            updateOverlayText()
        } else {
            val p = keyMap[note] ?: return
            pendingTaps.add(p)
            if (!flushScheduled) {
                flushScheduled = true
                handler.postDelayed(flushTaps, BATCH_DELAY_MS)
            }
        }
    }

    // Junta notas que chegam quase juntas (acordes) em um único gesto.
    private val flushTaps = Runnable {
        flushScheduled = false
        if (pendingTaps.isEmpty()) return@Runnable
        val builder = GestureDescription.Builder()
        for (p in pendingTaps.take(GestureDescription.getMaxStrokeCount())) {
            val path = Path().apply { moveTo(p[0], p[1]) }
            builder.addStroke(GestureDescription.StrokeDescription(path, 0, TAP_MS))
        }
        pendingTaps.clear()
        dispatchGesture(builder.build(), null, null)
    }

    // ---------------------------------------------------------------- calibração

    /** Começa a calibração depois de [seconds] segundos, para dar tempo de abrir o jogo. */
    fun startCalibrationDelayed(seconds: Int) {
        handler.postDelayed({ showOverlay() }, seconds * 1000L)
    }

    fun clearMap() {
        keyMap.clear()
        saveMap()
    }

    private fun showOverlay() {
        if (overlay != null) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val root = FrameLayout(this)
        root.setBackgroundColor(0x55000000)
        root.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_DOWN) onCalibrationTouch(ev.rawX, ev.rawY)
            true
        }

        val text = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(32, 32, 32, 32)
            setBackgroundColor(0xCC000000.toInt())
            setOnTouchListener { _, _ -> true }
        }
        root.addView(
            text,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )

        val done = Button(this).apply {
            this.text = "Concluir"
            setOnClickListener { stopCalibration() }
        }
        root.addView(
            done,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            )
        )

        val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        wm.addView(root, lp)
        overlay = root
        overlayText = text
        pendingNote = -1
        updateOverlayText()
    }

    private fun stopCalibration() {
        val v = overlay ?: return
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v)
        } catch (_: Exception) {
        }
        overlay = null
        overlayText = null
        pendingNote = -1
    }

    private fun onCalibrationTouch(x: Float, y: Float) {
        if (pendingNote < 0) {
            overlayText?.text = "Primeiro toque uma tecla no PIANO.\n\nTeclas calibradas: ${keyMap.size}"
            return
        }
        keyMap[pendingNote] = floatArrayOf(x, y)
        saveMap()
        val saved = noteName(pendingNote)
        pendingNote = -1
        overlayText?.text =
            "Tecla $saved gravada!\n\nToque a próxima tecla no piano. Quando terminar, aperte Concluir.\n" +
                "Teclas calibradas: ${keyMap.size}"
    }

    private fun updateOverlayText() {
        overlayText?.text = if (pendingNote >= 0) {
            "Nota ${noteName(pendingNote)} recebida.\n\nAgora toque na TELA em cima da tecla correspondente do jogo.\n" +
                "Teclas calibradas: ${keyMap.size}"
        } else {
            "CALIBRAÇÃO\n\n1) Toque uma tecla no piano.\n2) Toque na tela em cima da mesma tecla do jogo.\n" +
                "Repita para cada tecla que quiser usar.\nTeclas calibradas: ${keyMap.size}"
        }
    }

    // ---------------------------------------------------------------- salvar / carregar

    private fun saveMap() {
        val sb = StringBuilder()
        for ((note, p) in keyMap) {
            if (sb.isNotEmpty()) sb.append(';')
            sb.append(note).append(':').append(p[0]).append(':').append(p[1])
        }
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_MAP, sb.toString()).apply()
    }

    private fun loadMap() {
        keyMap.clear()
        val raw = getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MAP, "") ?: ""
        for (entry in raw.split(';')) {
            val parts = entry.split(':')
            if (parts.size != 3) continue
            val note = parts[0].toIntOrNull() ?: continue
            val x = parts[1].toFloatOrNull() ?: continue
            val y = parts[2].toFloatOrNull() ?: continue
            keyMap[note] = floatArrayOf(x, y)
        }
    }
}
