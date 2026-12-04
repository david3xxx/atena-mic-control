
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
 *
 * "Vamos"
 *    -> abre ChatGPT
 *    -> selecciona Atena (DOT)
 *    -> anuncia Uno, Dos, Tres
 *    -> pulsa el teléfono de Atena
 *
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

        // Compatibilidad con WashListenerService.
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
        WAIT_THREE,
        VERIFY_CALL
    }

    private val handler =
        Handler(Looper.getMainLooper())

    private val audio by lazy {
        getSystemService(AudioManager::class.java)
    }

    private var navigating = false
    private var step = Step.FIND_ATENA
    private var navigationId = 0

    private var startedAt = 0L
    private var lastScanAt = 0L
    private var lastAttemptAt = 0L
    private var dotAttempts = 0
    private var callPressedAt = 0L

    private var chatObserved = false
    private var absentChecks = 0
    private var composerChecks = 0
    private var sawCall = false

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsFailed = false

    private var saidOne = false
    private var saidTwo = false
    private var threeId: String? = null

    private var player: MediaPlayer? = null

    private val speechQueue =
        ArrayDeque<Pair<String, File>>()

    private val scan = Runnable {
        scanWindow()
    }

    private val monitor = object : Runnable {

        override fun run() {

            if (
                !WashListenerService
                    .isWaitingForChat()
            ) return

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

        initializeSpeech()

        report(
            "Accesibilidad lista: " +
                "Atena y llamada de voz."
        )

        if (
            WashListenerService
                .isWaitingForChat()
        ) {
            handler.postDelayed(
                monitor,
                1500L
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

    private fun initializeSpeech() {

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
                    result !=
                    TextToSpeech.SUCCESS
                ) {
                    ttsFailed = true

                    report(
                        "No se pudo iniciar " +
                            "la voz del contador."
                    )
                    return@post
                }

                var language =
                    engine.setLanguage(
                        Locale("es", "PE")
                    )

                if (
                    language ==
                    TextToSpeech.LANG_MISSING_DATA ||
                    language ==
                    TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    language =
                        engine.setLanguage(
                            Locale("es")
                        )
                }

                if (
                    language ==
                    TextToSpeech.LANG_MISSING_DATA ||
                    language ==
                    TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    ttsFailed = true

                    report(
                        "Instala una voz TTS " +
                            "en español."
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
                                    onSpeechReady(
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
                                        "Falló el contador TTS."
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

    private fun speak(
        number: Int
    ): Boolean {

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

    private fun onSpeechReady(
        id: String
    ) {

        if (
            !navigating ||
            !id.startsWith(
                "atena_${navigationId}_"
            )
        ) return

        val file =
            File(cacheDir, "$id.wav")

        if (
            !file.exists() ||
            file.length() == 0L
        ) {
            finish(
                "No se generó el archivo de voz."
            )
            return
        }

        speechQueue.addLast(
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
            player != null ||
            speechQueue.isEmpty()
        ) return

        val (id, file) =
            speechQueue.removeFirst()

        val target =
            bluetoothOutput()

        val mp = MediaPlayer()

        player = mp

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

            if (
                target != null &&
                !mp.setPreferredDevice(target)
            ) {
                releasePlayer()

                finish(
                    "Android rechazó Bluetooth."
                )
                return
            }

            mp.setOnErrorListener {
                _, _, _ ->

                releasePlayer()

                finish(
                    "Error reproduciendo el contador."
                )

                true
            }

            mp.setOnCompletionListener {

                val valid =
                    target == null ||
                    mp.routedDevice?.id == target.id

                releasePlayer()

                try {
                    file.delete()
                } catch (_: Exception) {}

                if (!valid) {

                    finish(
                        "No se confirmó el " +
                            "contador por Bluetooth."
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
                "Error del contador: ${ex.message}"
            )
        }
    }

    private fun releasePlayer() {

        val mp = player
        player = null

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

        startedAt =
            SystemClock.elapsedRealtime()

        lastAttemptAt = 0L
        dotAttempts = 0
        callPressedAt = 0L

        absentChecks = 0
        composerChecks = 0
        sawCall = false

        saidOne = false
        saidTwo = false
        threeId = null

        tts?.stop()

        releasePlayer()
        speechQueue.clear()

        if (tts == null) {
            initializeSpeech()
        }

        handler.postDelayed(
            monitor,
            2500L
        )

        if (chatRoot() == null) {

            if (!ChatOpener.open(this)) {

                finish(
                    "No se pudo abrir ChatGPT."
                )
                return
            }

            report(
                "Abriendo ChatGPT para acceder a Atena."
            )

        } else {

            report(
                "ChatGPT abierto. Buscando Atena."
            )
        }

        schedule(650L)
    }

    private fun schedule(
        delay: Long
    ) {

        handler.removeCallbacks(scan)

        handler.postDelayed(
            scan,
            delay
        )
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

    /*
     * Dimensiones físicas de pantalla.
     * Incluye las barras del sistema.
     *
     * Evita usar coordenadas que terminen
     * dentro de la barra de navegación.
     */
    private fun screenBounds(): Rect {

        return try {

            getSystemService(
                WindowManager::class.java
            ).maximumWindowMetrics.bounds

        } catch (_: Exception) {

            val dm =
                resources.displayMetrics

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
        accepts: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {

        val queue =
            ArrayDeque<AccessibilityNodeInfo>()

        queue.add(root)

        var count = 0

        while (
            queue.isNotEmpty() &&
            count++ < 650
        ) {

            val item =
                queue.removeFirst()

            if (
                item.isVisibleToUser &&
                accepts(item)
            ) {
                return item
            }

            for (i in 0 until item.childCount) {

                item.getChild(i)?.let(
                    queue::addLast
                )
            }
        }

        return null
    }

    /*
     * Comprueba si realmente se abrió Atena.
     * No basta con haber enviado un toque.
     */
    private fun isAtenaScreen(
        root: AccessibilityNodeInfo
    ): Boolean {

        val display =
            screenBounds()

        return findNode(root) { node ->

            val label =
                nodeText(node)

            val hint =
                norm(node.hintText)

            val rect = Rect().also {
                node.getBoundsInScreen(it)
            }

            label.contains(
                "envia un mensaje a atena"
            ) ||
                label.contains(
                    "mensaje a atena"
                ) ||
                label.contains(
                    "message atena"
                ) ||
                hint.contains(
                    "mensaje a atena"
                ) ||
                (
                    label == "atena" &&
                    rect.centerY() <
                        display.height() * 0.6f
                )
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
                        0,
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

        var candidate:
            AccessibilityNodeInfo? = node

        repeat(5) {

            val item =
                candidate ?: return@repeat

            if (
                item.isEnabled &&
                item.isClickable &&
                item.performAction(
                    AccessibilityNodeInfo.ACTION_CLICK
                )
            ) {
                return true
            }

            candidate = item.parent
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

    /*
     * CORRECCIÓN PRINCIPAL:
     *
     * Busca primero una pestaña accesible.
     *
     * Si no hay etiqueta, utiliza
     * la ubicación real observada
     * en la captura de ChatGPT.
     *
     * Realiza hasta 3 intentos.
     */
    private fun clickAtenaTab(
        root: AccessibilityNodeInfo,
        attempt: Int
    ): Boolean {

        val screen =
            screenBounds()

        val named =
            findNode(root) { node ->

                val s =
                    nodeText(node)

                val r = Rect().also {
                    node.getBoundsInScreen(it)
                }

                r.centerY() >
                    screen.height() * 0.75f &&
                    r.centerX() >
                    screen.width() * 0.20f &&
                    r.centerX() <
                    screen.width() * 0.80f &&
                    (
                        s == "atena" ||
                        s == "dot" ||
                        s == "dots" ||
                        s.contains("mis dots") ||
                        s.contains("asistentes")
                    )
            }

        if (
            named != null &&
            clickNodeOrParent(named)
        ) {
            return true
        }

        /*
         * Captura de referencia:
         * 709 x 1536 píxeles.
         *
         * Icono Atena aproximado:
         * X = 50% del ancho
         * Y = 90.2% de la altura
         */
        val fractions =
            floatArrayOf(
                0.902f,
                0.885f,
                0.917f
            )

        val yRatio =
            fractions[
                (attempt - 1).coerceIn(0, 2)
            ]

        val x =
            screen.left +
                screen.width() * 0.50f

        val y =
            screen.top +
                screen.height() * yRatio

        report(
            "Intento $attempt: pulsando " +
                "la pestaña central de Atena."
        )

        return tap(x, y)
    }

    private fun isCallButton(
        node: AccessibilityNodeInfo
    ): Boolean {

        val s =
            nodeText(node)

        if (
            s.contains("finalizada") ||
            s.contains("ended") ||
            s.contains("colgar") ||
            s.contains("hang up")
        ) {
            return false
        }

        return s == "call" ||
            s == "phone" ||
            s == "llamar" ||
            s == "llamada" ||
            s == "telefono" ||
            s == "call atena" ||
            s == "llamar a atena" ||
            s == "start call" ||
            s == "voice call" ||
            s == "start voice call" ||
            s == "iniciar llamada" ||
            s == "iniciar llamada de voz" ||
            s == "hablar con atena"
    }

    /*
     * El teléfono de Atena aparece
     * arriba a la derecha.
     */
    private fun requestCall(
        root: AccessibilityNodeInfo
    ): Boolean {

        val screen =
            screenBounds()

        val named =
            findNode(root) { node ->

                val r = Rect().also {
                    node.getBoundsInScreen(it)
                }

                r.centerX() >
                    screen.width() * 0.65f &&
                    r.centerY() <
                    screen.height() * 0.25f &&
                    isCallButton(node)
            }

        if (
            named != null &&
            clickNodeOrParent(named)
        ) {
            return true
        }

        /*
         * Alternativa para el icono
         * sin etiqueta de accesibilidad.
         *
         * Posición en la captura:
         * X = 90%
         * Y = 8.2%
         */
        report(
            "Usando la posición visual " +
                "del teléfono de Atena."
        )

        return tap(
            screen.left +
                screen.width() * 0.90f,
            screen.top +
                screen.height() * 0.082f
        )
    }

    private fun scanWindow() {

        if (!navigating) return

        lastScanAt =
            SystemClock.elapsedRealtime()

        if (
            lastScanAt - startedAt >
            35000L
        ) {
            finish(
                "Tiempo agotado: " +
                    "Atena no pudo iniciar llamada."
            )
            return
        }

        val root =
            chatRoot()

        if (root == null) {
            schedule(600L)
            return
        }

        chatObserved = true

        if (!ttsReady) {

            if (ttsFailed) {

                finish(
                    "Contador TTS no disponible."
                )

            } else {

                schedule(300L)
            }

            return
        }

        if (!saidOne) {

            if (!speak(1)) {

                finish(
                    "No se pudo anunciar Uno."
                )
                return
            }

            saidOne = true
        }

        when (step) {

            Step.FIND_ATENA -> {

                if (isAtenaScreen(root)) {

                    report(
                        "Atena abierta y confirmada."
                    )

                    step = Step.START_CALL

                    schedule(350L)

                } else if (
                    dotAttempts < 3 &&
                    (
                        lastAttemptAt == 0L ||
                        lastScanAt - lastAttemptAt >=
                        1700L
                    )
                ) {

                    dotAttempts++

                    lastAttemptAt =
                        lastScanAt

                    if (
                        !clickAtenaTab(
                            root,
                            dotAttempts
                        )
                    ) {
                        report(
                            "Android no aceptó " +
                                "el toque en Atena."
                        )
                    }

                    schedule(700L)

                } else if (
                    dotAttempts >= 3 &&
                    lastScanAt - lastAttemptAt >
                    3000L
                ) {

                    finish(
                        "No se abrió Atena. " +
                            "Revisar accesibilidad."
                    )

                } else {

                    schedule(450L)
                }
            }

            Step.START_CALL -> {

                if (!isAtenaScreen(root)) {

                    finish(
                        "Atena desapareció " +
                            "antes de llamar."
                    )
                    return
                }

                if (!saidTwo) {

                    if (!speak(2)) {

                        finish(
                            "No se pudo anunciar Dos."
                        )
                        return
                    }

                    saidTwo = true
                }

                if (threeId == null) {

                    step = Step.WAIT_THREE

                    if (!speak(3)) {

                        finish(
                            "No se pudo anunciar Tres."
                        )
                        return
                    }

                    report(
                        "Atena confirmada. " +
                            "Anunciando Tres."
                    )
                }
            }

            Step.WAIT_THREE -> Unit

            Step.VERIFY_CALL -> {

                val elapsed =
                    SystemClock.elapsedRealtime() -
                        callPressedAt

                if (hasHangup(root)) {

                    sawCall = true

                    finish(
                        "Llamada de Atena detectada.",
                        true
                    )

                } else if (
                    !isAtenaScreen(root) &&
                    elapsed >= 1200L
                ) {

                    finish(
                        "ChatGPT cambió de pantalla " +
                            "tras pulsar llamada.",
                        true
                    )

                } else if (
                    elapsed >= 10000L
                ) {

                    if (
                        isAtenaScreen(root) &&
                        hasComposer(root)
                    ) {

                        finish(
                            "No se confirmó la llamada. " +
                                "Reactivando Vamos."
                        )

                    } else {

                        finish(
                            "Llamada solicitada; " +
                                "esperando cierre.",
                            true
                        )
                    }

                } else {

                    schedule(700L)
                }
            }
        }
    }

    private fun completeThree(
        id: String
    ) {

        if (
            !navigating ||
            step != Step.WAIT_THREE ||
            id != threeId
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
                "Android rechazó el toque de llamada."
            )
            return
        }

        callPressedAt =
            SystemClock.elapsedRealtime()

        step = Step.VERIFY_CALL

        report(
            "Teléfono pulsado. " +
                "Comprobando apertura de llamada."
        )

        schedule(950L)
    }

    private fun hasHangup(
        root: AccessibilityNodeInfo
    ): Boolean {

        return findNode(root) { node ->

            val s =
                nodeText(node)

            listOf(
                "colgar",
                "finalizar llamada",
                "terminar llamada",
                "end call",
                "hang up",
                "leave call",
                "silenciar microfono",
                "mute microphone"
            ).any {
                s.contains(it)
            }
        } != null
    }

    private fun hasComposer(
        root: AccessibilityNodeInfo
    ): Boolean {

        return findNode(root) { node ->

            val s =
                nodeText(node)

            node.isEditable ||
                s.contains(
                    "envia un mensaje a atena"
                ) ||
                s.contains(
                    "mensaje a atena"
                ) ||
                s.contains(
                    "preguntar a chatgpt"
                )
        } != null
    }

    private fun inspectCall() {

        if (navigating) return

        val root =
            chatRoot()

        if (root == null) {

            composerChecks = 0
            absentChecks++

            if (
                WashRearmRules
                    .shouldRearmAfterExit(
                        chatObserved,
                        absentChecks
                    )
            ) {

                absentChecks = 0

                report(
                    "ChatGPT salió de pantalla. " +
                        "Reactivando Vamos."
                )

                WashListenerService
                    .rearmAfterChatLeft()
            }

            return
        }

        chatObserved = true
        absentChecks = 0

        if (hasHangup(root)) {

            sawCall = true
            composerChecks = 0

            return
        }

        if (callPressedAt == 0L) return

        val elapsed =
            SystemClock.elapsedRealtime() -
                callPressedAt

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
                    "Terminó la llamada. " +
                        "JARVIS vuelve a escuchar Vamos."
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
        ) return

        if (
            event.packageName?.toString() !=
            CHATGPT
        ) return

        chatObserved = true

        if (
            navigating &&
            SystemClock.elapsedRealtime() -
                lastScanAt > 200L
        ) {

            schedule(250L)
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
        speechQueue.clear()

        if (current.get() === this) {
            current.clear()
        }

        super.onDestroy()
    }
}
