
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
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale

class WashAccessibilityService : AccessibilityService() {

    companion object {
        private const val CHATGPT = "com.openai.chatgpt"
        private const val MAX_RECONNECT = 2

        private var current =
            WeakReference<WashAccessibilityService>(null)

        fun requestOpenSdAndVoice(): Boolean {
            val service = current.get() ?: return false
            service.handler.post {
                service.beginNavigation(false)
            }
            return true
        }
    }

    private enum class Step {
        FIND_SD,
        START_VOICE,
        WAIT_THREE
    }

    private val handler = Handler(Looper.getMainLooper())

    private val audioManager by lazy {
        getSystemService(AudioManager::class.java)
    }

    private var navigating = false
    private var recovering = false
    private var recoveryPending = false
    private var step = Step.FIND_SD

    private var started = 0L
    private var navigationId = 0
    private var sidebarAttempted = false
    private var sidebarOpenedAt = 0L
    private var lastScanAt = 0L
    private var lastVoiceObservationAt = 0L

    private var chatWasOnScreen = false
    private var chatSeenDuringPause = false
    private var sawActiveVoice = false
    private var voiceConfirmed = false

    private var voiceButtonPressedAt = 0L
    private var screenAbsentChecks = 0
    private var readyToSpeakChecks = 0

    private var reconnectAttempts = 0
    private var lastReconnectAt = 0L
    private var recoveryId: String? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsFailed = false

    private var saidOne = false
    private var saidTwo = false
    private var voiceAttemptInProgress = false
    private var threeUtteranceId: String? = null

    private var player: MediaPlayer? = null
    private val speechQueue =
        ArrayDeque<Pair<String, File>>()

    private val pauseMonitor = object : Runnable {
        override fun run() {
            if (!WashListenerService.isWaitingForChat()) {
                return
            }

            if (
                getSharedPreferences("atena", MODE_PRIVATE)
                    .getBoolean("auto_rearm", true)
            ) {
                inspectPausedSession()
            }

            if (WashListenerService.isWaitingForChat()) {
                handler.postDelayed(this, 2500L)
            }
        }
    }

    private val scan = Runnable {
        scanWindow()
    }

