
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
import java.text.Normalizer
import java.util.Locale

/**
 * JARVIS -> ChatGPT -> Atena (DOT) -> llamada.
 *
 * Conserva el contador hablado y Bluetooth.
 * No utiliza APIs privadas de ChatGPT.
 */
class WashAccessibilityService :
    AccessibilityService() {

    companion object {
        private const val CHATGPT =
            "com.openai.chatgpt"

        private var current =
            WeakReference<WashAccessibilityService>(
                null
            )

        /*
         * Se mantiene este nombre para que el
         * WashListenerService existente funcione
         * sin necesidad de reemplazarlo.
         */
        fun requestOpenSdAndVoice(): Boolean {
            val service =
                current.get() ?: return false

            service.handler.post {
                service.beginNavigation()
            }

            return true
        }
    }

    private enum class Step {
        FIND_ATENA,
        START_CALL,
        WAIT_THREE
    }

    private val handler =
        Handler(Looper.getMainLooper())

    private val audio by lazy {
        getSystemService(AudioManager::class.java)
    }

    private var step = Step.FIND_ATENA
    private var navigating = false
    private var navigationId = 0

    private var started = 0L
    private var lastScan = 0L
    private var lastObservation = 0L
    private var dotTabAttemptedAt = 0L
    private var callPressedAt = 0L

    private var chatSeen = false
    private var missingChecks = 0
    private var composerChecks = 0
    private var sawCall = false

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsFailed = false

    private var saidOne = false
    private var saidTwo = false
    private var threeId: String? = null

    private var audioPlayer: MediaPlayer? = null

    private val voiceQueue =
        ArrayDeque<Pair<String, File>>()

    private val scan = Runnable {
        scanWindow()
    }

    private val monitor = object : Runnable {

        override fun run() {

            if (
                !WashListenerService
                    .isWaitingForChat()
            ) {
                return
            }

            if (
                prefs().getBoolean(
                    "auto_rearm",
                    true
                )
            ) {
                inspectCall()
            }

            if (
                WashListenerService
                    .isWaitingForChat()
            ) {
                handler.postDelayed(
                    this,
                    2500L
                )
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        current = WeakReference(this)

        initSpeech()

        report(
            "Accesibilidad lista: " +
                "Atena (DOT) y llamada."
        )

        if (
            WashListenerService
                .isWaitingForChat()
        ) {
            handler.postDelayed(
                monitor,
                1200L
            )
        }
    }

    private fun prefs() =
        getSharedPreferences(
            "atena",
            MODE_PRIVATE
        )

    private fun report(message: String) {

        prefs().edit()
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

    private fun initSpeech() {

        if (tts != null) return

        ttsReady = false
        ttsFailed = false

        tts = TextToSpeech(
            applicationContext
        ) { result ->

            handler.post {

                val engine =
                    tts ?: return@post

                if (
                    result != TextToSpeech.SUCCESS
                ) {
                    ttsFailed = true

                    report(
                        "No se pudo iniciar la voz TTS."
                    )
                    return@post
                }

                var language =
                    engine.setLanguage(
                        Locale("es", "PE")
                    )

                if (
                    language ==
                        TextToSpeech.LANG_NOT_SUPPORTED ||
                    language ==
                        TextToSpeech.LANG_MISSING_DATA
                ) {
                    language =
                        engine.setLanguage(
                            Locale("es")
                        )
                }

                if (
                    language ==
                        TextToSpeech.LANG_NOT_SUPPORTED ||
                    language ==
                        TextToSpeech.LANG_MISSING_DATA
                ) {
                    ttsFailed = true

                    report(
                        "Instala una voz TTS en español."
                    )
                    return@post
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
                    object :
                        UtteranceProgressListener() {

                        override fun onStart(
                            utteranceId: String?
                        ) {}

                        override fun onDone(
                            utteranceId: String?
                        ) {
                            if (utteranceId != null) {
                                handler.post {
                                    onSpeechGenerated(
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
                                    utteranceId
                                        ?.startsWith(
                                            "atena_${navigationId}_"
                                        ) == true
                                ) {
                                    finish(
                                        "Fallo TTS; " +
                                            "no se tocó la llamada."
                                    )
                                }
                            }
                        }
                    }
                )

                ttsReady = true

                if (navigating) {
                    schedule(100L)
                }
            }
        }
    }

    private fun speak(number: Int): Boolean {

        if (!ttsReady) return false

        val id =
            "atena_${navigationId}_$number"

        if (number == 3) {
            threeId = id
        }

        val word = when (number) {
            1 -> "Uno"
            2 -> "Dos"
            else -> "Tres"
        }

        return tts?.synthesizeToFile(
            word,
            Bundle(),
            File(cacheDir, "$id.wav"),
            id
        ) == TextToSpeech.SUCCESS
    }

    private fun onSpeechGenerated(
        id: String
    ) {

        if (
            !navigating ||
            !id.startsWith(
                "atena_${navigationId}_"
            )
        ) {
            return
        }

        val file =
            File(cacheDir, "$id.wav")

        if (
            !file.exists() ||
            file.length() == 0L
        ) {
            finish(
                "No se generó el aviso de voz."
            )
            return
        }

        voiceQueue.addLast(
            id to file
        )

        playNext()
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

    private fun playNext() {

        if (
            !navigating ||
            audioPlayer != null ||
            voiceQueue.isEmpty()
        ) {
            return
        }

        val (id, file) =
            voiceQueue.removeFirst()

        val target =
            bluetoothOutput()

        val mp = MediaPlayer()

        audioPlayer = mp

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

            mp.setDataSource(
                file.absolutePath
            )

            if (
                target != null &&
                !mp.setPreferredDevice(target)
            ) {
                releasePlayer()

                finish(
                    "Android rechazó la salida Bluetooth."
                )
                return
            }

            mp.setOnErrorListener {
                _, _, _ ->

                releasePlayer()

                finish(
                    "Error reproduciendo el aviso."
                )

                true
            }

            mp.setOnCompletionListener {

                val routed =
                    mp.routedDevice

                val valid =
                    target == null ||
                        routed?.id == target.id

                releasePlayer()

                file.delete()

                if (!valid) {

                    finish(
                        "No se confirmó el sonido " +
                            "por Bluetooth."
                    )

                } else if (id == threeId) {

                    completeThree(id)

                } else {

                    playNext()
                }
            }

            mp.setOnPreparedListener {
                it.start()
            }

            mp.prepareAsync()

        } catch (ex: Exception) {

            releasePlayer()

            finish(
                "Audio: ${ex.message}"
            )
        }
    }

    private fun releasePlayer() {

        val mp = audioPlayer
        audioPlayer = null

        try {
            mp?.release()
        } catch (_: Exception) {}
    }

    private fun beginNavigation() {

        handler.removeCallbacks(scan)
        handler.removeCallbacks(monitor)

        navigationId++

        navigating = true
        step = Step.FIND_ATENA

        started =
            SystemClock.elapsedRealtime()

        dotTabAttemptedAt = 0L
        callPressedAt = 0L

        missingChecks = 0
        composerChecks = 0
        sawCall = false

        saidOne = false
        saidTwo = false
        threeId = null

        tts?.stop()

        releasePlayer()
        voiceQueue.clear()

        if (tts == null) {
            initSpeech()
        }

        handler.postDelayed(
            monitor,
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
                "Abriendo ChatGPT " +
                    "para entrar a Atena."
            )

        } else {

            report(
                "ChatGPT visible; buscando Atena."
            )
        }

        schedule(600L)
    }

    private fun schedule(wait: Long) {

        handler.removeCallbacks(scan)

        handler.postDelayed(
            scan,
            wait
        )
    }

    private fun finish(
        message: String,
        keepReleased: Boolean = false
    ) {

        navigating = false

        handler.removeCallbacks(scan)

        report(message)

        if (
            !keepReleased &&
            WashListenerService
                .isWaitingForChat()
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

    private fun chatRoot():
        AccessibilityNodeInfo? {

        val root =
            rootInActiveWindow

        if (
            root?.packageName?.toString() ==
                CHATGPT
        ) {
            return root
        }

        return windows.firstOrNull {
            it.isActive
        }?.root?.takeIf {
            it.packageName?.toString() ==
                CHATGPT
        }
    }

    private fun bounds(
        root: AccessibilityNodeInfo
    ): Rect {

        val r = Rect()

        root.getBoundsInScreen(r)

        if (r.isEmpty) {

            val dm =
                resources.displayMetrics

            r.set(
                0,
                0,
                dm.widthPixels,
                dm.heightPixels
            )
        }

        return r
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

    private fun nodeText(
        node: AccessibilityNodeInfo
    ): String {

        val description =
            norm(node.contentDescription)

        if (description.isNotBlank()) {
            return description
        }

        val text =
            norm(node.text)

        if (text.isNotBlank()) {
            return text
        }

        return norm(node.hintText)
    }

    private fun findNode(
        root: AccessibilityNodeInfo,
        rule: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {

        val queue =
            ArrayDeque<AccessibilityNodeInfo>()

        queue.add(root)

        var count = 0

        while (
            queue.isNotEmpty() &&
            count++ < 650
        ) {

            val n =
                queue.removeFirst()

            if (
                n.isVisibleToUser &&
                rule(n)
            ) {
                return n
            }

            for (i in 0 until n.childCount) {

                n.getChild(i)?.let(
                    queue::addLast
                )
            }
        }

        return null
    }

    private fun isAtenaScreen(
        root: AccessibilityNodeInfo
    ): Boolean {

        val screen =
            bounds(root)

        return findNode(root) { node ->

            val s =
                nodeText(node)

            val hint =
                norm(node.hintText)

            val r = Rect().also {
                node.getBoundsInScreen(it)
            }

            s.contains(
                "envia un mensaje a atena"
            ) ||
                s.contains(
                    "mensaje a atena"
                ) ||
                s.contains(
                    "message atena"
                ) ||
                hint.contains(
                    "mensaje a atena"
                ) ||
                (
                    s == "atena" &&
                        r.centerY() <
                        screen.top +
                        screen.height() * 0.6
                )
        } != null
    }

    private fun isDotTab(
        node: AccessibilityNodeInfo,
        screen: Rect
    ): Boolean {

        val s =
            nodeText(node)

        val r = Rect().also {
            node.getBoundsInScreen(it)
        }

        if (
            r.centerY() <
            screen.top +
            screen.height() * 0.65
        ) {
            return false
        }

        if (
            r.centerX() <
                screen.left +
                screen.width() * 0.20 ||
            r.centerX() >
                screen.left +
                screen.width() * 0.80
        ) {
            return false
        }

        return s == "atena" ||
            s == "dot" ||
            s == "dots" ||
            s.contains("mis dots") ||
            s.contains("asistentes") ||
            s.contains("personal assistant")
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
                        0,
                        100L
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

        var candidate:
            AccessibilityNodeInfo? = node

        repeat(5) {

            val n =
                candidate ?: return@repeat

            if (
                n.isEnabled &&
                n.isClickable &&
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

    private fun clickDotTab(
        root: AccessibilityNodeInfo
    ): Boolean {

        val screen =
            bounds(root)

        val named =
            findNode(root) {
                isDotTab(
                    it,
                    screen
                )
            }

        if (named != null) {
            return clickNodeOrParent(named)
        }

        /*
         * Alternativa basada en la captura:
         * pestaña central inferior.
         *
         * Se calcula desde el límite
         * de la ventana y no desde una
         * resolución fija.
         */
        val dp =
            resources.displayMetrics.density

        return tap(
            screen.exactCenterX(),
            screen.bottom - 24f * dp
        )
    }

    private fun callLabel(
        s: String
    ): Boolean {

        if (s.isBlank()) return false

        if (
            listOf(
                "finalizada",
                "finalizado",
                "ended",
                "history",
                "historial",
                "missed",
                "perdida",
                "colgar",
                "hang up",
                "terminar",
                "end call"
            ).any {
                s.contains(it)
            }
        ) {
            return false
        }

        return s == "llamar" ||
            s == "call" ||
            s == "phone" ||
            s == "llamada" ||
            s == "iniciar llamada" ||
            s == "llamar a atena" ||
            s == "voice call" ||
            s == "start call" ||
            s == "start voice call" ||
            s == "start voice" ||
            s == "iniciar llamada de voz" ||
            s == "empezar llamada" ||
            s == "hablar con atena"
    }

    private fun callButton(
        root: AccessibilityNodeInfo
    ): AccessibilityNodeInfo? {

        val screen =
            bounds(root)

        return findNode(root) { node ->

            val r = Rect().also {
                node.getBoundsInScreen(it)
            }

            r.centerX() >
                screen.left +
                screen.width() * 0.65 &&
                r.centerY() <
                screen.top +
                screen.height() * 0.25 &&
                callLabel(
                    nodeText(node)
                )
        }
    }

    private fun requestCall(
        root: AccessibilityNodeInfo
    ): Boolean {

        callButton(root)?.let {

            if (clickNodeOrParent(it)) {
                return true
            }
        }

        /*
         * Alternativa para el teléfono
         * mostrado arriba a la derecha
         * en la captura de Atena.
         */
        val r =
            bounds(root)

        val dp =
            resources.displayMetrics.density

        val x =
            r.right - r.width() * 0.09f

        val y =
            r.top + maxOf(
                r.height() * 0.04f,
                dp * 28f
            )

        return tap(x, y)
    }

    private fun scanWindow() {

        if (!navigating) return

        lastScan =
            SystemClock.elapsedRealtime()

        if (
            lastScan - started > 30000L
        ) {
            finish(
                "Tiempo agotado localizando " +
                    "Atena y su llamada."
            )
            return
        }

        val root =
            chatRoot()

        if (root == null) {
            schedule(650L)
            return
        }

        chatSeen = true

        if (!ttsReady) {

            if (ttsFailed) {

                finish(
                    "No hay voz TTS en español."
                )

            } else {

                schedule(350L)
            }

            return
        }

        if (!saidOne) {

            if (!speak(1)) {

                finish(
                    "No se pudo decir Uno."
                )
                return
            }

            saidOne = true
        }

        when (step) {

            Step.FIND_ATENA -> {

                if (isAtenaScreen(root)) {

                    report(
                        "Atena identificada. " +
                            "Preparando llamada."
                    )

                    step = Step.START_CALL

                    schedule(400L)

                } else if (
                    dotTabAttemptedAt == 0L
                ) {

                    dotTabAttemptedAt =
                        SystemClock.elapsedRealtime()

                    if (!clickDotTab(root)) {

                        finish(
                            "No se pudo pulsar " +
                                "la pestaña Atena."
                        )
                        return
                    }

                    report(
                        "Pulsada la pestaña " +
                            "inferior de Atena."
                    )

                    schedule(900L)

                } else if (
                    lastScan -
                        dotTabAttemptedAt > 6500L
                ) {

                    finish(
                        "No pude confirmar que " +
                            "Atena esté abierta."
                    )

                } else {

                    schedule(600L)
                }
            }

            Step.START_CALL -> {

                if (!isAtenaScreen(root)) {

                    finish(
                        "Atena dejó de estar visible " +
                            "antes de llamar."
                    )
                    return
                }

                if (!saidTwo) {

                    if (!speak(2)) {

                        finish(
                            "No se pudo decir Dos."
                        )
                        return
                    }

                    saidTwo = true
                }

                if (threeId == null) {

                    step = Step.WAIT_THREE

                    if (!speak(3)) {

                        finish(
                            "No se pudo decir Tres."
                        )
                        return
                    }

                    report(
                        "Diciendo Tres antes " +
                            "de llamar a Atena."
                    )
                }
            }

            Step.WAIT_THREE -> Unit
        }
    }

    private fun completeThree(
        id: String
    ) {

        if (
            !navigating ||
            step != Step.WAIT_THREE ||
            threeId != id
        ) {
            return
        }

        threeId = null

        val root =
            chatRoot()

        if (
            root == null ||
            !isAtenaScreen(root)
        ) {
            finish(
                "Terminó Tres, pero Atena " +
                    "ya no está visible."
            )
            return
        }

        if (!requestCall(root)) {

            finish(
                "No se pudo pulsar " +
                    "el teléfono de Atena."
            )
            return
        }

        callPressedAt =
            SystemClock.elapsedRealtime()

        chatSeen = true

        finish(
            "JARVIS solicitó abrir " +
                "la llamada de Atena.",
            keepReleased = true
        )
    }

    private fun hasHangup(
        root: AccessibilityNodeInfo
    ): Boolean {

        return findNode(root) {

            val s =
                nodeText(it)

            listOf(
                "colgar",
                "finalizar llamada",
                "terminar llamada",
                "end call",
                "hang up",
                "leave call",
                "silenciar microfono",
                "mute microphone"
            ).any { key ->
                s.contains(key)
            }

        } != null
    }

    private fun hasComposer(
        root: AccessibilityNodeInfo
    ): Boolean {

        return findNode(root) {

            val s =
                nodeText(it)

            val hint =
                norm(it.hintText)

            it.isEditable ||
                s.contains(
                    "envia un mensaje a atena"
                ) ||
                hint.contains(
                    "mensaje a atena"
                ) ||
                s.contains(
                    "preguntar a chatgpt"
                ) ||
                s.contains(
                    "ask chatgpt"
                )

        } != null
    }

    private fun inspectCall() {

        if (navigating) return

        val root =
            chatRoot()

        if (root == null) {

            composerChecks = 0
            missingChecks++

            if (
                WashRearmRules
                    .shouldRearmAfterExit(
                        chatSeen,
                        missingChecks
                    )
            ) {

                report(
                    "ChatGPT salió de pantalla: " +
                        "reactivando escucha Vamos."
                )

                missingChecks = 0

                WashListenerService
                    .rearmAfterChatLeft()
            }

            return
        }

        chatSeen = true
        missingChecks = 0

        if (hasHangup(root)) {

            sawCall = true
            composerChecks = 0

            return
        }

        if (callPressedAt == 0L) return

        val elapsed =
            SystemClock.elapsedRealtime() -
                callPressedAt

        /*
         * Evita recuperar el micrófono
         * demasiado pronto mientras la
         * llamada todavía se está abriendo.
         */
        val minimum =
            if (sawCall) {
                5500L
            } else {
                12000L
            }

        if (elapsed < minimum) return

        if (
            isAtenaScreen(root) &&
            hasComposer(root)
        ) {

            composerChecks++

            if (composerChecks >= 2) {

                composerChecks = 0

                report(
                    "Atena volvió al chat: " +
                        "JARVIS escucha Vamos."
                )

                WashListenerService
                    .rearmAfterChatLeft()
            }

        } else {

            composerChecks = 0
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
        ) {
            return
        }

        val pkg =
            event.packageName
                ?.toString()
                .orEmpty()

        if (pkg == CHATGPT) {

            chatSeen = true

            if (
                navigating &&
                SystemClock.elapsedRealtime() -
                    lastScan > 220L
            ) {

                schedule(300L)

            } else if (
                !navigating &&
                WashListenerService
                    .isWaitingForChat() &&
                SystemClock.elapsedRealtime() -
                    lastObservation > 1000L
            ) {

                lastObservation =
                    SystemClock.elapsedRealtime()

                inspectCall()
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {

        handler.removeCallbacks(scan)
        handler.removeCallbacks(monitor)

        tts?.stop()
        tts?.shutdown()
        tts = null

        releasePlayer()
        voiceQueue.clear()

        if (current.get() === this) {
            current.clear()
        }

        super.onDestroy()
    }
}
