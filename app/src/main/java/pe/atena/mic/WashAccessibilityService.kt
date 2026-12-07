
package pe.atena.mic

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.lang.ref.WeakReference
import java.text.Normalizer
import java.util.Locale

/**
 * JARVIS -> ChatGPT -> Atena -> llamada.
 *
 * Modo seguro:
 * Detiene el servicio de reconocimiento de JARVIS
 * antes de entregar el micrófono a ChatGPT.
 *
 * Después de llamar, la reactivación es manual.
 */
class WashAccessibilityService : AccessibilityService() {

    companion object {
        private const val CHATGPT = "com.openai.chatgpt"

        private var current =
            WeakReference<WashAccessibilityService>(null)

        fun requestOpenSdAndVoice(): Boolean {
            val service = current.get() ?: return false

            service.handler.post {
                service.beginNavigation()
            }

            return true
        }
    }

    private enum class Phase {
        FIND_ATENA,
        COUNTDOWN,
        VERIFY_CALL
    }

    private val handler = Handler(Looper.getMainLooper())

    private val audio by lazy {
        getSystemService(AudioManager::class.java)
    }

    private val prefs by lazy {
        getSharedPreferences("atena", MODE_PRIVATE)
    }

    private var navigating = false
    private var phase = Phase.FIND_ATENA
    private var navigationId = 0

    private var startedAt = 0L
    private var lastScanAt = 0L
    private var lastTabAt = 0L
    private var tabAttempts = 0
    private var callPressedAt = 0L
    private var lastMicStopRequestAt = 0L

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsFailed = false

    private var player: MediaPlayer? = null
    private var expectedUtterance: String? = null

    private val scan = Runnable {
        scanScreen()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        current = WeakReference(this)

        initializeSpeech()

        report(
            "Accesibilidad lista: modo seguro " +
                "de micrófono para Atena."
        )
    }

    private fun report(message: String) {
        prefs.edit()
            .putString("last_status", "• $message")
            .apply()

        sendBroadcast(
            Intent(WashListenerService.ACTION_STATUS).apply {
                setPackage(packageName)
                putExtra(
                    WashListenerService.EXTRA_MESSAGE,
                    message
                )
            }
        )
    }

    /**
     * Detiene el servicio que usa SpeechRecognizer
     * y AudioRecord. No solo pausa su reconocimiento.
     */
    private fun stopJarvisMicrophone(): Boolean {
        val now = SystemClock.elapsedRealtime()

        if (now - lastMicStopRequestAt < 1000L) {
            return true
        }

        return try {
            startService(
                Intent(
                    this,
                    WashListenerService::class.java
                ).apply {
                    action = WashListenerService.ACTION_STOP
                }
            )

            lastMicStopRequestAt = now
            true

        } catch (ex: Exception) {
            report(
                "Error deteniendo micrófono JARVIS: " +
                    "${ex.message}"
            )
            false
        }
    }

    private fun beginNavigation() {
        handler.removeCallbacks(scan)
        navigating = false

        // Es obligatorio liberar primero JARVIS.
        if (!stopJarvisMicrophone()) {
            return
        }

        navigationId++

        navigating = true
        phase = Phase.FIND_ATENA

        startedAt = SystemClock.elapsedRealtime()
        lastTabAt = 0L
        tabAttempts = 0
        callPressedAt = 0L
        expectedUtterance = null

        tts?.stop()
        releasePlayer()

        if (tts == null) {
            initializeSpeech()
        }

        if (chatRoot() == null) {
            if (!ChatOpener.open(this)) {
                finish(
                    "No se pudo abrir ChatGPT. " +
                        "JARVIS quedó detenido."
                )
                return
            }
        }

        report(
            "Micrófono JARVIS detenido. " +
                "Abriendo Atena."
        )

        schedule(900L)
    }

    private fun finish(message: String) {
        navigating = false
        handler.removeCallbacks(scan)

        report(message)

        // No reactivar automáticamente el micrófono.
    }

    private fun schedule(delay: Long) {
        handler.removeCallbacks(scan)
        handler.postDelayed(scan, delay)
    }

    private fun chatRoot(): AccessibilityNodeInfo? {
        val main = rootInActiveWindow

        if (
            main?.packageName?.toString() == CHATGPT
        ) {
            return main
        }

        return windows.firstOrNull { window ->
            window.isActive &&
                window.root?.packageName?.toString() ==
                CHATGPT
        }?.root
    }