    private val rearm = Runnable {
        if (
            getSharedPreferences("atena", MODE_PRIVATE)
                .getBoolean("auto_rearm", true)
        ) {
            if (voiceConfirmed) {
                requestRecovery("ChatGPT dejó de estar visible")
            } else {
                WashListenerService.rearmAfterChatLeft()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        current = WeakReference(this)
        initializeSpeech()

        report("Accesibilidad de JARVIS preparada.")

        if (WashListenerService.isWaitingForChat()) {
            handler.removeCallbacks(pauseMonitor)
            handler.postDelayed(pauseMonitor, 1500L)
        }
    }

    private fun report(message: String) {
        getSharedPreferences("atena", MODE_PRIVATE)
            .edit()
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

    private fun initializeSpeech() {
        if (tts != null) return

        ttsReady = false
        ttsFailed = false

        tts = TextToSpeech(applicationContext) { result ->
            handler.post {
                val engine = tts ?: return@post

                if (result != TextToSpeech.SUCCESS) {
                    ttsFailed = true
                    report("No se pudo iniciar la voz de JARVIS.")
                    return@post
                }

                var language =
                    engine.setLanguage(Locale("es", "PE"))

                if (
                    language == TextToSpeech.LANG_MISSING_DATA ||
                    language == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    language = engine.setLanguage(Locale("es"))
                }

                if (
                    language == TextToSpeech.LANG_MISSING_DATA ||
                    language == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    ttsFailed = true
                    report("No hay voz española instalada.")
                    return@post
                }

                engine.setSpeechRate(0.85f)

                engine.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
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
                                    onAudioPrepared(utteranceId)
                                }
                            }
                        }

                        @Deprecated("Legacy callback")
                        override fun onError(
                            utteranceId: String?
                        ) {
                            handler.post {
                                handleSpeechError(utteranceId)
                            }
                        }
                    }
                )

                ttsReady = true

                if (navigating) {
                    schedule(80L)
                }

                if (recoveryPending && recoveryId == null) {
                    announceRecovery()
                }
            }
        }
    }

    private fun handleSpeechError(id: String?) {
        if (id == null) return

        if (id == recoveryId) {
            abortRecovery(
                "No se pudo generar la alerta de reconexión."
            )
            return
        }

        if (
            navigating &&
            id.startsWith("jarvis_${navigationId}_")
        ) {
            finish("Error TTS. No se pulsó Voz.")
        }
    }

    private fun synthesize(
        text: String,
        id: String
    ): Boolean {
        if (!ttsReady || ttsFailed) return false

        val file = File(cacheDir, "$id.wav")

        return tts?.synthesizeToFile(
            text,
            Bundle(),
            file,
            id
        ) == TextToSpeech.SUCCESS
    }

    private fun speakNumber(
        number: Int,
        id: String
    ): Boolean {
        val word = when (number) {
            1 -> "Uno"
            2 -> "Dos"
            else -> "Tres"
        }

        return synthesize(word, id)
    }

    private fun announceRecovery() {
        if (!recoveryPending) return

        if (!ttsReady) {
            if (ttsFailed) {
                abortRecovery("No hay voz TTS disponible.")
            } else if (tts == null) {
                initializeSpeech()
            }
            return
        }

        if (recoveryId != null) return

        val id =
            "jarvis_recovery_${SystemClock.elapsedRealtime()}"

        recoveryId = id

        if (!synthesize("Señor, un momento", id)) {
            abortRecovery(
                "No se pudo generar el aviso de reconexión."
            )
        }
    }

    private fun requestRecovery(reason: String) {
        if (
            navigating ||
            recoveryPending ||
            !WashListenerService.isWaitingForChat()
        ) return

        val now = SystemClock.elapsedRealtime()

        if (now - lastReconnectAt < 10000L) {
            return
        }

        if (reconnectAttempts >= MAX_RECONNECT) {
            report(
                "Reconexión automática detenida tras dos intentos."
            )
            WashListenerService.rearmAfterChatLeft()
            return
        }

        reconnectAttempts++
        lastReconnectAt = now

        recoveryPending = true
        recovering = false
        recoveryId = null

        handler.removeCallbacks(rearm)

        report(
            "$reason. Intento de reconexión " +
                "$reconnectAttempts de $MAX_RECONNECT."
        )

        announceRecovery()
    }

    private fun abortRecovery(message: String) {
        recoveryPending = false
        recovering = false
        recoveryId = null

        releasePlayer()
        speechQueue.clear()
        report(message)

        if (WashListenerService.isWaitingForChat()) {
            WashListenerService.rearmAfterChatLeft()
        }
    }

    private fun onAudioPrepared(id: String) {
        val isRecovery = id == recoveryId
        val isNavigation =
            navigating &&
            id.startsWith("jarvis_${navigationId}_")

        if (!isRecovery && !isNavigation) {
            return
        }

        val file = File(cacheDir, "$id.wav")

        if (!file.exists() || file.length() == 0L) {
            if (isRecovery) {
                abortRecovery("La alerta de voz está vacía.")
            } else {
                finish("No se generó el aviso de voz.")
            }
            return
        }

        speechQueue.addLast(id to file)
        playNextSpeech()
    }

    private fun bluetoothOutput(): AudioDeviceInfo? {
        return try {
            val devices = audioManager.getDevices(
                AudioManager.GET_DEVICES_OUTPUTS
            )

            val preferredTypes = listOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            )

            preferredTypes.firstNotNullOfOrNull { type ->
                devices.firstOrNull {
                    it.type == type
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun playNextSpeech() {
        if (
            player != null ||
            speechQueue.isEmpty() ||
            (!navigating && !recoveryPending)
        ) return

        val (id, file) = speechQueue.removeFirst()
        val output = bluetoothOutput()

        val mp = MediaPlayer()
        player = mp

        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(
                        AudioAttributes.CONTENT_TYPE_SPEECH
                    )
                    .build()
            )

            mp.setDataSource(file.absolutePath)

            if (
                output != null &&
                !mp.setPreferredDevice(output)
            ) {
                releasePlayer()
                handlePlaybackFailure(
                    id,
                    "Android rechazó la salida Bluetooth."
                )
                return
            }

            mp.setOnErrorListener { _, _, _ ->
                releasePlayer()
                handlePlaybackFailure(
                    id,
                    "Error reproduciendo aviso de voz."
                )
                true
            }

            mp.setOnCompletionListener {
                val routed = mp.routedDevice

                val validRoute =
                    output == null ||
                    routed?.id == output.id

                releasePlayer()

                try {
                    file.delete()
                } catch (_: Exception) {}

                if (!validRoute) {
                    handlePlaybackFailure(
                        id,
                        "No se confirmó la salida Bluetooth."
                    )
                    return@setOnCompletionListener
                }

                when {
                    id == recoveryId -> {
                        recoveryId = null
                        recoveryPending = false
                        beginNavigation(true)
                    }

                    id == threeUtteranceId -> {
                        completeThree(id)
                    }

                    else -> {
                        playNextSpeech()
                    }
                }
            }

            mp.setOnPreparedListener {
                it.start()
            }

            mp.prepareAsync()
        } catch (ex: Exception) {
            releasePlayer()

            handlePlaybackFailure(
                id,
                "Error de audio: ${ex.message}"
            )
        }
    }

    private fun handlePlaybackFailure(
        id: String,
        message: String
    ) {
        if (id == recoveryId) {
            abortRecovery(message)
        } else {
            finish(message)
        }
    }

    private fun releasePlayer() {
        val mp = player
        player = null

        try {
            mp?.release()
        } catch (_: Exception) {}
    }

    private fun completeThree(id: String?) {
        if (
            !navigating ||
            step != Step.WAIT_THREE ||
            id != threeUtteranceId
        ) return

        threeUtteranceId = null

        val root = chatRoot()

        if (root == null) {
            finish(
                "Terminó Tres, pero ChatGPT ya no está visible."
            )
            return
        }

        val voice = findNode(root) {
            SdUiRules.isStartVoiceButton(it)
        }

        if (voice == null) {
            finish(
                "Terminó Tres, pero no se encontró Voz."
            )
            return
        }

        if (!clickNodeOrParent(voice)) {
            finish("No se pudo pulsar Voz.")
            return
        }

        voiceButtonPressedAt =
            SystemClock.elapsedRealtime()

        chatSeenDuringPause = true

        finish(
            "JARVIS terminó Tres y pulsó Voz.",
            keepMicReleased = true
        )
    }

    private fun beginNavigation(
        isRecovery: Boolean = false
    ) {
        if (!isRecovery) {
            reconnectAttempts = 0
        }

        recovering = isRecovery
        recoveryPending = false
        recoveryId = null
        voiceConfirmed = false

        handler.removeCallbacks(scan)
        handler.removeCallbacks(pauseMonitor)
        handler.postDelayed(pauseMonitor, 2500L)

        navigationId++
        started = SystemClock.elapsedRealtime()

        navigating = true
        step = Step.FIND_SD

        sidebarAttempted = false
        sidebarOpenedAt = 0L
        sawActiveVoice = false
        voiceButtonPressedAt = 0L

        chatSeenDuringPause = false
        screenAbsentChecks = 0
        readyToSpeakChecks = 0

        saidOne = false
        saidTwo = false
        voiceAttemptInProgress = false
        threeUtteranceId = null

        tts?.stop()
        releasePlayer()
        speechQueue.clear()

        if (tts == null) {
            initializeSpeech()
        }

        val root = chatRoot()

        if (root == null) {
            report("Abriendo ChatGPT para buscar SD.")

            if (!ChatOpener.open(this)) {
                finish("No se pudo abrir ChatGPT.")
                return
            }
        } else {
            report("ChatGPT abierto. Buscando SD.")
        }

        schedule(550L)
    }

    private fun schedule(delay: Long) {
        handler.removeCallbacks(scan)
        handler.postDelayed(scan, delay)
    }

    private fun finish(
        message: String,
        keepMicReleased: Boolean = false
    ) {
        navigating = false
        handler.removeCallbacks(scan)

        report(message)

        if (
            !keepMicReleased &&
            WashListenerService.isWaitingForChat()
        ) {
            handler.postDelayed(
                {
                    WashListenerService.rearmAfterChatLeft()
                },
                1800L
            )
        }
    }

    private fun chatRoot(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow

        if (
            root?.packageName?.toString() == CHATGPT
        ) {
            return root
        }

        return windows.firstOrNull {
            it.isActive
        }?.root?.takeIf {
            it.packageName?.toString() == CHATGPT
        }
    }

    private fun inspectPausedSession() {
        if (navigating || recoveryPending) return

        val root = chatRoot()

        if (root == null) {
            readyToSpeakChecks = 0
            screenAbsentChecks++

            val shouldRearm =
                WashRearmRules.shouldRearmAfterExit(
                    chatSeenDuringPause,
                    screenAbsentChecks
                )

            if (shouldRearm) {
                screenAbsentChecks = 0

                if (voiceConfirmed) {
                    requestRecovery("ChatGPT se cerró")
                } else {
                    report(
                        "ChatGPT salió de pantalla. " +
                            "JARVIS vuelve a escuchar."
                    )
                    WashListenerService.rearmAfterChatLeft()
                }
            }
            return
        }

        chatSeenDuringPause = true
        screenAbsentChecks = 0

        val inVoice = findNode(root) {
            SdUiRules.isActiveVoiceIndicator(it)
        } != null

        if (inVoice) {
            voiceConfirmed = true
            sawActiveVoice = true

            if (voiceButtonPressedAt == 0L) {
                voiceButtonPressedAt =
                    SystemClock.elapsedRealtime() - 5500L
            }

            readyToSpeakChecks = 0
            return
        }

        if (
            voiceButtonPressedAt == 0L ||
            SystemClock.elapsedRealtime() -
                voiceButtonPressedAt < 5500L
        ) return

        val composerVisible =
            findNode(root) {
                SdUiRules.isChatComposer(it) ||
                    SdUiRules.isStartVoiceButton(it)
            } != null || findEditableNode(root)

        if (composerVisible) {
            readyToSpeakChecks++

            val elapsed =
                SystemClock.elapsedRealtime() -
                    voiceButtonPressedAt

            val safe =
                WashRearmRules.isSafeToRearm(
                    elapsed,
                    inVoice,
                    composerVisible,
                    readyToSpeakChecks
                )

            if (safe) {
                readyToSpeakChecks = 0

                if (voiceConfirmed) {
                    requestRecovery(
                        "Terminó la conversación de Voz"
                    )
                } else {
                    report(
                        "Volvió el chat. Reanudando JARVIS."
                    )
                    WashListenerService.rearmAfterChatLeft()
                }
            }
        } else {
            readyToSpeakChecks = 0
        }
    }

    override fun onAccessibilityEvent(
        event: AccessibilityEvent?
    ) {
        val type = event?.eventType ?: return

        if (
            type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            type != AccessibilityEvent.TYPE_VIEW_SCROLLED
        ) return

        val pkg = event.packageName
            ?.toString().orEmpty()

        if (pkg == CHATGPT) {
            chatWasOnScreen = true

            if (WashListenerService.isWaitingForChat()) {
                chatSeenDuringPause = true
            }

            handler.removeCallbacks(rearm)

            if (navigating) {
                if (
                    SystemClock.elapsedRealtime() -
                        lastScanAt > 220L
                ) {
                    schedule(250L)
                }
            } else {
                observeVoiceEnd()
            }
        } else if (
            pkg != packageName &&
            pkg != "com.android.systemui" &&
            pkg.isNotBlank() &&
            !pkg.contains("inputmethod", true) &&
            !pkg.contains("honeyboard", true) &&
            !pkg.contains("keyboard", true)
        ) {
            if (
                chatWasOnScreen &&
                !navigating &&
                chatRoot() == null
            ) {
                chatWasOnScreen = false
                handler.removeCallbacks(rearm)
                handler.postDelayed(rearm, 5000L)
            }
        }
    }

    private fun observeVoiceEnd() {
        val now = SystemClock.elapsedRealtime()

        if (
            now - lastVoiceObservationAt < 1000L
        ) return

        lastVoiceObservationAt = now

        val root = chatRoot() ?: return

        val activeVoice = findNode(root) {
            SdUiRules.isActiveVoiceIndicator(it)
        } != null

        if (activeVoice) {
            voiceConfirmed = true
            sawActiveVoice = true

            if (voiceButtonPressedAt == 0L) {
                voiceButtonPressedAt = now - 5500L
            }

            readyToSpeakChecks = 0
        } else if (
            sawActiveVoice &&
            WashListenerService.isWaitingForChat()
        ) {
            handler.removeCallbacks(pauseMonitor)
            handler.postDelayed(pauseMonitor, 850L)
        }
    }

    private fun scanWindow() {
        if (!navigating) return

        lastScanAt = SystemClock.elapsedRealtime()

        if (
            lastScanAt - started > 20000L
        ) {
            finish("Tiempo agotado buscando SD y Voz.")
            return
        }

        val root = chatRoot()

        if (root == null) {
            schedule(600L)
            return
        }

        if (!ttsReady) {
            if (ttsFailed) {
                finish(
                    "No hay voz TTS. Voz no se pulsó."
                )
            } else {
                schedule(250L)
            }
            return
        }

        if (!recovering && !saidOne) {
            if (
                !speakNumber(
                    1,
                    "jarvis_${navigationId}_1"
                )
            ) {
                finish("No se pudo generar Uno.")
                return
            }
            saidOne = true
        }

        if (
            findNode(root) {
                SdUiRules.isActiveVoiceIndicator(it)
            } != null
        ) {
            sawActiveVoice = true
            voiceConfirmed = true

            voiceButtonPressedAt =
                SystemClock.elapsedRealtime() - 5500L

            chatSeenDuringPause = true

            finish(
                "ChatGPT ya está en Voz.",
                keepMicReleased = true
            )
            return
        }

        when (step) {
            Step.FIND_SD -> findSd(root)
            Step.START_VOICE -> startVoice(root)
            Step.WAIT_THREE -> {}
        }
    }

    private fun findSd(root: AccessibilityNodeInfo) {
        val sd = findNode(root) {
            SdUiRules.isSdTitle(it)
        }

        if (
            sd != null &&
            clickNodeOrParent(sd)
        ) {
            step = Step.START_VOICE
            report("Chat SD seleccionado.")
            schedule(900L)
            return
        }

        if (!sidebarAttempted) {
            val menu = findNode(root) {
                SdUiRules.isNavigationButton(it)
            }

            if (
                menu != null &&
                clickNodeOrParent(menu)
            ) {
                sidebarAttempted = true
                sidebarOpenedAt =
                    SystemClock.elapsedRealtime()

                report(
                    "Abriendo historial para buscar SD."
                )
                schedule(850L)
                return
            }

            sidebarAttempted = true
            sidebarOpenedAt =
                SystemClock.elapsedRealtime()
        }

        if (
            SystemClock.elapsedRealtime() -
                sidebarOpenedAt > 6000L
        ) {
            finish("No se encontró el chat SD.")
        } else {
            schedule(650L)
        }
    }

    private fun startVoice(
        root: AccessibilityNodeInfo
    ) {
        val voiceButton = findNode(root) {
            SdUiRules.isStartVoiceButton(it)
        }

        if (voiceButton != null) {
            if (recovering) {
                if (!clickNodeOrParent(voiceButton)) {
                    finish("No se pudo reactivar Voz.")
                    return
                }

                recovering = false
                voiceButtonPressedAt =
                    SystemClock.elapsedRealtime()

                chatSeenDuringPause = true

                finish(
                    "Voz reactivada en SD.",
                    keepMicReleased = true
                )
                return
            }

            if (!saidTwo) {
                if (
                    !speakNumber(
                        2,
                        "jarvis_${navigationId}_2"
                    )
                ) {
                    finish("No se pudo generar Dos.")
                    return
                }
                saidTwo = true
            }

            if (!voiceAttemptInProgress) {
                voiceAttemptInProgress = true
                step = Step.WAIT_THREE

                val id = "jarvis_${navigationId}_3"
                threeUtteranceId = id

                if (!speakNumber(3, id)) {
                    finish("No se pudo generar Tres.")
                    return
                }

                report(
                    "Esperando Tres antes de activar Voz."
                )
            }
            return
        }

        if (
            SystemClock.elapsedRealtime() -
                started > 15000L
        ) {
            finish(
                "SD abierto, pero no se encontró Voz."
            )
        } else {
            schedule(600L)
        }
    }

    private fun findEditableNode(
        root: AccessibilityNodeInfo
    ): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        var count = 0

        while (
            queue.isNotEmpty() &&
            count++ < 450
        ) {
            val node = queue.removeFirst()

            if (
                node.isVisibleToUser &&
                node.isEditable &&
                node.isEnabled
            ) return true

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
        }

        return false
    }

    private fun findNode(
        root: AccessibilityNodeInfo,
        rule: (CharSequence?) -> Boolean
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        var count = 0

        while (
            queue.isNotEmpty() &&
            count++ < 450
        ) {
            val node = queue.removeFirst()

            if (
                node.isVisibleToUser &&
                (
                    rule(node.text) ||
                    rule(node.contentDescription)
                )
            ) return node

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
        }

        return null
    }

    private fun clickNodeOrParent(
        node: AccessibilityNodeInfo
    ): Boolean {
        var candidate: AccessibilityNodeInfo? = node

        repeat(5) {
            val item = candidate ?: return@repeat

            if (
                item.isClickable &&
                item.isEnabled &&
                item.performAction(
                    AccessibilityNodeInfo.ACTION_CLICK
                )
            ) return true

            candidate = item.parent
        }

        val rect = Rect()
        node.getBoundsInScreen(rect)

        if (
            !rect.isEmpty &&
            node.isVisibleToUser
        ) {
            val path = Path().apply {
                moveTo(
                    rect.exactCenterX(),
                    rect.exactCenterY()
                )
            }

            val gesture =
                GestureDescription.Builder()
                    .addStroke(
                        GestureDescription.StrokeDescription(
                            path,
                            0,
                            90
                        )
                    )
                    .build()

            return dispatchGesture(
                gesture,
                null,
                null
            )
        }

        return false
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacks(scan)
        handler.removeCallbacks(rearm)
        handler.removeCallbacks(pauseMonitor)

        recoveryPending = false

        tts?.stop()
        tts?.shutdown()
        tts = null

        releasePlayer()
        speechQueue.clear()

        if (current.get() === this) {
            current.clear()
        }

        super.onDestroy()
    }
}
