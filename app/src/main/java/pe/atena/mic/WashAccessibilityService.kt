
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
 * JARVIS:
 * "Vamos" -> ChatGPT -> Atena (DOT) -> llamada.
 *
 * Conserva compatibilidad con WashListenerService.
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

    private var beganAt = 0L
    private var lastAttemptAt = 0L
    private var tabAttempts = 0
    private var lastScanAt = 0L

    private var callRequestedAt = 0L
    private var chatObserved = false
    private var absentChecks = 0
    private var returnChecks = 0

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsFailed = false

    private var audioPlayer: MediaPlayer? = null
    private var expectedUtterance: String? = null

    private val scan = Runnable {
        scanScreen()
    }

    private val callMonitor = object : Runnable {

        override fun run() {
            if (
                !WashListenerService.isWaitingForChat()
            ) return

            if (
                prefs.getBoolean("auto_rearm", true)
            ) {
                inspectCall()
            }

            if (
                WashListenerService.isWaitingForChat()
            ) {
                handler.postDelayed(this, 2500L)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        current = WeakReference(this)

        initTts()

        report(
            "Accesibilidad conectada: " +
                "JARVIS puede pulsar Atena."
        )

        if (
            WashListenerService.isWaitingForChat()
        ) {
            handler.postDelayed(
                callMonitor,
                1500L
            )
        }
    }

    private fun report(message: String) {
        prefs.edit()
            .putString(
                "last_status",
                "• $message"
            )
            .apply()

        sendBroadcast(
            Intent(
                WashListenerService.ACTION_STATUS
            ).apply {
                setPackage(packageName)

                putExtra(
                    WashListenerService.EXTRA_MESSAGE,
                    message
                )
            }
        )
    }

    private fun beginNavigation() {
        handler.removeCallbacks(scan)
        handler.removeCallbacks(callMonitor)

        navigationId++

        navigating = true
        phase = Phase.FIND_ATENA

        beganAt = SystemClock.elapsedRealtime()
        lastAttemptAt = 0L
        tabAttempts = 0
        callRequestedAt = 0L

        absentChecks = 0
        returnChecks = 0
        expectedUtterance = null

        tts?.stop()
        releasePlayer()

        if (tts == null) {
            initTts()
        }

        handler.postDelayed(
            callMonitor,
            2500L
        )

        if (chatRoot() == null) {
            if (!ChatOpener.open(this)) {
                finish(
                    "Android no pudo abrir ChatGPT."
                )
                return
            }

            report(
                "ChatGPT solicitado. " +
                    "Buscando la pestaña central Atena."
            )
        } else {
            report(
                "ChatGPT visible. " +
                    "Buscando la pestaña central Atena."
            )
        }

        schedule(750L)
    }

    private fun schedule(delay: Long) {
        handler.removeCallbacks(scan)
        handler.postDelayed(scan, delay)
    }

    private fun finish(
        message: String,
        callIsActive: Boolean = false
    ) {
        navigating = false
        handler.removeCallbacks(scan)

        report(message)

        if (
            !callIsActive &&
            WashListenerService.isWaitingForChat()
        ) {
            handler.postDelayed(
                {
                    WashListenerService
                        .rearmAfterChatLeft()
                },
                1800L
            )
        }
    }

    private fun chatRoot(): AccessibilityNodeInfo? {
        val main = rootInActiveWindow

        if (
            main?.packageName?.toString() == CHATGPT
        ) {
            return main
        }

        return windows.firstOrNull {
            it.isActive &&
                it.root?.packageName?.toString() ==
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
        raw: CharSequence?
    ): String {
        return Normalizer.normalize(
            raw?.toString()
                .orEmpty()
                .lowercase(Locale.ROOT)
                .trim(),
            Normalizer.Form.NFD
        )
            .replace(
                Regex("\\p{Mn}+"),
                ""
            )
            .replace(
                Regex("\\s+"),
                " "
            )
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
        val queue =
            ArrayDeque<AccessibilityNodeInfo>()

        queue.add(root)

        var visited = 0

        while (
            queue.isNotEmpty() &&
            visited++ < 700
        ) {
            val node = queue.removeFirst()

            if (
                node.isVisibleToUser &&
                accepts(node)
            ) {
                return node
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(
                    queue::addLast
                )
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
                s.contains(
                    "envia un mensaje a atena"
                ) ||
                    s.contains(
                        "mensaje a atena"
                    ) ||
                    s.contains(
                        "message atena"
                    ) ||
                    (
                        s == "atena" &&
                        r.centerY() <
                        screen.height() * 0.6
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

        val gesture =
            GestureDescription.Builder()
                .addStroke(
                    GestureDescription.StrokeDescription(
                        path,
                        0L,
                        120L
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
        var next: AccessibilityNodeInfo? = node

        repeat(6) {
            val n = next ?: return@repeat

            if (
                n.isClickable &&
                n.isEnabled &&
                n.performAction(
                    AccessibilityNodeInfo.ACTION_CLICK
                )
            ) {
                return true
            }

            next = n.parent
        }

        val rect = Rect().also {
            node.getBoundsInScreen(it)
        }

        return !rect.isEmpty &&
            node.isVisibleToUser &&
            tap(
                rect.exactCenterX(),
                rect.exactCenterY()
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

            /*
             * SOLO el centro.
             * El icono derecho de cuatro círculos
             * no es la pestaña de Atena.
             */
            val center =
                r.centerX() in
                    (screen.width() * 0.36).toInt()..
                    (screen.width() * 0.64).toInt()

            val bottom =
                r.centerY() >
                    screen.height() * 0.78

            center &&
                bottom &&
                labels(node).any { label ->
                    label == "atena" ||
                        label == "dot" ||
                        label.contains(
                            "asistente personal"
                        ) ||
                        label.contains(
                            "personal assistant"
                        )
                }
        }

        if (
            match != null &&
            clickNodeOrParent(match)
        ) {
            report(
                "Pulsé la pestaña central " +
                    "identificada de Atena."
            )
            return true
        }

        /*
         * Posiciones tomadas como referencia
         * de tus capturas de Samsung.
         */
        val yPositions = floatArrayOf(
            0.903f,
            0.900f,
            0.894f
        )

        val yFraction = yPositions[
            (attempt - 1).coerceIn(0, 2)
        ]

        report(
            "Pulsando Atena en el centro: " +
                "intento $attempt de 3."
        )

        return tap(
            screen.left +
                screen.width() * 0.50f,
            screen.top +
                screen.height() * yFraction
        )
    }

    private fun findCallButton(
        root: AccessibilityNodeInfo
    ): AccessibilityNodeInfo? {
        val rect = screenRect()

        return findNode(root) { node ->
            val bounds = Rect().also {
                node.getBoundsInScreen(it)
            }

            val isTopRight =
                bounds.centerX() >
                    rect.width() * 0.72 &&
                    bounds.centerY() <
                    rect.height() * 0.22

            isTopRight &&
                labels(node).any { s ->
                    s in setOf(
                        "llamar",
                        "telefono",
                        "call",
                        "phone",
                        "llamada"
                    ) ||
                        s.contains(
                            "llamar a atena"
                        ) ||
                        s.contains(
                            "start call"
                        ) ||
                        s.contains(
                            "voice call"
                        ) ||
                        s.contains(
                            "iniciar llamada"
                        ) ||
                        s.contains(
                            "hablar con atena"
                        )
                }
        }
    }

    private fun pressCall(
        root: AccessibilityNodeInfo
    ): Boolean {
        val node = findCallButton(root)

        if (
            node != null &&
            clickNodeOrParent(node)
        ) {
            report(
                "Pulsé el control accesible " +
                    "de llamada de Atena."
            )
            return true
        }

        val rect = screenRect()

        report(
            "Pulsando el teléfono " +
                "superior derecho de Atena."
        )

        return tap(
            rect.left +
                rect.width() * 0.90f,
            rect.top +
                rect.height() * 0.082f
        )
    }

    private fun hasHangup(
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
                ).any { keyword ->
                    s.contains(keyword)
                }
            }
        } != null
    }

    private fun hasComposer(
        root: AccessibilityNodeInfo
    ): Boolean {
        return findNode(root) { node ->
            node.isEditable ||
                labels(node).any { s ->
                    s.contains(
                        "envia un mensaje a atena"
                    ) ||
                        s.contains(
                            "preguntar a chatgpt"
                        )
                }
        } != null
    }

    private fun scanScreen() {
        if (!navigating) return

        val now = SystemClock.elapsedRealtime()

        lastScanAt = now

        if (
            now - beganAt > 35000L
        ) {
            finish(
                "Tiempo agotado. " +
                    "No se confirmó Atena ni llamada."
            )
            return
        }

        val root = chatRoot()

        if (root == null) {
            report(
                "Esperando contenido accesible " +
                    "de ChatGPT."
            )

            schedule(850L)
            return
        }

        chatObserved = true

        when (phase) {

            Phase.FIND_ATENA -> {
                if (isAtenaScreen(root)) {
                    report(
                        "Atena confirmada. " +
                            "Preparando Uno, Dos, Tres."
                    )

                    phase = Phase.COUNTDOWN
                    schedule(450L)

                } else if (
                    tabAttempts < 3 &&
                    (
                        lastAttemptAt == 0L ||
                        now - lastAttemptAt > 2000L
                    )
                ) {
                    tabAttempts++
                    lastAttemptAt = now

                    selectAtenaTab(
                        root,
                        tabAttempts
                    )

                    schedule(1200L)

                } else if (
                    tabAttempts == 3 &&
                    now - lastAttemptAt > 2700L
                ) {
                    finish(
                        "No se abrió Atena " +
                            "después de tres intentos."
                    )
                } else {
                    schedule(650L)
                }
            }

            Phase.COUNTDOWN -> {
                if (!isAtenaScreen(root)) {
                    finish(
                        "Atena dejó de estar visible."
                    )

                } else if (ttsFailed) {
                    finish(
                        "No está disponible la voz TTS."
                    )

                } else if (!ttsReady) {
                    schedule(400L)

                } else if (
                    expectedUtterance == null
                ) {
                    synthNumber(1)
                }
            }

            Phase.VERIFY_CALL -> {
                if (hasHangup(root)) {
                    finish(
                        "La interfaz confirma " +
                            "llamada de Atena activa.",
                        true
                    )

                } else if (
                    !isAtenaScreen(root) &&
                    now - callRequestedAt > 1500L
                ) {
                    finish(
                        "Atena cambió a " +
                            "la pantalla de llamada.",
                        true
                    )

                } else if (
                    now - callRequestedAt > 9000L
                ) {
                    finish(
                        "El teléfono fue pulsado, " +
                            "pero la llamada no se abrió."
                    )

                } else {
                    schedule(750L)
                }
            }
        }
    }

    private fun initTts() {
        if (tts != null) return

        ttsReady = false
        ttsFailed = false

        tts = TextToSpeech(
            applicationContext
        ) { code ->

            handler.post {
                val engine =
                    tts ?: return@post

                if (
                    code != TextToSpeech.SUCCESS
                ) {
                    ttsFailed = true
                    report("TTS no disponible.")
                    return@post
                }

                val primary =
                    engine.setLanguage(
                        Locale("es", "PE")
                    )

                if (
                    primary ==
                    TextToSpeech.LANG_NOT_SUPPORTED ||
                    primary ==
                    TextToSpeech.LANG_MISSING_DATA
                ) {
                    engine.setLanguage(
                        Locale("es")
                    )
                }

                engine.setSpeechRate(0.85f)

                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(
                            AudioAttributes.USAGE_MEDIA
                        )
                        .setContentType(
                            AudioAttributes
                                .CONTENT_TYPE_SPEECH
                        )
                        .build()
                )

                engine.setOnUtteranceProgressListener(
                    object :
                        UtteranceProgressListener() {

                        override fun onStart(
                            utteranceId: String?
                        ) {}

                        override fun onDone(
                            utteranceId: String?
                        ) {
                            if (
                                utteranceId != null
                            ) {
                                handler.post {
                                    playSpeech(
                                        utteranceId
                                    )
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
                                        "Error sintetizando " +
                                            "el contador."
                                    )
                                }
                            }
                        }
                    }
                )

                ttsReady = true

                if (navigating) {
                    schedule(150L)
                }
            }
        }
    }

    private fun synthNumber(number: Int) {
        val id =
            "atena_${navigationId}_$number"

        expectedUtterance = id

        val word = when (number) {
            1 -> "Uno"
            2 -> "Dos"
            else -> "Tres"
        }

        val file = File(
            cacheDir,
            "$id.wav"
        )

        val result =
            tts?.synthesizeToFile(
                word,
                Bundle(),
                file,
                id
            )

        if (
            result != TextToSpeech.SUCCESS
        ) {
            finish(
                "No se pudo sintetizar $word."
            )
        } else {
            report(
                "Preparando aviso $word " +
                    "por multimedia/Bluetooth."
            )
        }
    }

    private fun bluetoothOutput():
        AudioDeviceInfo? {
        return try {
            val devices =
                audio.getDevices(
                    AudioManager.GET_DEVICES_OUTPUTS
                )

            listOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            ).firstNotNullOfOrNull { type ->
                devices.firstOrNull {
                    it.type == type
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun playSpeech(
        id: String
    ) {
        if (
            !navigating ||
            expectedUtterance != id
        ) return

        val file = File(
            cacheDir,
            "$id.wav"
        )

        if (
            !file.exists() ||
            file.length() == 0L
        ) {
            finish(
                "El audio del contador " +
                    "no se generó."
            )
            return
        }

        releasePlayer()

        val mp = MediaPlayer()
        audioPlayer = mp

        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(
                        AudioAttributes.USAGE_MEDIA
                    )
                    .setContentType(
                        AudioAttributes
                            .CONTENT_TYPE_SPEECH
                    )
                    .build()
            )

            mp.setDataSource(
                file.absolutePath
            )

            val bt = bluetoothOutput()

            if (
                bt != null &&
                !mp.setPreferredDevice(bt)
            ) {
                releasePlayer()

                finish(
                    "Android rechazó la salida " +
                        "de audio Bluetooth."
                )
                return
            }

            mp.setOnErrorListener {
                _, _, _ ->

                releasePlayer()

                finish(
                    "Falló la reproducción " +
                        "del contador."
                )

                true
            }

            mp.setOnCompletionListener {
                releasePlayer()

                try {
                    file.delete()
                } catch (_: Exception) {}

                onNumberCompleted(id)
            }

            mp.setOnPreparedListener {
                it.start()
            }

            mp.prepareAsync()

        } catch (ex: Exception) {
            releasePlayer()

            finish(
                "Error reproduciendo aviso: " +
                    "${ex.message}"
            )
        }
    }

    private fun onNumberCompleted(
        id: String
    ) {
        if (
            !navigating ||
            id != expectedUtterance
        ) return

        when (
            id.substringAfterLast('_')
                .toIntOrNull()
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
                        "Terminó Tres, pero " +
                            "Atena ya no está visible."
                    )
                    return
                }

                if (!pressCall(root)) {
                    finish(
                        "Android no aceptó " +
                            "el toque de llamada."
                    )
                    return
                }

                callRequestedAt =
                    SystemClock.elapsedRealtime()

                phase = Phase.VERIFY_CALL

                report(
                    "Teléfono de Atena pulsado; " +
                        "verificando llamada."
                )

                schedule(1200L)
            }
        }
    }

    private fun releasePlayer() {
        val mp = audioPlayer
        audioPlayer = null

        try {
            mp?.release()
        } catch (_: Exception) {}
    }

    private fun inspectCall() {
        if (navigating) return

        val root = chatRoot()

        if (root == null) {
            returnChecks = 0
            absentChecks++

            if (
                chatObserved &&
                absentChecks >= 3
            ) {
                report(
                    "ChatGPT dejó de estar visible; " +
                        "reactivando Vamos."
                )

                WashListenerService
                    .rearmAfterChatLeft()

                absentChecks = 0
            }

            return
        }

        absentChecks = 0
        chatObserved = true

        if (hasHangup(root)) {
            returnChecks = 0
            return
        }

        if (
            callRequestedAt == 0L
        ) return

        val elapsed =
            SystemClock.elapsedRealtime() -
                callRequestedAt

        if (elapsed < 12000L) return

        if (
            isAtenaScreen(root) &&
            hasComposer(root)
        ) {
            returnChecks++

            if (returnChecks >= 2) {
                report(
                    "Atena regresó al chat; " +
                        "reactivando Vamos."
                )

                WashListenerService
                    .rearmAfterChatLeft()

                returnChecks = 0
            }
        } else {
            returnChecks = 0
        }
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
            event.packageName?.toString() !=
            CHATGPT
        ) return

        chatObserved = true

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
        handler.removeCallbacks(callMonitor)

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