    private fun screenRect(): Rect {
        return try {
            getSystemService(
                WindowManager::class.java
            ).maximumWindowMetrics.bounds

        } catch (_: Exception) {
            val dm = resources.displayMetrics

            Rect(
                0,
                0,
                dm.widthPixels,
                dm.heightPixels
            )
        }
    }

    private fun norm(
        value: CharSequence?
    ): String {
        return Normalizer.normalize(
            value?.toString()
                .orEmpty()
                .lowercase(Locale.ROOT)
                .trim(),
            Normalizer.Form.NFD
        )
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("\\s+"), " ")
    }

    private fun labels(
        node: AccessibilityNodeInfo
    ): List<String> {
        return listOf(
            norm(node.contentDescription),
            norm(node.text),
            norm(node.hintText)
        ).filter {
            it.isNotBlank()
        }
    }

    private fun findNode(
        root: AccessibilityNodeInfo,
        accepts: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        var count = 0

        while (
            queue.isNotEmpty() &&
            count++ < 700
        ) {
            val node = queue.removeFirst()

            if (
                node.isVisibleToUser &&
                accepts(node)
            ) {
                return node
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
        }

        return null
    }

    private fun isAtenaScreen(
        root: AccessibilityNodeInfo
    ): Boolean {
        val screen = screenRect()

        return findNode(root) { node ->
            val r = Rect().also {
                node.getBoundsInScreen(it)
            }

            labels(node).any { s ->
                s.contains("envia un mensaje a atena") ||
                    s.contains("mensaje a atena") ||
                    s.contains("message atena") ||
                    (
                        s == "atena" &&
                        r.centerY() < screen.height() * 0.6f
                    )
            }
        } != null
    }

    private fun tap(
        x: Float,
        y: Float
    ): Boolean {
        val path = Path().apply {
            moveTo(x, y)
        }

        val gesture = GestureDescription.Builder()
            .addStroke(
                GestureDescription.StrokeDescription(
                    path,
                    0L,
                    110L
                )
            )
            .build()

        return dispatchGesture(
            gesture,
            null,
            null
        )
    }

    private fun clickNodeOrParent(
        node: AccessibilityNodeInfo
    ): Boolean {
        var candidate: AccessibilityNodeInfo? = node

        repeat(6) {
            val n = candidate ?: return@repeat

            if (
                n.isClickable &&
                n.isEnabled &&
                n.performAction(
                    AccessibilityNodeInfo.ACTION_CLICK
                )
            ) {
                return true
            }

            candidate = n.parent
        }

        val r = Rect().also {
            node.getBoundsInScreen(it)
        }

        return !r.isEmpty &&
            node.isVisibleToUser &&
            tap(
                r.exactCenterX(),
                r.exactCenterY()
            )
    }

    private fun selectAtenaTab(
        root: AccessibilityNodeInfo,
        attempt: Int
    ): Boolean {
        val screen = screenRect()

        val match = findNode(root) { node ->
            val r = Rect().also {
                node.getBoundsInScreen(it)
            }

            r.centerX() > screen.width() * 0.35f &&
                r.centerX() < screen.width() * 0.65f &&
                r.centerY() > screen.height() * 0.78f &&
                labels(node).any {
                    it == "atena" ||
                        it == "dot" ||
                        it.contains("asistente personal")
                }
        }

        if (
            match != null &&
            clickNodeOrParent(match)
        ) {
            return true
        }

        val positions = floatArrayOf(
            0.903f,
            0.900f,
            0.894f
        )

        val y = positions[
            (attempt - 1).coerceIn(0, 2)
        ]

        return tap(
            screen.exactCenterX(),
            screen.top + screen.height() * y
        )
    }

    private fun pressCall(
        root: AccessibilityNodeInfo
    ): Boolean {
        val screen = screenRect()

        val match = findNode(root) { node ->
            val r = Rect().also {
                node.getBoundsInScreen(it)
            }

            r.centerX() > screen.width() * 0.70f &&
                r.centerY() < screen.height() * 0.22f &&
                labels(node).any { s ->
                    s in setOf(
                        "call",
                        "phone",
                        "llamar",
                        "telefono",
                        "llamada"
                    ) ||
                        s.contains("llamar a atena") ||
                        s.contains("start call") ||
                        s.contains("iniciar llamada") ||
                        s.contains("voice call")
                }
        }

        if (
            match != null &&
            clickNodeOrParent(match)
        ) {
            return true
        }

        return tap(
            screen.left + screen.width() * 0.90f,
            screen.top + screen.height() * 0.082f
        )
    }

    private fun hasCallControl(
        root: AccessibilityNodeInfo
    ): Boolean {
        return findNode(root) { node ->
            labels(node).any { s ->
                listOf(
                    "colgar",
                    "finalizar llamada",
                    "terminar llamada",
                    "end call",
                    "hang up",
                    "leave call",
                    "mute microphone",
                    "silenciar microfono"
                ).any {
                    s.contains(it)
                }
            }
        } != null
    }

    private fun scanScreen() {
        if (!navigating) return

        val now = SystemClock.elapsedRealtime()
        lastScanAt = now

        if (now - startedAt > 35000L) {
            finish(
                "Tiempo agotado. JARVIS permanece " +
                    "detenido para proteger la llamada."
            )
            return
        }

        val root = chatRoot()

        if (root == null) {
            schedule(650L)
            return
        }

        when (phase) {

            Phase.FIND_ATENA -> {
                if (isAtenaScreen(root)) {
                    phase = Phase.COUNTDOWN

                    report(
                        "Atena confirmada. " +
                            "Preparando contador Bluetooth."
                    )

                    schedule(350L)

                } else if (
                    tabAttempts < 3 &&
                    (
                        lastTabAt == 0L ||
                        now - lastTabAt > 2000L
                    )
                ) {
                    tabAttempts++
                    lastTabAt = now

                    report(
                        "Pulsando Atena, intento " +
                            "$tabAttempts de 3."
                    )

                    selectAtenaTab(
                        root,
                        tabAttempts
                    )

                    schedule(1200L)

                } else if (
                    tabAttempts == 3 &&
                    now - lastTabAt > 2500L
                ) {
                    finish(
                        "No pude abrir Atena. " +
                            "Micrófono JARVIS detenido."
                    )
                } else {
                    schedule(450L)
                }
            }

            Phase.COUNTDOWN -> {
                if (!isAtenaScreen(root)) {
                    finish(
                        "Atena dejó de estar visible."
                    )

                } else if (ttsFailed) {
                    finish(
                        "TTS no disponible."
                    )

                } else if (!ttsReady) {
                    schedule(350L)

                } else if (expectedUtterance == null) {
                    synthNumber(1)
                }
            }

            Phase.VERIFY_CALL -> {
                if (hasCallControl(root)) {
                    finish(
                        "Llamada de Atena detectada. " +
                            "JARVIS permanece detenido."
                    )

                } else if (
                    !isAtenaScreen(root) &&
                    now - callPressedAt >= 1500L
                ) {
                    finish(
                        "La pantalla cambió tras pulsar " +
                            "llamada. JARVIS sigue detenido."
                    )

                } else if (
                    now - callPressedAt >= 10000L
                ) {
                    finish(
                        "No se confirmó la llamada. " +
                            "JARVIS sigue detenido."
                    )

                } else {
                    schedule(700L)
                }
            }
        }
    }

    private fun initializeSpeech() {
        if (tts != null) return

        ttsReady = false
        ttsFailed = false

        tts = TextToSpeech(applicationContext) { code ->
            handler.post {
                val engine = tts ?: return@post

                if (code != TextToSpeech.SUCCESS) {
                    ttsFailed = true
                    report("No se pudo inicializar TTS.")
                    return@post
                }

                val language = engine.setLanguage(
                    Locale("es", "PE")
                )

                if (
                    language ==
                    TextToSpeech.LANG_MISSING_DATA ||
                    language ==
                    TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    engine.setLanguage(Locale("es"))
                }

                engine.setSpeechRate(0.85f)

                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(
                            AudioAttributes.USAGE_MEDIA
                        )
                        .setContentType(
                            AudioAttributes.CONTENT_TYPE_SPEECH
                        )
                        .build()
                )

                engine.setOnUtteranceProgressListener(
                    object : UtteranceProgressListener() {

                        override fun onStart(
                            utteranceId: String?
                        ) {}

                        override fun onDone(
                            utteranceId: String?
                        ) {
                            if (utteranceId != null) {
                                handler.post {
                                    playSpeech(utteranceId)
                                }
                            }
                        }

                        @Deprecated("Legacy callback")
                        override fun onError(
                            utteranceId: String?
                        ) {
                            handler.post {
                                if (
                                    navigating &&
                                    utteranceId ==
                                    expectedUtterance
                                ) {
                                    finish(
                                        "Error preparando audio JARVIS."
                                    )
                                }
                            }
                        }
                    }
                )

                ttsReady = true

                if (navigating) {
                    schedule(200L)
                }
            }
        }
    }

    private fun synthNumber(number: Int) {
        val id = "atena_${navigationId}_$number"
        expectedUtterance = id

        val text = when (number) {
            1 -> "Uno"
            2 -> "Dos"
            else -> "Tres"
        }

        val result = tts?.synthesizeToFile(
            text,
            Bundle(),
            File(cacheDir, "$id.wav"),
            id
        )

        if (result != TextToSpeech.SUCCESS) {
            finish("No se pudo decir $text.")
        } else {
            report(
                "Preparando $text por audio multimedia."
            )
        }
    }

    private fun bluetoothOutput(): AudioDeviceInfo? {
        return try {
            val outputs = audio.getDevices(
                AudioManager.GET_DEVICES_OUTPUTS
            )

            listOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            ).firstNotNullOfOrNull { type ->
                outputs.firstOrNull {
                    it.type == type
                }
            }

        } catch (_: Exception) {
            null
        }
    }

    private fun playSpeech(id: String) {
        if (
            !navigating ||
            id != expectedUtterance
        ) return

        val file = File(cacheDir, "$id.wav")

        if (
            !file.exists() ||
            file.length() == 0L
        ) {
            finish(
                "No se generó el aviso de voz."
            )
            return
        }

        releasePlayer()

        val mp = MediaPlayer()
        player = mp

        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(
                        AudioAttributes.USAGE_MEDIA
                    )
                    .setContentType(
                        AudioAttributes.CONTENT_TYPE_SPEECH
                    )
                    .build()
            )

            mp.setDataSource(file.absolutePath)

            val bt = bluetoothOutput()

            if (
                bt != null &&
                !mp.setPreferredDevice(bt)
            ) {
                releasePlayer()

                finish(
                    "No se pudo usar Bluetooth."
                )
                return
            }

            mp.setOnErrorListener { _, _, _ ->
                releasePlayer()

                finish(
                    "Falló la reproducción del contador."
                )
                true
            }

            mp.setOnCompletionListener {
                releasePlayer()

                try {
                    file.delete()
                } catch (_: Exception) {}

                numberCompleted(id)
            }

            mp.setOnPreparedListener {
                it.start()
            }

            mp.prepareAsync()

        } catch (ex: Exception) {
            releasePlayer()

            finish(
                "Error de audio: ${ex.message}"
            )
        }
    }

    private fun numberCompleted(id: String) {
        if (
            !navigating ||
            id != expectedUtterance
        ) return

        when (
            id.substringAfterLast('_').toIntOrNull()
        ) {
            1 -> synthNumber(2)

            2 -> synthNumber(3)

            3 -> {
                expectedUtterance = null

                val root = chatRoot()

                if (
                    root == null ||
                    !isAtenaScreen(root)
                ) {
                    finish(
                        "Terminó Tres, pero Atena " +
                            "no está visible."
                    )
                    return
                }

                if (!pressCall(root)) {
                    finish(
                        "No se pudo pulsar llamada."
                    )
                    return
                }

                callPressedAt =
                    SystemClock.elapsedRealtime()

                phase = Phase.VERIFY_CALL

                report(
                    "Llamada solicitada. JARVIS " +
                        "no ocupa el micrófono."
                )

                schedule(1200L)
            }
        }
    }

    private fun releasePlayer() {
        val old = player
        player = null

        try {
            old?.release()
        } catch (_: Exception) {}
    }

    override fun onAccessibilityEvent(
        event: AccessibilityEvent?
    ) {
        val type =
            event?.eventType ?: return

        if (
            type !=
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type !=
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            type !=
            AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) return

        if (
            event.packageName?.toString() != CHATGPT
        ) return

        /*
         * Protección adicional:
         * Si ChatGPT se abrió manualmente,
         * impedir que JARVIS siga escuchando.
         */
        if (
            prefs.getBoolean(
                "wash_should_listen",
                false
            )
        ) {
            stopJarvisMicrophone()
        }

        if (
            navigating &&
            SystemClock.elapsedRealtime() -
                lastScanAt > 250L
        ) {
            schedule(350L)
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacks(scan)

        tts?.stop()
        tts?.shutdown()
        tts = null

        releasePlayer()

        if (current.get() === this) {
            current.clear()
        }

        super.onDestroy()
    }
}
